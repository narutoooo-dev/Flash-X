-- Flash X 13.5.10 round, server part 2 (Flash X project only).
--
-- 1) Username auction: admin_create_username_auction alone required
--    5-32 chars while the table/reserve/grant paths allow shorter
--    premium names, so a 4-letter name (mond) was refused with
--    bad_username. Relax this one check to 4-32 ({3,31}); every other
--    condition (owner only, terms, in-use, owned, reserved, already
--    active) is unchanged. The auction then shows to users through
--    the existing flash_public_usernames / collectible_username_info.
--
-- 2) +888 anonymous login: the last attempt created no session and
--    no code message; the generic client alert was a transport/HTTP
--    failure (FLASH_ERROR), not an unowned number. anon runs with
--    statement_timeout=3s and this function has historically taken
--    up to 2.2s (first successful login also creates the independent
--    account inside the same transaction). Raise the function-level
--    statement_timeout to 15s for the two start_phone_verification
--    overloads only, return a distinct server_busy error (instead of
--    an anonymous 500) for lock/deadlock/serialization failures, and
--    log failed attempts by phone fingerprint only (never the
--    number). Malformed 888-prefixed numbers and inactive owned
--    numbers now answer anonymous_number_unavailable immediately
--    instead of falling through to the ordinary bot path.
--
-- 3) Gift Market: the market showed user resale listings only and
--    there were zero active ones, so it looked empty although the
--    catalog has 26 collectible gifts. Add explicit platform lots:
--    marketplace_listings.source ('user'/'platform'), an admin RPC
--    that mints serial copies for the real platform/official account
--    within the supply quota and lists them atomically (default
--    price stars_price + upgrade_stars, editable), an admin catalog
--    RPC for the ready list, and an admin cancel that returns the
--    copy to platform inventory (never deletes). A sync trigger
--    keeps gift_ownership.resale_stars (what the client displays)
--    equal to the active fixed listing price (what purchase uses),
--    so display and purchase share one source of truth. No listing
--    is ever attributed to a fake user: platform lots carry
--    source='platform' and the platform owner as seller.

-- ---------- 1) username auction: 4-32 chars ----------
create or replace function public.admin_create_username_auction(
    p_username text, p_min_bid bigint, p_hours integer)
 returns jsonb
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
declare v_id uuid; v_user text := lower(trim(both ' @' from coalesce(p_username, '')));
  v_status text;
begin
  perform public.owner_assert();
  if v_user !~ '^[a-z][a-z0-9_]{3,31}$' then raise exception 'bad_username'; end if;
  if p_min_bid is null or p_min_bid <= 0
     or p_hours is null or p_hours < 1 or p_hours > 24 * 30 then
    raise exception 'bad_auction_terms';
  end if;
  if exists (select 1 from public.profiles where lower(username) = v_user)
     or exists (select 1 from public.chats where lower(username) = v_user)
     or exists (select 1 from public.bots where lower(username) = v_user) then
    raise exception 'username_in_use';
  end if;
  if exists (select 1 from public.username_auctions
              where username = v_user and status in ('scheduled', 'active')) then
    raise exception 'auction_already_active';
  end if;
  select status into v_status from public.premium_usernames where username = v_user;
  if v_status = 'owned' then raise exception 'username_owned'; end if;
  if v_status in ('reserved', 'blocked') then raise exception 'username_reserved'; end if;
  insert into public.premium_usernames(username, kind, status, price_stars)
  values (v_user, 'premium', 'auction', p_min_bid)
  on conflict (username) do update set status = 'auction',
      price_stars = excluded.price_stars, updated_at = now()
  where public.premium_usernames.status <> 'owned';
  if not found then raise exception 'username_owned'; end if;
  insert into public.username_auctions(username, status, starts_at, ends_at, min_bid_stars)
  values (v_user, 'active', now(), now() + make_interval(hours => p_hours), p_min_bid)
  returning id into v_id;
  perform public.admin_audit('create_username_auction', 'username', v_user,
    jsonb_build_object('auction', v_id, 'min_bid', p_min_bid, 'hours', p_hours));
  return jsonb_build_object('auction_id', v_id, 'username', v_user);
end $function$;

