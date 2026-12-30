-- 202612300009_economy_settlement_sweep
-- Flash X economy settlement sweep (full-audit integration
-- 2026-12-30, base f945ea6; renumbered after 000005-000007). Additive/idempotent. No balances changed by this file
-- itself: the sweep only settles rows already due (giveaway draw,
-- marketplace/username auctions) through the existing atomic RPCs,
-- expires stale payment orders / mini-app invoices, lifts expired
-- freezes and syncs the Premium flag with premium_until.
-- Before this, NO caller existed for flash_giveaway_draw /
-- flash_marketplace_settle_auction (client+Admin grep at c42: zero)
-- and username auctions settled only by hand in Admin, while the
-- only pg_cron job was flash-auto-delete-purge. Live proof at audit:
-- 1 giveaway active past ends_at, escrow held indefinitely.
-- session_user (not current_user, which is the definer owner inside
-- SECURITY DEFINER) distinguishes pg_cron (postgres) from PostgREST
-- (authenticator -> anon/authenticated), so anon cannot use this.

CREATE OR REPLACE FUNCTION public.flash_giveaway_draw(p_giveaway uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_g public.channel_giveaways%rowtype;
  v_seed text; v_winners uuid[]; v_expiry timestamptz;
begin
  if auth.uid() is null and session_user not in ('postgres','supabase_admin') then raise exception 'not_authenticated'; end if;
  select * into v_g from public.channel_giveaways
   where id = p_giveaway for update;
  if not found then raise exception 'giveaway_not_found'; end if;
  if v_g.status = 'completed' then
    return jsonb_build_object('giveaway_id', v_g.id,
      'status', 'completed', 'winners_drawn', v_g.winners_drawn,
      'duplicate', true);
  end if;
  if v_g.status <> 'active' then
    raise exception 'giveaway_not_active'; end if;
  if now() < v_g.ends_at and not public.is_owner_or_admin() then
    raise exception 'giveaway_not_due'; end if;

  update public.channel_giveaways set status = 'drawing',
         updated_at = now() where id = p_giveaway;
  -- Re-validate eligibility at draw time: still subscribed, not
  -- banned/frozen, new-subscriber rule still holds.
  update public.giveaway_participants gp
     set status = 'disqualified'
   where gp.giveaway_id = p_giveaway and gp.status = 'entered'
     and (not exists (select 1 from public.chat_members m
                       where m.chat_id = v_g.chat_id
                         and m.user_id = gp.user_id
                         and m.role <> 'banned')
          or exists (select 1 from public.profiles p
                      where p.id = gp.user_id
                        and (p.is_banned or p.deleted_at is not null))
          or public.account_frozen(gp.user_id)
          or (v_g.only_new_subscribers
              and coalesce(gp.joined_channel_at, 'epoch'::timestamptz)
                  < v_g.created_at));

  v_seed := encode(extensions.gen_random_bytes(32), 'hex');
  select coalesce(array_agg(user_id), '{}'::uuid[]) into v_winners
    from (select user_id from public.giveaway_participants
           where giveaway_id = p_giveaway and status = 'entered'
           order by md5(v_seed || ':' || user_id::text)
           limit v_g.winners_count) w;

  update public.giveaway_participants
     set status = case when user_id = any (v_winners)
                       then 'won' else 'lost' end
   where giveaway_id = p_giveaway and status = 'entered';

  v_expiry := now() + make_interval(days => coalesce(
    (public.flash_extra_config()->>'giveaway_prize_expiry_days')::int, 90));
  insert into public.giveaway_prize_codes(giveaway_id, winner_id,
      premium_days, expires_at)
  select p_giveaway, w, v_g.premium_days, v_expiry
    from unnest(v_winners) w
  on conflict (giveaway_id, winner_id) do nothing;

  perform public.flash_giveaway_release_escrow(
    v_g, coalesce(array_length(v_winners, 1), 0),
    'giveaway-draw:' || p_giveaway::text);
  update public.channel_giveaways
     set status = 'completed', drawn_at = now(), draw_seed = v_seed,
         winners_drawn = coalesce(array_length(v_winners, 1), 0),
         updated_at = now()
   where id = p_giveaway;
  begin
    update public.channel_giveaways
       set results_message_id = public.flash_giveaway_post_message(
             v_g, true, v_winners, false)
     where id = p_giveaway;
  exception when others then
    perform public.flash_economy_event('giveaway_results_msg_failed',
      'channel_giveaway', p_giveaway::text,
      jsonb_build_object('error', sqlerrm));
  end;
  perform public.flash_economy_event('giveaway_drawn',
    'channel_giveaway', p_giveaway::text, jsonb_build_object(
      'chat_id', v_g.chat_id, 'winners', to_jsonb(v_winners),
      'winners_drawn', coalesce(array_length(v_winners, 1), 0),
      'seed', v_seed));
  return jsonb_build_object('giveaway_id', p_giveaway,
    'status', 'completed',
    'winners_drawn', coalesce(array_length(v_winners, 1), 0),
    'winners', to_jsonb(v_winners), 'duplicate', false);
end $function$
;

CREATE OR REPLACE FUNCTION public.flash_marketplace_settle_auction(p_listing uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare v_l public.marketplace_listings%rowtype;
begin
  if auth.uid() is null and session_user not in ('postgres','supabase_admin') then raise exception 'not_authenticated'; end if;
  select * into v_l from public.marketplace_listings
   where id = p_listing for update;
  if not found then raise exception 'listing_not_found'; end if;
  if v_l.status = 'sold' then
    return jsonb_build_object('listing_id', v_l.id, 'status', 'sold',
      'buyer_id', v_l.buyer_id,
      'final_price_stars', v_l.final_price_stars, 'duplicate', true);
  end if;
  if v_l.status <> 'active' or v_l.sale_type <> 'auction' then
    raise exception 'listing_not_available'; end if;
  if now() < v_l.ends_at then raise exception 'auction_not_due'; end if;
  if v_l.current_bidder_id is null then
    update public.marketplace_listings
       set status = 'expired', updated_at = now() where id = p_listing;
    if v_l.item_type = 'gift' then
      perform set_config('flash.gift_transfer', '1', true);
      update public.gift_ownership
         set resale_stars = null, listed_at = null
       where id = v_l.ownership_id;
    end if;
    perform public.flash_economy_event('marketplace_auction_expired',
      'marketplace_listing', p_listing::text,
      jsonb_build_object('seller_id', v_l.seller_id));
    return jsonb_build_object('listing_id', p_listing,
      'status', 'expired', 'duplicate', false);
  end if;
  update public.marketplace_bids set status = 'won'
   where listing_id = p_listing and status = 'active';
  return public.flash_marketplace_settle_sale(v_l,
    v_l.current_bidder_id, v_l.current_bid_stars, true,
    'market-auction-settle:' || p_listing::text,
    null, null, null, false, '[]'::jsonb);
end $function$
;

CREATE OR REPLACE FUNCTION public.admin_settle_username_auction(p_auction uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare v_auc public.username_auctions%rowtype; v_owner uuid;
begin
  if session_user not in ('postgres','supabase_admin') then perform public.owner_assert(); end if;
  select * into v_auc from public.username_auctions where id = p_auction for update;
  if not found then raise exception 'auction_not_found'; end if;
  if v_auc.status not in ('active', 'ended') then
    raise exception 'auction_not_active';
  end if;
  if v_auc.current_bidder_id is null then raise exception 'no_bids'; end if;
  if exists (select 1 from public.profiles
              where lower(username) = v_auc.username
                and id <> v_auc.current_bidder_id)
     or exists (select 1 from public.chats where lower(username) = v_auc.username)
     or exists (select 1 from public.bots where lower(username) = v_auc.username) then
    raise exception 'username_in_use';
  end if;
  perform public.flash_lock_balances(array[v_auc.current_bidder_id]);
  update public.stars_balances
     set held_balance = held_balance - v_auc.current_bid_stars,
         updated_at = now()
   where user_id = v_auc.current_bidder_id
     and held_balance >= v_auc.current_bid_stars;
  if not found then raise exception 'escrow_missing'; end if;
  select id into v_owner from public.profiles
   where role = 'owner' and deleted_at is null limit 1;
  if v_owner is not null and v_owner <> v_auc.current_bidder_id then
    perform public.flash_stars_move(v_owner, v_auc.current_bid_stars,
      'marketplace_sale', 'username_auction', p_auction::text,
      'uname-auction-settle:' || p_auction::text,
      'username auction sale');
  end if;
  update public.username_bids set status = 'won'
   where auction_id = p_auction and status = 'active';
  update public.username_auctions set status = 'settled',
      winner_id = v_auc.current_bidder_id,
      final_price_stars = v_auc.current_bid_stars, updated_at = now()
   where id = p_auction;
  update public.premium_usernames set status = 'owned',
      owner_id = v_auc.current_bidder_id, owner_chat_id = null,
      acquired_at = now(), updated_at = now(), is_editable = false
   where username = v_auc.username;
  perform public.admin_audit('settle_username_auction', 'username', v_auc.username,
    jsonb_build_object('auction', p_auction, 'winner', v_auc.current_bidder_id,
                       'price', v_auc.current_bid_stars));
  return jsonb_build_object('ok', true, 'username', v_auc.username,
    'winner', v_auc.current_bidder_id, 'price', v_auc.current_bid_stars);
end $function$
;

create or replace function public.flash_economy_sweep()
returns jsonb language plpgsql security definer set search_path to 'public'
as $fn$
declare
  r record; v_give int := 0; v_market int := 0; v_uname int := 0;
  v_orders int := 0; v_inv int := 0; v_prem int := 0; v_err int := 0;
begin
  if session_user not in ('postgres','supabase_admin')
     and not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  perform public.freeze_expire_sweep();
  for r in select id from public.channel_giveaways
            where status='active' and ends_at <= now()
            order by ends_at limit 20 loop
    begin perform public.flash_giveaway_draw(r.id); v_give := v_give+1;
    exception when others then v_err := v_err+1; end;
  end loop;
  for r in select id from public.marketplace_listings
            where status='active' and sale_type='auction'
              and ends_at <= now() order by ends_at limit 50 loop
    begin perform public.flash_marketplace_settle_auction(r.id);
          v_market := v_market+1;
    exception when others then v_err := v_err+1; end;
  end loop;
  for r in select id, current_bidder_id from public.username_auctions
            where status in ('active','ended') and ends_at <= now()
            order by ends_at limit 50 loop
    begin
      if r.current_bidder_id is null then
        update public.username_auctions set status='ended',
          updated_at=now() where id=r.id and status='active';
        update public.premium_usernames set status='available',
          updated_at=now()
         where username=(select username from public.username_auctions
                          where id=r.id) and status='auction';
      else
        perform public.admin_settle_username_auction(r.id);
      end if;
      v_uname := v_uname+1;
    exception when others then v_err := v_err+1; end;
  end loop;
  update public.payment_orders set status='expired', updated_at=now()
   where status in ('pending','awaiting_payment')
     and expires_at is not null and expires_at <= now();
  get diagnostics v_orders = row_count;
  update public.miniapp_invoices set status='expired'
   where status='pending' and expires_at is not null
     and expires_at <= now();
  get diagnostics v_inv = row_count;
  update public.profiles set is_premium=false
   where is_premium and premium_until is not null
     and premium_until <= now();
  get diagnostics v_prem = row_count;
  return jsonb_build_object('giveaways',v_give,'marketplace',v_market,
    'username_auctions',v_uname,'orders_expired',v_orders,
    'invoices_expired',v_inv,'premium_expired',v_prem,'errors',v_err);
end $fn$;
revoke all on function public.flash_economy_sweep() from public, anon;
grant execute on function public.flash_economy_sweep() to authenticated;

-- Bot API auth must honour a bot freeze (Admin freeze scope=bot):
-- before, a frozen bot kept full Bot API access (only suspension
-- was checked), while in-app sending was frozen.
create or replace function public.bot_api_auth(p_token_hash text)
returns jsonb language sql stable security definer
set search_path to 'public' as $fn$
  select to_jsonb(b) - 'webhook_secret_hash'
  from public.bots b
  join public.bot_tokens t on t.bot_id = b.id
  where t.token_hash = p_token_hash and b.is_active
    and b.deleted_at is null
    and (b.suspended_until is null or b.suspended_until <= now())
    and not public.bot_frozen(b.id)
  limit 1;
$fn$;

-- bot_chat_members was readable by every authenticated user
-- (qual=true): anyone could enumerate which bots sit in which
-- chats. No client code reads it at c42; restrict to chat members,
-- the bot owner and Admin.
drop policy if exists bot_chat_members_read on public.bot_chat_members;
create policy bot_chat_members_read on public.bot_chat_members
  for select to authenticated using (
    public.is_owner_or_admin()
    or exists (select 1 from public.chat_members m
                where m.chat_id = bot_chat_members.chat_id
                  and m.user_id = auth.uid())
    or exists (select 1 from public.bots b
                where b.id = bot_chat_members.bot_id
                  and b.owner_id = auth.uid()));

-- Hot path: premium_usernames seq_scan=201767 at audit (20 rows);
-- every resolve goes through lower(username) which the PK cannot
-- serve. Same for due-row sweeps and freeze lookups.
create index if not exists premium_usernames_lower_idx
  on public.premium_usernames (lower(username));
create index if not exists channel_giveaways_due_idx
  on public.channel_giveaways (ends_at) where status='active';
create index if not exists marketplace_listings_due_idx
  on public.marketplace_listings (ends_at)
  where status='active' and sale_type='auction';
create index if not exists username_auctions_due_idx
  on public.username_auctions (ends_at)
  where status in ('active','ended');
create index if not exists payment_orders_expiry_idx
  on public.payment_orders (expires_at)
  where status in ('pending','awaiting_payment');
create index if not exists miniapp_invoices_expiry_idx
  on public.miniapp_invoices (expires_at) where status='pending';
create index if not exists freezes_target_user_idx
  on public.freezes (target_user) where lifted_at is null;
create index if not exists freezes_target_chat_idx
  on public.freezes (target_chat) where lifted_at is null;
create index if not exists freezes_target_bot_idx
  on public.freezes (target_bot) where lifted_at is null;
create index if not exists bot_chat_members_chat_idx
  on public.bot_chat_members (chat_id);
create index if not exists gift_transfers_ownership_idx
  on public.gift_transfers (ownership_id);

-- Every minute, like the original: results land without anyone
-- opening the app/Admin. Idempotent re-schedule.
select cron.unschedule('flash-economy-sweep')
 where exists (select 1 from cron.job
                where jobname='flash-economy-sweep');
select cron.schedule('flash-economy-sweep', '* * * * *',
  $$select public.flash_economy_sweep()$$);
