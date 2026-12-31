-- Anonymous (+888) collectible numbers, Fragment-style, on Flash X's
-- own server (2026-12-31). Numbers are collectibles like premium
-- usernames: owner-priced inventory, Stars purchase, resale listing
-- with the marketplace commission, assign-as-displayed-number.
-- Public read RPCs also serve flash.deltadev.me (numbers, usernames,
-- gifts) with no auth, exactly like Fragment's public pages.

create table if not exists public.anonymous_numbers (
  number text primary key check (number ~ '^888[0-9]{8}$'),
  status text not null default 'available'
    check (status in ('available','owned','reserved')),
  owner_id uuid references public.profiles(id) on delete set null,
  price_stars bigint check (price_stars is null or price_stars > 0),
  resale_stars bigint check (resale_stars is null or resale_stars > 0),
  listed_at timestamptz,
  acquired_at timestamptz,
  is_active boolean not null default false,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  check ((status = 'owned') = (owner_id is not null)),
  check (resale_stars is null or status = 'owned')
);
create index if not exists anonymous_numbers_owner_idx
  on public.anonymous_numbers(owner_id) where owner_id is not null;
create index if not exists anonymous_numbers_market_idx
  on public.anonymous_numbers(status, resale_stars, price_stars);

alter table public.profiles
  add column if not exists anonymous_number text
    references public.anonymous_numbers(number) on delete set null;

alter table public.anonymous_numbers enable row level security;
drop policy if exists anonymous_numbers_read on public.anonymous_numbers;
create policy anonymous_numbers_read on public.anonymous_numbers
  for select to authenticated using (true);
drop policy if exists anonymous_numbers_admin_write
  on public.anonymous_numbers;
create policy anonymous_numbers_admin_write on public.anonymous_numbers
  for all to authenticated
  using (public.is_owner_or_admin())
  with check (public.is_owner_or_admin());

-- A displayed anonymous number must really be owned by that profile;
-- direct profiles updates cannot fake one.
create or replace function public.guard_anonymous_number()
returns trigger language plpgsql security definer
set search_path to 'public' as $$
begin
  if new.anonymous_number is not null
     and (tg_op = 'INSERT'
          or new.anonymous_number is distinct from old.anonymous_number)
     and not exists (select 1 from public.anonymous_numbers n
                      where n.number = new.anonymous_number
                        and n.owner_id = new.id
                        and n.status = 'owned') then
    raise exception 'anonymous_number_not_owned';
  end if;
  return new;
end $$;
drop trigger if exists guard_anonymous_number on public.profiles;
create trigger guard_anonymous_number
  before insert or update of anonymous_number on public.profiles
  for each row execute function public.guard_anonymous_number();

create or replace function public.flash_number_normalize(p text)
returns text language sql immutable as $$
  select regexp_replace(coalesce(p,''), '[^0-9]', '', 'g')
$$;

create or replace function public.flash_number_json(
  n public.anonymous_numbers)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare
  v_cfg jsonb := public.flash_extra_config();
  v_owner_name text; v_owner_username text;
begin
  if n.owner_id is not null then
    select coalesce(nullif(p.display_name,''), p.username), p.username
      into v_owner_name, v_owner_username
      from public.profiles p where p.id = n.owner_id;
  end if;
  return jsonb_build_object(
    'collectible', true,
    'number', n.number,
    'status', n.status,
    'price_stars', n.price_stars,
    'resale_stars', n.resale_stars,
    'listed_at', n.listed_at,
    'acquired_at', n.acquired_at,
    'created_at', n.created_at,
    'updated_at', n.updated_at,
    'owner_id', n.owner_id,
    'owner_name', v_owner_name,
    'owner_username', v_owner_username,
    'is_mine', auth.uid() is not null and n.owner_id = auth.uid(),
    'is_active', n.is_active,
    'purchasable', (n.status = 'available'
        and coalesce(n.price_stars,0) > 0)
      or (n.status = 'owned' and n.resale_stars is not null
        and (auth.uid() is null or n.owner_id <> auth.uid())),
    'marketplace_enabled',
      coalesce((v_cfg->>'marketplace_enabled')::boolean, false),
    'marketplace_commission_bps',
      coalesce((v_cfg->>'marketplace_commission_bps')::int, 0),
    'marketplace_min_price_stars',
      coalesce((v_cfg->>'marketplace_min_price_stars')::bigint, 10),
    'marketplace_max_price_stars',
      coalesce((v_cfg->>'marketplace_max_price_stars')::bigint, 1000000),
    'url', 'https://flash.deltadev.me/number/+' || n.number);