-- ---------- 2) +888 start: timeout, server_busy, fingerprint log ----------
create table if not exists public.phone_verification_attempts (
  id bigint generated always as identity primary key,
  phone_hash text not null,
  app_target text not null default 'main',
  error text not null,
  created_at timestamptz not null default now()
);
alter table public.phone_verification_attempts enable row level security;
drop policy if exists phone_verification_attempts_admin_read
  on public.phone_verification_attempts;
create policy phone_verification_attempts_admin_read
  on public.phone_verification_attempts
  for select using (public.is_owner_or_admin());

create or replace function public.start_phone_verification(
    p_phone text, p_app_target text)
 returns jsonb
 language plpgsql
 security definer
 set search_path to 'public'
 set statement_timeout to '15s'
as $function$
declare
  v_phone text := public.normalize_phone_digits(p_phone);
  v_target text := case when p_app_target in ('main', 'admin', 'beta')
                        then p_app_target else 'main' end;
  v_bot text;
  v_code text;
  v_id uuid;
  v_hash text;
  v_count int;
  v_oldest timestamptz;
  v_owner uuid;
  v_chat uuid;
  v_bot_id uuid;
  v_locale text;
  v_text text;
begin
  if length(v_phone) < 7 or length(v_phone) > 15 then
    return jsonb_build_object('error', 'phone_invalid');
  end if;
  -- A number in the anonymous +888 range that is not exactly
  -- 888 + 8 digits is not a collectible number: answer with the
  -- original invalid-number result at once, never fall through to
  -- the ordinary verification-bot path.
  if v_phone like '888%' and v_phone !~ '^888[0-9]{8}$' then
    return jsonb_build_object('error',
      'anonymous_number_unavailable');
  end if;
  v_hash := public.hash_secret(v_phone);
  select count(*), min(created_at) into v_count, v_oldest
    from public.phone_verification_sessions
   where phone_hash = v_hash
     and created_at > now() - interval '10 minutes';
  if v_count >= 8 then
    return jsonb_build_object('error', 'flood_wait',
      'retry_after_seconds',
      greatest(1, ceil(extract(epoch from
        (v_oldest + interval '10 minutes' - now())))::int));
  end if;
  select count(*), min(created_at) into v_count, v_oldest
    from public.phone_verification_sessions
   where phone_hash = v_hash
     and created_at > now() - interval '1 hour';
  if v_count >= 20 then
    return jsonb_build_object('error', 'flood_wait',
      'retry_after_seconds',
      greatest(1, ceil(extract(epoch from
        (v_oldest + interval '1 hour' - now())))::int));
  end if;
  update public.phone_verification_sessions set status = 'cancelled'
   where phone_hash = v_hash and status = 'pending'
     and app_target = v_target;
  v_code := lpad((floor(random() * 1000000))::int::text, 6, '0');

  -- Anonymous collectible number: code goes to the owner's Flash
  -- Messenger chat, never back to the requesting device.
  if v_phone ~ '^888[0-9]{8}$' then
    select owner_id into v_owner from public.anonymous_numbers
     where number = v_phone and status = 'owned'
       and owner_id is not null and coalesce(is_active, true);
    if v_owner is null then
      return jsonb_build_object('error',
        'anonymous_number_unavailable');
    end if;
    v_chat := public.flash_official_chat(v_owner);
    select id into v_bot_id from public.bots
     where username = 'flashmessenger';
    if v_chat is null or v_bot_id is null then
      return jsonb_build_object('error', 'bot_not_configured');
    end if;
    insert into public.phone_verification_sessions
      (phone_hash, code_hash, purpose, channel, app_target,
       user_id, expires_at)
    values (v_hash, public.hash_secret(v_code),
            'login', 'flash_messenger', v_target,
            public.ensure_anonymous_account(v_phone), now() + interval '10 minutes')
    returning id into v_id;
    select locale into v_locale from public.user_sessions
     where user_id = v_owner and locale is not null
     order by last_active_at desc nulls last limit 1;
    if coalesce(v_locale, '') like 'ar%' then
      v_text := 'رمز تسجيل الدخول: ' || v_code || chr(10) || chr(10)
        || 'استخدم هذا الرمز لتسجيل الدخول برقمك المجهول +'
        || v_phone || '. لا تعطِ هذا الرمز لأي شخص، حتى لو ادّعى '
        || 'أنه من فريق Flash Team.' || chr(10) || chr(10)
        || 'إذا لم تطلب تسجيل الدخول، فتجاهل هذه الرسالة.';
    else
      v_text := 'Login code: ' || v_code || chr(10) || chr(10)
        || 'Use this code to sign in with your anonymous number +'
        || v_phone || '. Do not give this code to anyone, even if '
        || 'they claim to be from the Flash Team.' || chr(10)
        || chr(10)
        || 'If you did not request sign-in, ignore this message.';
    end if;
    insert into public.messages (chat_id, sender_id, sender_bot_id,
        text, kind, media)
    values (v_chat, null, v_bot_id, v_text, 'text',
        jsonb_build_object('flash_kind', 'anonymous_login_code'));
    return jsonb_build_object('session_id', v_id,
      'channel', 'flash_messenger', 'app_target', v_target,
      'expires_at', now() + interval '10 minutes');
  end if;

  select value #>> '{}' into v_bot from public.app_config
   where key = 'telegram_bot_username';
  if v_bot is null or v_bot = '' then
    return jsonb_build_object('error', 'bot_not_configured');
  end if;
  insert into public.phone_verification_sessions
    (phone_hash, code_hash, purpose, channel, app_target, expires_at)
  values (v_hash, public.hash_secret(v_code),
          'login', 'telegram_bot', v_target,
          now() + interval '10 minutes')
  returning id into v_id;
  return jsonb_build_object('session_id', v_id, 'code', v_code,
    'channel', 'telegram_bot',
    'bot_username', v_bot, 'app_target', v_target,
    'expires_at', now() + interval '10 minutes');
