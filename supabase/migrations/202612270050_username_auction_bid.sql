-- Flash X username auction bidding (2026-12-27). Telegram
-- Supabase iupoiaczrjmuuiqawziy only. Gap: Admin could create /
-- settle / cancel auctions and the sheet showed the current bid,
-- but no user bid RPC existed, so bids never arrived anywhere,
-- and settle never consumed Stars. Now: bid holds Stars
-- (balance -> held), outbid refunds instantly, bids land in
-- username_bids + username_auctions.current_bid_* (Admin ->
-- مزادات اليوزرات shows them), settle consumes the winner's
-- hold to the platform owner, cancel refunds it. Internal
-- Stars only, no Fragment/TON.

create or replace function public.flash_place_username_bid(
  p_username text, p_amount bigint, p_idempotency_key text default null)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_me uuid := auth.uid();
  v_user text := lower(trim(both ' @' from coalesce(p_username, '')));
  v_key text := 'uname-bid:' || coalesce(v_me::text, '')
    || ':' || coalesce(nullif(left(trim(p_idempotency_key), 64), ''),
                        gen_random_uuid()::text);
  v_auc public.username_auctions%rowtype;
  v_min_next bigint; v_bal bigint; v_bid_id uuid;
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  perform public.flash_assert_can_spend(v_me);
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  if exists (select 1 from public.username_bids
              where idempotency_key = v_key) then
    return jsonb_build_object('username', v_user, 'duplicate', true);
  end if;
  select * into v_auc from public.username_auctions
   where username = v_user and status = 'active'
   order by created_at desc limit 1 for update;
  if not found then raise exception 'auction_not_found'; end if;
  if now() >= v_auc.ends_at then raise exception 'auction_ended'; end if;
  if v_auc.current_bidder_id = v_me then
    raise exception 'already_highest_bidder'; end if;
  v_min_next := case when coalesce(v_auc.current_bid_stars, 0) > 0
                     then v_auc.current_bid_stars + 1
                     else greatest(coalesce(v_auc.min_bid_stars, 1), 1)
                end;
  if p_amount is null or p_amount < v_min_next then
    raise exception 'bid_too_low'; end if;

  perform public.flash_lock_balances(
    array[v_me, v_auc.current_bidder_id]);
  v_bal := public.flash_stars_move(v_me, -p_amount,
    'marketplace_bid_hold', 'username_auction', v_auc.id::text,
    v_key || ':hold', 'username auction bid hold');
  update public.stars_balances
     set held_balance = held_balance + p_amount, updated_at = now()
   where user_id = v_me;
  -- Refund the outbid bidder in the same transaction.
  if v_auc.current_bidder_id is not null
     and coalesce(v_auc.current_bid_stars, 0) > 0 then
    update public.stars_balances
       set held_balance = held_balance - v_auc.current_bid_stars,
           updated_at = now()
     where user_id = v_auc.current_bidder_id
       and held_balance >= v_auc.current_bid_stars;
    if not found then raise exception 'escrow_missing'; end if;
    perform public.flash_stars_move(v_auc.current_bidder_id,
      v_auc.current_bid_stars, 'marketplace_bid_refund',
      'username_auction', v_auc.id::text,
      v_key || ':outbid-refund', 'username auction outbid refund');
    update public.username_bids set status = 'refunded'
     where auction_id = v_auc.id and status = 'active';
  end if;
  insert into public.username_bids(auction_id, bidder_id,
      amount_stars, status, idempotency_key)
  values (v_auc.id, v_me, p_amount, 'active', v_key)
  returning id into v_bid_id;
  update public.username_auctions
     set current_bid_stars = p_amount, current_bidder_id = v_me,
         ends_at = case when ends_at - now() < interval '5 minutes'
                        then now() + interval '5 minutes'
                        else ends_at end,
         updated_at = now()
   where id = v_auc.id
  returning * into v_auc;
  perform public.flash_economy_event('username_auction_bid',
    'username_auction', v_auc.id::text, jsonb_build_object(
      'username', v_user, 'bidder_id', v_me,
      'amount_stars', p_amount, 'ends_at', v_auc.ends_at));
  return jsonb_build_object('username', v_user, 'bid_id', v_bid_id,
    'current_bid_stars', p_amount, 'ends_at', v_auc.ends_at,
    'balance', v_bal, 'duplicate', false);
end $function$;

-- Settle: consume the winner's held Stars to the platform
-- owner (previously the username moved for free).
create or replace function public.admin_settle_username_auction(p_auction uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare v_auc public.username_auctions%rowtype; v_owner uuid;
begin
  perform public.owner_assert();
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
end $function$;

-- Cancel: refund the held bid (previously it stayed held).
create or replace function public.admin_cancel_username_auction(p_auction uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare v_auc public.username_auctions%rowtype;
begin
  perform public.owner_assert();
  select * into v_auc from public.username_auctions where id = p_auction for update;
  if not found then raise exception 'auction_not_found'; end if;
  if v_auc.status not in ('scheduled', 'active', 'ended') then
    raise exception 'auction_not_active';
  end if;
  if v_auc.current_bidder_id is not null
     and coalesce(v_auc.current_bid_stars, 0) > 0 then
    perform public.flash_lock_balances(array[v_auc.current_bidder_id]);
    update public.stars_balances
       set held_balance = held_balance - v_auc.current_bid_stars,
           updated_at = now()
     where user_id = v_auc.current_bidder_id
       and held_balance >= v_auc.current_bid_stars;
    if not found then raise exception 'escrow_missing'; end if;
    perform public.flash_stars_move(v_auc.current_bidder_id,
      v_auc.current_bid_stars, 'marketplace_bid_refund',
      'username_auction', p_auction::text,
      'uname-auction-cancel:' || p_auction::text,
      'username auction cancel refund');
    update public.username_bids set status = 'refunded'
     where auction_id = p_auction and status = 'active';
  end if;
  update public.username_auctions set status = 'cancelled', updated_at = now()
   where id = p_auction;
  update public.premium_usernames set status = 'available', updated_at = now()
   where username = v_auc.username and status = 'auction';
  perform public.admin_audit('cancel_username_auction', 'username', v_auc.username,
    jsonb_build_object('auction', p_auction));
  return jsonb_build_object('ok', true);
end $function$;