end $$;

create or replace function public.flash_number_info(p_number text)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare n public.anonymous_numbers;
begin
  select * into n from public.anonymous_numbers
   where number = public.flash_number_normalize(p_number);
  if not found then return null; end if;
  return public.flash_number_json(n);
end $$;

create or replace function public.flash_numbers_browse(
  p_query text default null, p_limit int default 60,
  p_offset int default 0)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_q text := public.flash_number_normalize(p_query);
begin
  return coalesce((select jsonb_agg(public.flash_number_json(n)
        order by coalesce(n.resale_stars, n.price_stars, 0), n.number)
      from (select * from public.anonymous_numbers
             where (status = 'available'
                    or resale_stars is not null
                    or (auth.uid() is not null
                        and owner_id = auth.uid()))
               and (v_q = '' or number like '%' || v_q || '%')
             order by coalesce(resale_stars, price_stars, 0), number
             limit least(greatest(coalesce(p_limit,60),1),200)
             offset greatest(coalesce(p_offset,0),0)) n),
    '[]'::jsonb);
end $$;

create or replace function public.buy_anonymous_number(
  p_number text, p_idempotency_key text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_me uuid := auth.uid();
  v_num text := public.flash_number_normalize(p_number);
  n public.anonymous_numbers;
  v_price bigint; v_seller uuid; v_commission bigint := 0;
  v_net bigint; v_owner uuid; v_bal bigint;
  v_key text := 'anon-num:' || coalesce(
    nullif(left(trim(coalesce(p_idempotency_key,'')),100),''),
    gen_random_uuid()::text);
  v_cfg jsonb := public.flash_extra_config();
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  perform public.flash_assert_can_spend(v_me);
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  if exists (select 1 from public.stars_ledger
              where idempotency_key = v_key || ':buy') then
    return jsonb_build_object('number', v_num, 'status', 'owned',
      'duplicate', true);
  end if;
  select * into n from public.anonymous_numbers
   where number = v_num for update;
  if not found then raise exception 'number_not_found'; end if;
  if n.status = 'available' and coalesce(n.price_stars,0) > 0 then
    v_price := n.price_stars; v_seller := null;
  elsif n.status = 'owned' and n.resale_stars is not null
        and n.owner_id <> v_me then
    if not coalesce((v_cfg->>'marketplace_enabled')::boolean,false)
    then raise exception 'marketplace_disabled'; end if;
    v_price := n.resale_stars; v_seller := n.owner_id;
  else
    raise exception 'number_unavailable';
  end if;
  v_owner := public.flash_platform_owner();
  perform public.flash_lock_balances(
    array[v_me, v_seller, v_owner]);
  v_bal := public.flash_stars_move(v_me, -v_price,
    'marketplace_buy', 'anonymous_number', v_num,
    v_key || ':buy', 'anonymous number purchase');
  if v_seller is not null then
    v_commission := (v_price * coalesce(
      (v_cfg->>'marketplace_commission_bps')::int,0)) / 10000;
    v_net := v_price - v_commission;
    perform public.flash_stars_move(v_seller, v_net,
      'marketplace_sale', 'anonymous_number', v_num,
      v_key || ':sale', 'anonymous number sale proceeds');
    if v_commission > 0 then
      if v_owner is not null and v_owner <> v_seller then
        perform public.flash_stars_move(v_owner, v_commission,
          'marketplace_commission', 'anonymous_number', v_num,
          v_key || ':commission', 'anonymous number commission');
      else
        perform public.flash_stars_move(v_seller, v_commission,
          'marketplace_commission', 'anonymous_number', v_num,
          v_key || ':commission-return',
          'anonymous number commission returned');
        v_net := v_price; v_commission := 0;
      end if;
    end if;
    -- Seller no longer displays a number they sold.
    update public.profiles set anonymous_number = null
     where id = v_seller and anonymous_number = v_num;
  end if;
  update public.anonymous_numbers
     set status = 'owned', owner_id = v_me,
         resale_stars = null, listed_at = null, is_active = false,
         acquired_at = now(), updated_at = now()
   where number = v_num;
  perform public.flash_economy_event('anonymous_number_sold',
    'anonymous_number', v_num, jsonb_build_object(
      'buyer_id', v_me, 'seller_id', v_seller,
      'price_stars', v_price, 'commission_stars', v_commission,
      'seller_net_stars', v_net));
  return jsonb_build_object('number', v_num, 'status', 'owned',
    'price_stars', v_price, 'commission_stars', v_commission,
    'balance', v_bal, 'duplicate', false);
end $$;

create or replace function public.list_anonymous_number(
  p_number text, p_price bigint)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_cfg jsonb := public.flash_extra_config();
  v_num text := public.flash_number_normalize(p_number);
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  if not coalesce((v_cfg->>'marketplace_enabled')::boolean,false)
  then raise exception 'marketplace_disabled'; end if;
  if p_price is null
     or p_price < coalesce(
       (v_cfg->>'marketplace_min_price_stars')::bigint,10)
     or p_price > coalesce(
       (v_cfg->>'marketplace_max_price_stars')::bigint,1000000)
  then raise exception 'bad_price'; end if;
  update public.anonymous_numbers
     set resale_stars = p_price, listed_at = now(),
         updated_at = now()
   where number = v_num and owner_id = auth.uid()
     and status = 'owned';
  if not found then raise exception 'number_unavailable'; end if;
  return public.flash_number_info(v_num);
end $$;

create or replace function public.unlist_anonymous_number(
  p_number text)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_num text := public.flash_number_normalize(p_number);
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  update public.anonymous_numbers
     set resale_stars = null, listed_at = null, updated_at = now()
   where number = v_num and owner_id = auth.uid()
     and status = 'owned';
  if not found then raise exception 'number_unavailable'; end if;
  return public.flash_number_info(v_num);
end $$;

-- Assign an owned number as the displayed profile number (original
-- collectible-phone row), or clear it with p_number null/empty.
create or replace function public.assign_anonymous_number(
  p_number text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_num text := public.flash_number_normalize(p_number);
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  if v_num = '' then
    update public.anonymous_numbers set is_active = false,
      updated_at = now()
     where owner_id = auth.uid() and is_active;
    update public.profiles set anonymous_number = null
     where id = auth.uid();
    return jsonb_build_object('number', null, 'is_active', false);
  end if;
  update public.anonymous_numbers set is_active = false,
    updated_at = now()
   where owner_id = auth.uid() and is_active
     and number <> v_num;
  update public.anonymous_numbers set is_active = true,
    updated_at = now()
   where number = v_num and owner_id = auth.uid()
     and status = 'owned';
  if not found then raise exception 'number_unavailable'; end if;
  update public.profiles set anonymous_number = v_num
   where id = auth.uid();
  return public.flash_number_info(v_num);
end $$;

-- Admin controls (owner/admin only, server-enforced).
create or replace function public.admin_upsert_anonymous_number(
  p_number text, p_price bigint, p_status text default 'available')
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_num text := public.flash_number_normalize(p_number);
begin
  if not public.is_owner_or_admin()
  then raise exception 'not_admin'; end if;
  if v_num !~ '^888[0-9]{8}$' then raise exception 'bad_number'; end if;
  if p_status not in ('available','reserved')
  then raise exception 'bad_status'; end if;
  insert into public.anonymous_numbers(number, status, price_stars)
  values (v_num, p_status, nullif(p_price,0))
  on conflict (number) do update
    set price_stars = excluded.price_stars,
        status = case when public.anonymous_numbers.status = 'owned'
                      then 'owned' else excluded.status end,
        updated_at = now();
  return public.flash_number_info(v_num);
end $$;

create or replace function public.admin_grant_anonymous_number(
  p_number text, p_username text)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_num text := public.flash_number_normalize(p_number);
  v_target uuid;
begin
  if not public.is_owner_or_admin()
  then raise exception 'not_admin'; end if;
  select id into v_target from public.profiles
   where lower(username) = lower(trim(both ' @' from
     coalesce(p_username,''))) and deleted_at is null;
  if v_target is null then raise exception 'user_not_found'; end if;
  update public.anonymous_numbers
     set status = 'owned', owner_id = v_target,
         resale_stars = null, listed_at = null, is_active = false,
         acquired_at = now(), updated_at = now()
   where number = v_num;
  if not found then raise exception 'number_not_found'; end if;
  update public.profiles set anonymous_number = null
   where anonymous_number = v_num and id <> v_target;
  return public.flash_number_info(v_num);
end $$;

create or replace function public.admin_revoke_anonymous_number(
  p_number text)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_num text := public.flash_number_normalize(p_number);
begin
  if not public.is_owner_or_admin()
  then raise exception 'not_admin'; end if;
  update public.profiles set anonymous_number = null
   where anonymous_number = v_num;
  update public.anonymous_numbers
     set status = 'available', owner_id = null,
         resale_stars = null, listed_at = null, is_active = false,
         acquired_at = null, updated_at = now()
   where number = v_num;
  if not found then raise exception 'number_not_found'; end if;
  return public.flash_number_info(v_num);
end $$;

create or replace function public.admin_anonymous_numbers_stats()
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  if not public.is_owner_or_admin()
  then raise exception 'not_admin'; end if;
  return (select jsonb_build_object(
    'total', count(*),
    'available', count(*) filter (where status = 'available'),
    'owned', count(*) filter (where status = 'owned'),
    'reserved', count(*) filter (where status = 'reserved'),
    'listed', count(*) filter (where resale_stars is not null))
    from public.anonymous_numbers);
end $$;

-- Public Fragment-style pages on flash.deltadev.me: usernames and
-- gifts lists/details, anon-safe, server data only.
create or replace function public.flash_public_usernames(
  p_query text default null, p_limit int default 60,
  p_offset int default 0)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_q text := lower(trim(both ' @' from coalesce(p_query,'')));
begin
  return coalesce((select jsonb_agg(row order by price, username)
    from (select jsonb_build_object(
            'username', u.username, 'status', u.status,
            'kind', u.kind, 'price_stars', u.price_stars,
            'owner_name', coalesce(nullif(p.display_name,''),
              p.username, c.title),
            'owner_username', coalesce(p.username, c.username),
            'auction_bid_stars', a.current_bid_stars,
            'auction_min_bid_stars', a.min_bid_stars,
            'auction_ends_at', a.ends_at,
            'listing_price_stars', l.price_stars,
            'url', 'https://flash.deltadev.me/username/@'
              || u.username) as row,
          coalesce(l.price_stars, a.current_bid_stars,
            u.price_stars, 0) as price,
          u.username
        from public.premium_usernames u
        left join public.profiles p on p.id = u.owner_id
        left join public.chats c on c.id = u.owner_chat_id
        left join lateral (select * from public.username_auctions x
          where x.username = u.username
            and x.status in ('scheduled','active')
          order by x.created_at desc limit 1) a on true
        left join lateral (select * from public.marketplace_listings x
          where x.username = u.username and x.status = 'active'
            and x.sale_type = 'fixed' limit 1) l on true
        where u.kind = 'premium'
          and not (u.status = 'owned' and u.is_editable)
          and (u.status = 'available' or l.id is not null
               or a.id is not null or u.status = 'owned')
          and (v_q = '' or u.username like '%' || v_q || '%')
        order by coalesce(l.price_stars, a.current_bid_stars,
          u.price_stars, 0), u.username
        limit least(greatest(coalesce(p_limit,60),1),200)
        offset greatest(coalesce(p_offset,0),0)) s),
    '[]'::jsonb);
end $$;

create or replace function public.flash_public_gifts(
  p_query text default null, p_limit int default 60,
  p_offset int default 0)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_q text := lower(trim(coalesce(p_query,'')));
begin
  return coalesce((select jsonb_agg(row order by price, slug, serial)
    from (select jsonb_build_object(
            'id', o.id, 'slug', g.slug, 'name', g.name,
            'serial_number', o.serial_number,
            'price_stars', o.resale_stars,
            'value_stars', o.value_stars,
            'preview_url', coalesce(g.preview_url, g.media_url),
            'animation_url', g.animation_url,
            'owner_name', coalesce(nullif(p.display_name,''),
              p.username),
            'owner_username', p.username,
            'listed_at', o.listed_at,
            'url', 'https://flash.deltadev.me/gift/' || g.slug
              || '-' || o.serial_number) as row,
          o.resale_stars as price, g.slug,
          o.serial_number as serial
        from public.gift_ownership o
        join public.gifts_catalog g on g.id = o.gift_id
        left join public.profiles p on p.id = o.owner_id
        where o.status = 'owned' and o.resale_stars is not null
          and (v_q = '' or lower(g.name) like '%' || v_q || '%'
               or g.slug like '%' || v_q || '%')
        order by o.resale_stars, g.slug, o.serial_number
        limit least(greatest(coalesce(p_limit,60),1),200)
        offset greatest(coalesce(p_offset,0),0)) s),
    '[]'::jsonb);
end $$;

create or replace function public.flash_public_gift(p_slug text)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare
  v_slug text := lower(trim(coalesce(p_slug,'')));
  v_serial int;
  v_base text;
begin
  if v_slug ~ '-[0-9]+$' then
    v_serial := (regexp_match(v_slug, '-([0-9]+)$'))[1]::int;
    v_base := regexp_replace(v_slug, '-[0-9]+$', '');
  else
    v_base := v_slug;
  end if;
  return (select jsonb_build_object(
      'id', o.id, 'slug', g.slug, 'name', g.name,
      'description', g.description,
      'serial_number', o.serial_number,
      'supply_total', g.supply_total,
      'status', o.status, 'price_stars', o.resale_stars,
      'value_stars', o.value_stars,
      'preview_url', coalesce(g.preview_url, g.media_url),
      'animation_url', g.animation_url,
      'owner_name', coalesce(nullif(p.display_name,''), p.username),
      'owner_username', p.username,
      'acquired_at', o.created_at, 'listed_at', o.listed_at,
      'url', 'https://flash.deltadev.me/gift/' || g.slug
        || '-' || o.serial_number)
    from public.gift_ownership o
    join public.gifts_catalog g on g.id = o.gift_id
    left join public.profiles p on p.id = o.owner_id
    where g.slug = v_base
      and (v_serial is null or o.serial_number = v_serial)
      and (o.is_displayed or o.resale_stars is not null)
    order by o.serial_number limit 1);
end $$;

-- Starter inventory (owner can reprice/reserve/grant in Admin).
insert into public.anonymous_numbers(number, status, price_stars)
values
  ('88800000001','available',50000),
  ('88800000007','available',25000),
  ('88800000008','available',25000),
  ('88800000088','available',20000),
  ('88800000888','available',30000),
  ('88800008888','available',40000),
  ('88811111111','available',50000),
  ('88822222222','available',30000),
  ('88833333333','available',30000),
  ('88844444444','available',20000),
  ('88855555555','available',30000),
  ('88866666666','available',30000),
  ('88877777777','available',50000),
  ('88888888888','available',100000),
  ('88899999999','available',40000),
  ('88812345678','available',25000),
  ('88887654321','available',15000),
  ('88820262026','available',5000),
  ('88820272027','available',5000),
  ('88810001000','available',8000),
  ('88820002000','available',8000),
  ('88830003000','available',8000),
  ('88840004000','available',8000),
  ('88850005000','available',8000),
  ('88860006000','available',8000),
  ('88870007000','available',8000),
  ('88880008000','available',10000),
  ('88890009000','available',8000),
  ('88813571357','available',6000),
  ('88824682468','available',6000)
on conflict (number) do nothing;

revoke all on function public.flash_number_json(
  public.anonymous_numbers) from public, anon, authenticated;
revoke all on function public.guard_anonymous_number()
  from public, anon, authenticated;
grant execute on function public.flash_number_info(text)
  to anon, authenticated;
grant execute on function public.flash_numbers_browse(text,int,int)
  to anon, authenticated;
grant execute on function public.flash_public_usernames(text,int,int)
  to anon, authenticated;
grant execute on function public.flash_public_gifts(text,int,int)
  to anon, authenticated;
grant execute on function public.flash_public_gift(text)
  to anon, authenticated;
grant execute on function public.buy_anonymous_number(text,text)
  to authenticated;
grant execute on function public.list_anonymous_number(text,bigint)
  to authenticated;
grant execute on function public.unlist_anonymous_number(text)
  to authenticated;
grant execute on function public.assign_anonymous_number(text)
  to authenticated;
grant execute on function public.admin_upsert_anonymous_number(
  text,bigint,text) to authenticated;
grant execute on function public.admin_grant_anonymous_number(
  text,text) to authenticated;
grant execute on function public.admin_revoke_anonymous_number(text)
  to authenticated;
grant execute on function public.admin_anonymous_numbers_stats()
  to authenticated;