exception
  when lock_not_available or deadlock_detected
       or serialization_failure then
    -- Distinct, honest busy result instead of an anonymous 500.
    -- Only the phone fingerprint is logged, never the number.
    insert into public.phone_verification_attempts
      (phone_hash, app_target, error)
    values (coalesce(v_hash, public.hash_secret(v_phone)),
            v_target, 'server_busy');
    return jsonb_build_object('error', 'server_busy');
end $function$;

alter function public.start_phone_verification(text)
  set statement_timeout to '15s';

-- ---------- 3) Gift Market platform lots ----------
alter table public.marketplace_listings
  add column if not exists source text not null default 'user';
alter table public.marketplace_listings
  drop constraint if exists marketplace_listings_source_check;
alter table public.marketplace_listings
  add constraint marketplace_listings_source_check
  check (source in ('user', 'platform'));
create index if not exists marketplace_listings_source_active_idx
  on public.marketplace_listings (source, item_type, status);

alter table public.gift_ownership
  drop constraint if exists gift_ownership_acquired_via_check;
alter table public.gift_ownership
  add constraint gift_ownership_acquired_via_check
  check (acquired_via = any (array['purchase', 'gift', 'auction',
    'admin_grant', 'resale', 'craft', 'platform_market']));

-- Display/purchase one source of truth: an active fixed gift listing
-- is exactly what gift_ownership.resale_stars shows; anything else
-- (cancelled, sold, expired, auction) clears the displayed price
-- unless another active fixed listing for the same copy exists.
create or replace function public.flash_marketplace_sync_resale()
 returns trigger
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
begin
  if new.item_type <> 'gift' or new.ownership_id is null then
    return new;
  end if;
  perform set_config('flash.gift_transfer', '1', true);
  if new.status = 'active' and new.sale_type = 'fixed' then
    update public.gift_ownership
       set resale_stars = new.price_stars,
           listed_at = coalesce(listed_at, now()),
           is_displayed = true
     where id = new.ownership_id and status = 'owned';
  elsif not exists (select 1 from public.marketplace_listings
                     where ownership_id = new.ownership_id
                       and status = 'active'
                       and sale_type = 'fixed'
                       and id <> new.id) then
    update public.gift_ownership
       set resale_stars = null, listed_at = null
     where id = new.ownership_id;
  end if;
  return new;
end $function$;

drop trigger if exists marketplace_listings_sync_resale
  on public.marketplace_listings;
create trigger marketplace_listings_sync_resale
  after insert or update of status, price_stars, sale_type
  on public.marketplace_listings
  for each row execute function public.flash_marketplace_sync_resale();

-- Ready-list data for Admin: the collectible catalog with default
-- platform price and remaining supply. No typed keys in Admin.
create or replace function public.admin_marketplace_platform_catalog()
 returns jsonb
 language plpgsql
 stable security definer
 set search_path to 'public'
as $function$
begin
  perform public.admin_assert();
  return coalesce((select jsonb_agg(jsonb_build_object(
        'slug', g.slug, 'name', g.name,
        'stars_price', g.stars_price,
        'upgrade_stars', g.upgrade_stars,
        'default_price', g.stars_price + g.upgrade_stars,
        'supply_total', g.supply_total,
        'supply_minted', g.supply_minted,
        'remaining', case when g.supply_total is null then null
                          else g.supply_total - g.supply_minted end,
        'active_platform_lots', (select count(*)
            from public.marketplace_listings l
            join public.gift_ownership o on o.id = l.ownership_id
           where o.gift_id = g.id and l.status = 'active'
             and l.source = 'platform'),
        'active_user_lots', (select count(*)
            from public.marketplace_listings l
            join public.gift_ownership o on o.id = l.ownership_id
           where o.gift_id = g.id and l.status = 'active'
             and l.source = 'user'))
      order by g.stars_price, g.slug)
    from public.gifts_catalog g
   where g.is_active and g.upgrade_stars is not null
     and not coalesce(g.is_craft_only, false)), '[]'::jsonb);
end $function$;

-- Mint platform copies (serials, within supply) and list them.
create or replace function public.admin_marketplace_seed_platform_lots(
    p_slug text, p_quantity integer,
    p_price bigint default null,
    p_idempotency_key text default null)
 returns jsonb
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
declare
  v_gift public.gifts_catalog%rowtype;
  v_seller uuid := public.flash_platform_owner();
  v_price bigint;
  v_base text;
  v_serial int;
  v_own uuid;
  v_listing uuid;
  v_serials int[] := '{}';
  v_listings uuid[] := '{}';
  i int;
begin
  perform public.admin_assert();
  if v_seller is null then raise exception 'platform_owner_missing'; end if;
  if p_quantity is null or p_quantity < 1 or p_quantity > 50 then
    raise exception 'bad_quantity';
  end if;
  select * into v_gift from public.gifts_catalog
   where slug = p_slug and is_active
     and upgrade_stars is not null
     and not coalesce(is_craft_only, false)
   for update;
  if not found then raise exception 'not_collectible'; end if;
  v_price := coalesce(p_price, v_gift.stars_price + v_gift.upgrade_stars);
  if v_price <= 0 then raise exception 'bad_price'; end if;
  v_base := 'platform-seed:' || auth.uid()::text || ':'
    || coalesce(nullif(left(trim(coalesce(p_idempotency_key, '')), 64), ''),
                gen_random_uuid()::text);
  perform pg_advisory_xact_lock(hashtextextended(v_base, 0));
  if exists (select 1 from public.marketplace_listings
              where idempotency_key like v_base || ':%') then
    return jsonb_build_object('slug', p_slug, 'source', 'platform',
      'duplicate', true,
      'quantity', (select count(*) from public.marketplace_listings
                    where idempotency_key like v_base || ':%'));
  end if;
  if v_gift.supply_total is not null
     and v_gift.supply_minted + p_quantity > v_gift.supply_total then
    raise exception 'supply_exhausted';
  end if;
  select coalesce(max(serial_number), 0) into v_serial
    from public.gift_ownership where gift_id = v_gift.id;
  for i in 1..p_quantity loop
    v_serial := v_serial + 1;
    insert into public.gift_ownership(gift_id, owner_id,
        acquired_via, acquired_from, serial_number, upgraded_at,
        is_displayed, resale_stars, listed_at, value_stars)
    values (v_gift.id, v_seller, 'platform_market', v_seller,
        v_serial, now(), true, v_price, now(), v_price)
    returning id into v_own;
    insert into public.marketplace_listings(seller_id, item_type,
        ownership_id, sale_type, price_stars, commission_bps,
        status, source, idempotency_key)
    values (v_seller, 'gift', v_own, 'fixed', v_price, 0,
        'active', 'platform', v_base || ':' || i)
    returning id into v_listing;
    v_serials := v_serials || v_serial;
    v_listings := v_listings || v_listing;
  end loop;
  update public.gifts_catalog
     set supply_minted = supply_minted + p_quantity
   where id = v_gift.id;
  perform public.admin_audit('seed_platform_lots',
    'gift', v_gift.slug,
    jsonb_build_object('source', 'platform', 'quantity', p_quantity,
      'price_stars', v_price, 'serials', to_jsonb(v_serials),
      'seller_id', v_seller));
  perform public.flash_economy_event('platform_lots_seeded',
    'gift', v_gift.slug,
    jsonb_build_object('source', 'platform', 'quantity', p_quantity,
      'price_stars', v_price));
  return jsonb_build_object('slug', v_gift.slug, 'source', 'platform',
    'quantity', p_quantity, 'price_stars', v_price,
    'serials', to_jsonb(v_serials),
    'listing_ids', to_jsonb(v_listings), 'duplicate', false);
end $function$;

-- Cancel a platform lot: the copy returns to platform inventory
-- (still owned by the platform account), it is never deleted.
create or replace function public.admin_marketplace_cancel_platform_lot(
    p_listing uuid)
 returns jsonb
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
declare v_l public.marketplace_listings%rowtype;
begin
  perform public.admin_assert();
  select * into v_l from public.marketplace_listings
   where id = p_listing;
  if not found then raise exception 'listing_not_found'; end if;
  if v_l.source <> 'platform' then
    raise exception 'not_platform_lot';
  end if;
  return public.flash_marketplace_cancel_listing(p_listing,
           'platform lot cancelled by admin')
    || jsonb_build_object('source', 'platform',
         'returned_to_platform_inventory', true);
end $function$;

revoke all on function public.admin_marketplace_platform_catalog()
  from public, anon;
revoke all on function public.admin_marketplace_seed_platform_lots(
  text, integer, bigint, text) from public, anon;
revoke all on function public.admin_marketplace_cancel_platform_lot(uuid)
  from public, anon;
grant execute on function public.admin_marketplace_platform_catalog()
  to authenticated, service_role;
grant execute on function public.admin_marketplace_seed_platform_lots(
  text, integer, bigint, text) to authenticated, service_role;
grant execute on function public.admin_marketplace_cancel_platform_lot(uuid)
  to authenticated, service_role;

-- Purchase replay: a retry with the same idempotency key after the
-- lot sold must replay the original result, not gift_unavailable.
create or replace function public.buy_resale_gift_v2(
    p_slug text, p_serial integer, p_recipient uuid,
    p_recipient_chat uuid, p_message text, p_hide_name boolean,
    p_idempotency_key text, p_message_entities jsonb default '[]'::jsonb)
 returns jsonb
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
declare
  v_listing uuid;
  v_existing public.stars_ledger%rowtype;
begin
  if auth.uid() is not null
     and nullif(left(trim(coalesce(p_idempotency_key, '')), 64), '')
         is not null then
    select * into v_existing from public.stars_ledger
     where idempotency_key = 'market-buy:' || auth.uid()::text || ':'
           || left(trim(p_idempotency_key), 64) || ':buy';
    if found then
      return jsonb_build_object('listing_id', v_existing.ref_id,
        'status', 'sold', 'balance', v_existing.balance_after,
        'duplicate', true);
    end if;
  end if;
  select l.id into v_listing
    from public.marketplace_listings l
    join public.gift_ownership o on o.id = l.ownership_id
    join public.gifts_catalog g on g.id = o.gift_id
   where g.slug = p_slug and o.serial_number = p_serial
     and l.status = 'active' and l.sale_type = 'fixed';
  if v_listing is null then raise exception 'gift_unavailable'; end if;
  return public.flash_marketplace_buy(v_listing, p_recipient,
    p_recipient_chat, p_message, p_hide_name, p_idempotency_key,
    p_message_entities);
end $function$;
