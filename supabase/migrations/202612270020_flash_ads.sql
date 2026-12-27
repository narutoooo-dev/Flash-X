-- Flash Ads (2026-12-27): Naruto's own sponsored messages.
-- NOT ads.telegram.org, no external site. Targeting is public
-- channels only (never private chats/contacts/groups). Paid in
-- internal GRAM (wallet_accounts/wallet_ledger, nano units,
-- 1 GRAM = 1_000_000_000 nano). Channel owners earn the Admin-set
-- revenue share (default 50%) per billable unique impression.
--
-- Money model (atomic, no fake counts):
--  * create  -> status 'pending', no debit, balance must cover budget.
--  * approve -> budget debited from advertiser wallet into the
--    campaign hold (held_nano) in the same transaction.
--  * view    -> only a server-issued serve token can bill, once:
--    cost = cpm_nano/1000 moves hold -> channel owner share +
--    platform remainder, wallet_ledger rows for every credit.
--  * reject/stop/complete/expire -> unspent hold refunded.
-- Impressions/clicks are server-counted from token rows only;
-- dedup = one billable view per (campaign, channel, viewer, day).

-- Wallet ledger kinds for ads (hold / refund / owner + platform share).
alter table public.wallet_ledger drop constraint if exists wallet_ledger_kind_check;
alter table public.wallet_ledger add constraint wallet_ledger_kind_check
  check (kind = any (array['transfer_out','transfer_in','fee','admin_grant',
    'admin_deduct','earnings_withdraw','ads_budget_hold','ads_budget_refund',
    'ads_revenue','ads_platform_revenue']));

insert into public.app_config(key, value) values ('flash_ads', jsonb_build_object(
  'enabled', true,
  'cpm_nano', 1000000000,          -- 1 GRAM per 1000 views
  'revenue_share_percent', 50,
  'min_subscribers', 100,
  'frequency_cap_per_user_day', 3,
  'posts_between', 10,
  'min_budget_nano', 1000000000,   -- 1 GRAM
  'max_text_chars', 160,
  'max_targets', 50,
  'max_days', 90
)) on conflict (key) do nothing;

create table if not exists public.flash_ads_campaigns (
  id uuid primary key default gen_random_uuid(),
  advertiser_id uuid not null references public.profiles(id),
  ad_text text not null check (char_length(ad_text) between 1 and 160),
  promote_username text not null,
  promote_kind text not null check (promote_kind in ('user','channel','bot')),
  promote_user_id uuid references public.profiles(id),
  promote_chat_id uuid references public.chats(id),
  budget_nano bigint not null check (budget_nano > 0),
  held_nano bigint not null default 0 check (held_nano >= 0),
  spent_nano bigint not null default 0 check (spent_nano >= 0),
  refunded_nano bigint not null default 0 check (refunded_nano >= 0),
  cpm_nano bigint not null check (cpm_nano > 0),
  revenue_share_percent int not null default 50
    check (revenue_share_percent between 0 and 100),
  views_cap bigint not null check (views_cap > 0),
  impressions_count bigint not null default 0,
  clicks_count bigint not null default 0,
  status text not null default 'pending'
    check (status in ('pending','approved','paused','rejected','completed','stopped')),
  starts_at timestamptz not null default now(),
  ends_at timestamptz not null,
  review_reason text,
  reviewed_by uuid references public.profiles(id),
  reviewed_at timestamptz,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists flash_ads_campaigns_status_idx
  on public.flash_ads_campaigns(status, ends_at);
create index if not exists flash_ads_campaigns_advertiser_idx
  on public.flash_ads_campaigns(advertiser_id, created_at desc);

create table if not exists public.flash_ads_targets (
  campaign_id uuid not null references public.flash_ads_campaigns(id) on delete cascade,
  chat_id uuid not null references public.chats(id) on delete cascade,
  primary key (campaign_id, chat_id)
);
create index if not exists flash_ads_targets_chat_idx
  on public.flash_ads_targets(chat_id);

-- Owner opt-in/out (ads_enabled, mirrors original
-- restricted_sponsored switch) + Admin per-channel kill switch.
create table if not exists public.flash_ads_channel_settings (
  chat_id uuid primary key references public.chats(id) on delete cascade,
  ads_enabled boolean not null default true,
  admin_disabled boolean not null default false,
  updated_by uuid references public.profiles(id),
  updated_at timestamptz not null default now()
);

create table if not exists public.flash_ads_impressions (
  id uuid primary key default gen_random_uuid(),  -- serve token
  campaign_id uuid not null references public.flash_ads_campaigns(id) on delete cascade,
  chat_id uuid not null references public.chats(id) on delete cascade,
  viewer_id uuid not null references public.profiles(id),
  served_at timestamptz not null default now(),
  viewed_at timestamptz,
  clicked_at timestamptz,
  cost_nano bigint not null default 0,
  owner_share_nano bigint not null default 0,
  view_day date
);
create unique index if not exists flash_ads_impressions_dedup_idx
  on public.flash_ads_impressions(campaign_id, chat_id, viewer_id, view_day)
  where viewed_at is not null;
create index if not exists flash_ads_impressions_viewer_day_idx
  on public.flash_ads_impressions(viewer_id, view_day) where viewed_at is not null;
create index if not exists flash_ads_impressions_campaign_idx
  on public.flash_ads_impressions(campaign_id, viewed_at);

create table if not exists public.flash_ads_reports (
  id uuid primary key default gen_random_uuid(),
  campaign_id uuid not null references public.flash_ads_campaigns(id) on delete cascade,
  chat_id uuid references public.chats(id) on delete set null,
  reporter_id uuid not null references public.profiles(id),
  reason text,
  status text not null default 'open' check (status in ('open','resolved','dismissed')),
  created_at timestamptz not null default now(),
  unique (campaign_id, reporter_id)
);

alter table public.flash_ads_campaigns enable row level security;
alter table public.flash_ads_targets enable row level security;
alter table public.flash_ads_channel_settings enable row level security;
alter table public.flash_ads_impressions enable row level security;
alter table public.flash_ads_reports enable row level security;

drop policy if exists flash_ads_campaigns_read on public.flash_ads_campaigns;
create policy flash_ads_campaigns_read on public.flash_ads_campaigns
  for select using (advertiser_id = auth.uid() or public.is_owner_or_admin());
drop policy if exists flash_ads_targets_read on public.flash_ads_targets;
create policy flash_ads_targets_read on public.flash_ads_targets
  for select using (exists (select 1 from public.flash_ads_campaigns c
    where c.id = campaign_id
      and (c.advertiser_id = auth.uid() or public.is_owner_or_admin())));
drop policy if exists flash_ads_channel_settings_read
  on public.flash_ads_channel_settings;
create policy flash_ads_channel_settings_read
  on public.flash_ads_channel_settings for select using (true);
drop policy if exists flash_ads_impressions_read on public.flash_ads_impressions;
create policy flash_ads_impressions_read on public.flash_ads_impressions
  for select using (viewer_id = auth.uid() or public.is_owner_or_admin());
drop policy if exists flash_ads_reports_read on public.flash_ads_reports;
create policy flash_ads_reports_read on public.flash_ads_reports
  for select using (reporter_id = auth.uid() or public.is_owner_or_admin());
-- All writes go through the SECURITY DEFINER RPCs below.

create or replace function public.flash_ads_cfg()
returns jsonb language sql stable security definer set search_path to 'public'
as $$ select coalesce((select value from public.app_config where key='flash_ads'),
  '{"enabled":true,"cpm_nano":1000000000,"revenue_share_percent":50,
    "min_subscribers":100,"frequency_cap_per_user_day":3,"posts_between":10,
    "min_budget_nano":1000000000,"max_text_chars":160,"max_targets":50,
    "max_days":90}'::jsonb) $$;

create or replace function public.flash_ads_platform_owner()
returns uuid language sql stable security definer set search_path to 'public'
as $$ select id from public.profiles where role='owner'
      order by created_at limit 1 $$;

-- Credit/debit one wallet + ledger row. Caller holds row locks
-- via this function's update; returns balance_after.
create or replace function public.flash_ads_wallet_move(
  p_user uuid, p_delta bigint, p_kind text, p_counterparty uuid,
  p_idempotency text, p_comment text, p_chat uuid)
returns bigint language plpgsql security definer set search_path to 'public'
as $$
declare v_bal bigint; v_existing public.wallet_ledger;
begin
  if p_idempotency is not null then
    select * into v_existing from public.wallet_ledger
      where user_id = p_user and idempotency_key = p_idempotency;
    if found then return v_existing.balance_after; end if;
  end if;
  perform public.wallet_ensure(p_user);
  update public.wallet_accounts
     set balance = balance + p_delta, updated_at = now()
   where user_id = p_user
     and (p_delta >= 0 or balance + p_delta >= 0)
  returning balance into v_bal;
  if v_bal is null then raise exception 'insufficient_gram_balance'; end if;
  insert into public.wallet_ledger(user_id, delta, balance_after, kind,
      counterparty_id, fee, idempotency_key, comment, chat_id)
    values (p_user, p_delta, v_bal, p_kind, p_counterparty, 0,
      p_idempotency, p_comment, p_chat);
  return v_bal;
end $$;

-- Refund unspent hold to the advertiser (idempotent per campaign
-- state transition; caller locks the campaign row first).
create or replace function public.flash_ads_refund_hold(p_campaign uuid)
returns bigint language plpgsql security definer set search_path to 'public'
as $$
declare c public.flash_ads_campaigns; v_amount bigint;
begin
  select * into c from public.flash_ads_campaigns where id = p_campaign;
  v_amount := coalesce(c.held_nano, 0);
  if v_amount <= 0 then return 0; end if;
  update public.flash_ads_campaigns
     set held_nano = 0, refunded_nano = refunded_nano + v_amount,
         updated_at = now()
   where id = p_campaign;
  perform public.flash_ads_wallet_move(c.advertiser_id, v_amount,
    'ads_budget_refund', public.flash_ads_platform_owner(),
    'ads-refund-' || p_campaign::text || '-' ||
      extract(epoch from now())::bigint::text,
    'Flash Ads: refund of unspent budget', null);
  return v_amount;
end $$;

create or replace function public.flash_ads_config()
returns jsonb language plpgsql stable security definer set search_path to 'public'
as $$
declare v_me uuid := auth.uid(); v_bal bigint := 0;
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  select coalesce(balance,0) into v_bal from public.wallet_accounts
    where user_id = v_me;
  return public.flash_ads_cfg() || jsonb_build_object(
    'wallet_balance_nano', coalesce(v_bal,0));
end $$;

-- Public channels only, with real subscriber counts. Targeting by
-- channel only: private chats, groups and contacts never appear.
create or replace function public.flash_ads_search_channels(
  p_query text default '', p_limit int default 30)
returns jsonb language plpgsql stable security definer set search_path to 'public'
as $$
declare v_cfg jsonb := public.flash_ads_cfg();
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  return coalesce((select jsonb_agg(row_to_json(t)) from (
    select ch.id as chat_id, ch.title, ch.username, ch.avatar_url,
      (select count(*) from public.chat_members m where m.chat_id = ch.id)
        as subscribers,
      coalesce(s.ads_enabled, true) as ads_enabled,
      coalesce(s.admin_disabled, false) as admin_disabled,
      ((select count(*) from public.chat_members m where m.chat_id = ch.id)
        >= coalesce((v_cfg->>'min_subscribers')::bigint, 100)
        and coalesce(s.ads_enabled, true)
        and not coalesce(s.admin_disabled, false)) as eligible
    from public.chats ch
    left join public.flash_ads_channel_settings s on s.chat_id = ch.id
    where ch.type = 'channel' and ch.is_public
      and not coalesce(ch.is_closed,false)
      and not coalesce(ch.is_scam,false) and not coalesce(ch.is_fake,false)
      and (coalesce(p_query,'') = ''
        or ch.title ilike '%' || p_query || '%'
        or ch.username ilike '%' || replace(p_query,'@','') || '%')
    order by subscribers desc
    limit least(greatest(coalesce(p_limit,30),1),100)
  ) t), '[]'::jsonb);
end $$;

create or replace function public.flash_ads_create(
  p_text text, p_promote_username text, p_target_chat_ids uuid[],
  p_budget_nano bigint, p_views_cap bigint, p_days int)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid(); v_cfg jsonb := public.flash_ads_cfg();
  v_username text := lower(regexp_replace(coalesce(p_promote_username,''),
    '^.*flash\.deltadev\.me/|^@', ''));
  v_kind text; v_user uuid; v_chat uuid; v_bal bigint; v_id uuid;
  v_targets uuid[]; v_bad int;
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  if coalesce((v_cfg->>'enabled')::boolean, true) = false then
    raise exception 'ads_disabled'; end if;
  if exists (select 1 from public.profiles where id = v_me
      and (is_banned or is_frozen or deleted_at is not null)) then
    raise exception 'account_restricted'; end if;
  if char_length(trim(coalesce(p_text,''))) < 1
     or char_length(p_text) > coalesce((v_cfg->>'max_text_chars')::int,160) then
    raise exception 'ad_text_invalid'; end if;
  if p_text ~* '(https?://|www\.|t\.me/|telegram\.org)' then
    raise exception 'ad_text_link_not_allowed'; end if;
  -- Promote link must resolve to a real Flash X username:
  -- user, bot (profile) or public channel. Nothing external.
  select id into v_user from public.profiles
    where lower(username) = v_username and deleted_at is null limit 1;
  if v_user is not null then
    v_kind := case when exists (select 1 from public.chats
        where bot_id = v_user) then 'bot' else 'user' end;
  else
    select id into v_chat from public.chats
      where lower(username) = v_username and type = 'channel'
        and is_public and not coalesce(is_closed,false) limit 1;
    if v_chat is not null then v_kind := 'channel'; end if;
  end if;
  if v_kind is null then raise exception 'promote_username_not_found'; end if;
  select array_agg(distinct x) into v_targets from unnest(p_target_chat_ids) x;
  if v_targets is null or array_length(v_targets,1) < 1
     or array_length(v_targets,1)
        > coalesce((v_cfg->>'max_targets')::int,50) then
    raise exception 'ad_targets_invalid'; end if;
  select count(*) into v_bad from unnest(v_targets) t(chat_id)
    where not exists (
      select 1 from public.chats ch
      left join public.flash_ads_channel_settings s on s.chat_id = ch.id
      where ch.id = t.chat_id and ch.type = 'channel' and ch.is_public
        and not coalesce(ch.is_closed,false)
        and not coalesce(ch.is_scam,false) and not coalesce(ch.is_fake,false)
        and coalesce(s.ads_enabled,true)
        and not coalesce(s.admin_disabled,false)
        and (select count(*) from public.chat_members m
             where m.chat_id = ch.id)
            >= coalesce((v_cfg->>'min_subscribers')::bigint,100));
  if v_bad > 0 then raise exception 'ad_target_channel_ineligible'; end if;
  if p_budget_nano < coalesce((v_cfg->>'min_budget_nano')::bigint,1000000000) then
    raise exception 'ad_budget_too_small'; end if;
  if coalesce(p_views_cap,0) < 1 then raise exception 'ad_views_cap_invalid'; end if;
  if coalesce(p_days,0) < 1
     or p_days > coalesce((v_cfg->>'max_days')::int,90) then
    raise exception 'ad_duration_invalid'; end if;
  perform public.wallet_ensure(v_me);
  select balance into v_bal from public.wallet_accounts where user_id = v_me;
  if coalesce(v_bal,0) < p_budget_nano then
    raise exception 'insufficient_gram_balance'; end if;
  insert into public.flash_ads_campaigns(advertiser_id, ad_text,
      promote_username, promote_kind, promote_user_id, promote_chat_id,
      budget_nano, cpm_nano, revenue_share_percent, views_cap, ends_at)
    values (v_me, trim(p_text), v_username, v_kind, v_user, v_chat,
      p_budget_nano,
      coalesce((v_cfg->>'cpm_nano')::bigint,1000000000),
      coalesce((v_cfg->>'revenue_share_percent')::int,50),
      p_views_cap, now() + make_interval(days => p_days))
    returning id into v_id;
  insert into public.flash_ads_targets(campaign_id, chat_id)
    select v_id, x from unnest(v_targets) x;
  return jsonb_build_object('ok', true, 'campaign_id', v_id,
    'status', 'pending');
end $$;

create or replace function public.flash_ads_my()
returns jsonb language plpgsql stable security definer set search_path to 'public'
as $$
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  return coalesce((select jsonb_agg(row_to_json(t) order by t.created_at desc)
    from (
      select c.id, c.ad_text, c.promote_username, c.promote_kind,
        c.budget_nano, c.held_nano, c.spent_nano, c.refunded_nano,
        c.cpm_nano, c.revenue_share_percent, c.views_cap,
        c.impressions_count, c.clicks_count, c.status, c.review_reason,
        c.starts_at, c.ends_at, c.created_at,
        (select coalesce(jsonb_agg(jsonb_build_object(
            'chat_id', ch.id, 'title', ch.title,
            'username', ch.username)), '[]'::jsonb)
         from public.flash_ads_targets tg
         join public.chats ch on ch.id = tg.chat_id
         where tg.campaign_id = c.id) as targets
      from public.flash_ads_campaigns c
      where c.advertiser_id = auth.uid()
      order by c.created_at desc limit 100
    ) t), '[]'::jsonb);
end $$;

create or replace function public.flash_ads_pause(p_campaign uuid, p_pause boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare c public.flash_ads_campaigns;
begin
  select * into c from public.flash_ads_campaigns
    where id = p_campaign for update;
  if not found or c.advertiser_id <> auth.uid() then
    raise exception 'campaign_not_found'; end if;
  if p_pause and c.status = 'approved' then
    update public.flash_ads_campaigns set status='paused', updated_at=now()
      where id = p_campaign;
  elsif not p_pause and c.status = 'paused' and c.ends_at > now() then
    update public.flash_ads_campaigns set status='approved', updated_at=now()
      where id = p_campaign;
  else raise exception 'campaign_state_invalid'; end if;
  return jsonb_build_object('ok', true);
end $$;

-- Serving: original sponsored message at the bottom of a public
-- channel. Premium (incl. owner) never sees ads. One token per
-- serve; the view RPC is the only billing path.
create or replace function public.flash_ads_serve(p_chat uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid(); v_cfg jsonb := public.flash_ads_cfg();
  c public.flash_ads_campaigns; v_token uuid; v_title text;
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  if coalesce((v_cfg->>'enabled')::boolean, true) = false then
    return jsonb_build_object('ad', null); end if;
  if public.flash_is_premium(v_me) then
    return jsonb_build_object('ad', null); end if;
  if not exists (
    select 1 from public.chats ch
    left join public.flash_ads_channel_settings s on s.chat_id = ch.id
    where ch.id = p_chat and ch.type = 'channel' and ch.is_public
      and not coalesce(ch.is_closed,false)
      and not coalesce(ch.is_scam,false) and not coalesce(ch.is_fake,false)
      and coalesce(s.ads_enabled,true)
      and not coalesce(s.admin_disabled,false)
      and (select count(*) from public.chat_members m where m.chat_id = ch.id)
          >= coalesce((v_cfg->>'min_subscribers')::bigint,100)) then
    return jsonb_build_object('ad', null); end if;
  if (select count(*) from public.flash_ads_impressions
      where viewer_id = v_me and viewed_at is not null
        and view_day = current_date)
     >= coalesce((v_cfg->>'frequency_cap_per_user_day')::int,3) then
    return jsonb_build_object('ad', null); end if;
  select cp.* into c
  from public.flash_ads_campaigns cp
  join public.flash_ads_targets tg
    on tg.campaign_id = cp.id and tg.chat_id = p_chat
  where cp.status = 'approved' and cp.starts_at <= now()
    and cp.ends_at > now() and cp.advertiser_id <> v_me
    and cp.impressions_count < cp.views_cap
    and cp.held_nano >= greatest(1, cp.cpm_nano / 1000)
    and not exists (select 1 from public.flash_ads_impressions i
      where i.campaign_id = cp.id and i.chat_id = p_chat
        and i.viewer_id = v_me and i.viewed_at is not null
        and i.view_day = current_date)
    and not exists (select 1 from public.flash_ads_reports r
      where r.campaign_id = cp.id and r.reporter_id = v_me)
  order by random() limit 1;
  if not found then return jsonb_build_object('ad', null); end if;
  -- Reuse an unviewed token from today instead of minting spam.
  select id into v_token from public.flash_ads_impressions
    where campaign_id = c.id and chat_id = p_chat and viewer_id = v_me
      and viewed_at is null and served_at::date = current_date
    order by served_at desc limit 1;
  if v_token is null then
    insert into public.flash_ads_impressions(campaign_id, chat_id, viewer_id)
      values (c.id, p_chat, v_me) returning id into v_token;
  end if;
  select coalesce(
    (select display_name from public.profiles where id = c.promote_user_id),
    (select title from public.chats where id = c.promote_chat_id),
    '@' || c.promote_username) into v_title;
  return jsonb_build_object(
    'posts_between', coalesce((v_cfg->>'posts_between')::int,10),
    'ad', jsonb_build_object(
      'token', v_token, 'text', c.ad_text, 'title', v_title,
      'username', c.promote_username,
      'url', 'https://flash.deltadev.me/' || c.promote_username,
      'can_report', true));
end $$;

-- Billable unique impression: token + dedup + frequency cap +
-- hold -> owner share / platform remainder, all one transaction.
create or replace function public.flash_ads_view(p_token uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid(); v_cfg jsonb := public.flash_ads_cfg();
  i public.flash_ads_impressions; c public.flash_ads_campaigns;
  v_cost bigint; v_share bigint; v_owner uuid; v_platform uuid;
begin
  select * into i from public.flash_ads_impressions
    where id = p_token for update;
  if not found or i.viewer_id <> v_me then
    raise exception 'ad_token_invalid'; end if;
  if i.viewed_at is not null then
    return jsonb_build_object('ok', true, 'replayed', true); end if;
  if public.flash_is_premium(v_me) then
    return jsonb_build_object('ok', true, 'premium_no_ads', true); end if;
  select * into c from public.flash_ads_campaigns
    where id = i.campaign_id for update;
  if c.status <> 'approved' or c.ends_at <= now()
     or c.impressions_count >= c.views_cap then
    return jsonb_build_object('ok', true, 'not_billable', true); end if;
  if exists (select 1 from public.flash_ads_impressions x
      where x.campaign_id = c.id and x.chat_id = i.chat_id
        and x.viewer_id = v_me and x.viewed_at is not null
        and x.view_day = current_date and x.id <> i.id) then
    return jsonb_build_object('ok', true, 'duplicate', true); end if;
  if (select count(*) from public.flash_ads_impressions
      where viewer_id = v_me and viewed_at is not null
        and view_day = current_date)
     >= coalesce((v_cfg->>'frequency_cap_per_user_day')::int,3) then
    return jsonb_build_object('ok', true, 'frequency_capped', true); end if;
  v_cost := greatest(1, c.cpm_nano / 1000);
  if c.held_nano < v_cost then
    update public.flash_ads_campaigns set status='completed',
      updated_at=now() where id = c.id;
    perform public.flash_ads_refund_hold(c.id);
    return jsonb_build_object('ok', true, 'budget_exhausted', true);
  end if;
  v_share := (v_cost * c.revenue_share_percent) / 100;
  select owner_id into v_owner from public.chats where id = i.chat_id;
  v_platform := public.flash_ads_platform_owner();
  update public.flash_ads_impressions
     set viewed_at = now(), view_day = current_date,
         cost_nano = v_cost, owner_share_nano = v_share
   where id = i.id;
  update public.flash_ads_campaigns
     set held_nano = held_nano - v_cost,
         spent_nano = spent_nano + v_cost,
         impressions_count = impressions_count + 1,
         status = case when impressions_count + 1 >= views_cap
                        or held_nano - v_cost < v_cost
                       then 'completed' else status end,
         updated_at = now()
   where id = c.id;
  if v_owner is not null and v_share > 0 then
    perform public.flash_ads_wallet_move(v_owner, v_share,
      'ads_revenue', c.advertiser_id, 'ads-view-' || i.id::text,
      'Flash Ads: channel revenue share', i.chat_id);
  end if;
  if v_platform is not null and v_cost - v_share > 0 then
    perform public.flash_ads_wallet_move(v_platform, v_cost - v_share,
      'ads_platform_revenue', c.advertiser_id,
      'ads-view-platform-' || i.id::text,
      'Flash Ads: platform share', i.chat_id);
  end if;
  if (select status from public.flash_ads_campaigns where id = c.id)
       = 'completed' then
    perform public.flash_ads_refund_hold(c.id);
  end if;
  return jsonb_build_object('ok', true, 'billed', true,
    'cost_nano', v_cost, 'owner_share_nano', v_share);
end $$;

create or replace function public.flash_ads_click(p_token uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare i public.flash_ads_impressions;
begin
  select * into i from public.flash_ads_impressions
    where id = p_token for update;
  if not found or i.viewer_id <> auth.uid() then
    raise exception 'ad_token_invalid'; end if;
  if i.clicked_at is not null then
    return jsonb_build_object('ok', true, 'replayed', true); end if;
  update public.flash_ads_impressions set clicked_at = now() where id = i.id;
  update public.flash_ads_campaigns
     set clicks_count = clicks_count + 1, updated_at = now()
   where id = i.campaign_id;
  return jsonb_build_object('ok', true);
end $$;

create or replace function public.flash_ads_report(
  p_token uuid, p_reason text default null)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare i public.flash_ads_impressions;
begin
  select * into i from public.flash_ads_impressions where id = p_token;
  if not found or i.viewer_id <> auth.uid() then
    raise exception 'ad_token_invalid'; end if;
  insert into public.flash_ads_reports(campaign_id, chat_id, reporter_id, reason)
    values (i.campaign_id, i.chat_id, auth.uid(), left(p_reason, 500))
    on conflict (campaign_id, reporter_id) do nothing;
  return jsonb_build_object('ok', true);
end $$;

-- Channel owner: opt-in/out + earnings (original Monetization tab
-- data: impressions, revenue, wallet). Owner or chat admin.
create or replace function public.flash_ads_channel_stats(p_chat uuid)
returns jsonb language plpgsql stable security definer set search_path to 'public'
as $$
declare v_me uuid := auth.uid();
begin
  if not (public.is_owner_or_admin()
      or exists (select 1 from public.chats
                 where id = p_chat and owner_id = v_me)
      or public.is_chat_admin(p_chat)) then
    raise exception 'channel_admin_only'; end if;
  return jsonb_build_object(
    'chat_id', p_chat,
    'ads_enabled', coalesce((select ads_enabled
      from public.flash_ads_channel_settings where chat_id = p_chat), true),
    'admin_disabled', coalesce((select admin_disabled
      from public.flash_ads_channel_settings where chat_id = p_chat), false),
    'subscribers', (select count(*) from public.chat_members
      where chat_id = p_chat),
    'impressions', (select count(*) from public.flash_ads_impressions
      where chat_id = p_chat and viewed_at is not null),
    'clicks', (select count(*) from public.flash_ads_impressions
      where chat_id = p_chat and clicked_at is not null),
    'earned_nano', (select coalesce(sum(owner_share_nano),0)
      from public.flash_ads_impressions
      where chat_id = p_chat and viewed_at is not null),
    'config', public.flash_ads_cfg());
end $$;

create or replace function public.flash_ads_channel_set_enabled(
  p_chat uuid, p_enabled boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
begin
  if not (exists (select 1 from public.chats
                  where id = p_chat and owner_id = auth.uid())
          or public.is_chat_admin(p_chat)) then
    raise exception 'channel_admin_only'; end if;
  insert into public.flash_ads_channel_settings(chat_id, ads_enabled, updated_by)
    values (p_chat, p_enabled, auth.uid())
    on conflict (chat_id) do update
      set ads_enabled = excluded.ads_enabled,
          updated_by = excluded.updated_by, updated_at = now();
  return jsonb_build_object('ok', true, 'ads_enabled', p_enabled);
end $$;

-- ---------- Admin (separate Admin app, admin_assert + audit) ----------
create or replace function public.admin_flash_ads_overview()
returns jsonb language plpgsql stable security definer set search_path to 'public'
as $$
begin
  perform public.admin_assert();
  return jsonb_build_object(
    'config', public.flash_ads_cfg(),
    'campaigns_total', (select count(*) from public.flash_ads_campaigns),
    'pending', (select count(*) from public.flash_ads_campaigns
                where status='pending'),
    'approved', (select count(*) from public.flash_ads_campaigns
                 where status='approved'),
    'impressions', (select count(*) from public.flash_ads_impressions
                    where viewed_at is not null),
    'clicks', (select count(*) from public.flash_ads_impressions
               where clicked_at is not null),
    'spent_nano', (select coalesce(sum(spent_nano),0)
                   from public.flash_ads_campaigns),
    'owner_paid_nano', (select coalesce(sum(owner_share_nano),0)
                        from public.flash_ads_impressions
                        where viewed_at is not null),
    'open_reports', (select count(*) from public.flash_ads_reports
                     where status='open'),
    'campaigns', coalesce((select jsonb_agg(row_to_json(t)
        order by t.created_at desc) from (
      select c.id, c.ad_text, c.promote_username, c.promote_kind,
        c.budget_nano, c.held_nano, c.spent_nano, c.cpm_nano,
        c.revenue_share_percent, c.views_cap, c.impressions_count,
        c.clicks_count, c.status, c.review_reason, c.ends_at,
        c.created_at,
        (select username from public.profiles
         where id = c.advertiser_id) as advertiser_username,
        (select coalesce(jsonb_agg(ch.title), '[]'::jsonb)
         from public.flash_ads_targets tg
         join public.chats ch on ch.id = tg.chat_id
         where tg.campaign_id = c.id) as target_titles
      from public.flash_ads_campaigns c
      order by c.created_at desc limit 100) t), '[]'::jsonb),
    'reports', coalesce((select jsonb_agg(row_to_json(r)
        order by r.created_at desc) from (
      select rp.id, rp.campaign_id, rp.reason, rp.status, rp.created_at,
        (select username from public.profiles
         where id = rp.reporter_id) as reporter_username,
        (select ad_text from public.flash_ads_campaigns
         where id = rp.campaign_id) as ad_text
      from public.flash_ads_reports rp
      order by rp.created_at desc limit 50) r), '[]'::jsonb),
    'channels', coalesce((select jsonb_agg(row_to_json(ch2)
        order by ch2.subscribers desc) from (
      select ch.id as chat_id, ch.title, ch.username,
        (select count(*) from public.chat_members m
         where m.chat_id = ch.id) as subscribers,
        coalesce(s.ads_enabled,true) as ads_enabled,
        coalesce(s.admin_disabled,false) as admin_disabled,
        (select count(*) from public.flash_ads_impressions i
         where i.chat_id = ch.id and i.viewed_at is not null)
          as impressions,
        (select coalesce(sum(i.owner_share_nano),0)
         from public.flash_ads_impressions i
         where i.chat_id = ch.id and i.viewed_at is not null)
          as earned_nano
      from public.chats ch
      left join public.flash_ads_channel_settings s on s.chat_id = ch.id
      where ch.type='channel' and ch.is_public
      order by subscribers desc limit 100) ch2), '[]'::jsonb));
end $$;

create or replace function public.admin_flash_ads_review(
  p_campaign uuid, p_approve boolean, p_reason text default null)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare c public.flash_ads_campaigns; v_bal bigint;
begin
  perform public.admin_assert();
  select * into c from public.flash_ads_campaigns
    where id = p_campaign for update;
  if not found then raise exception 'campaign_not_found'; end if;
  if p_approve then
    if c.status <> 'pending' then raise exception 'campaign_state_invalid'; end if;
    if c.ends_at <= now() then raise exception 'campaign_expired'; end if;
    perform public.wallet_ensure(c.advertiser_id);
    select balance into v_bal from public.wallet_accounts
      where user_id = c.advertiser_id for update;
    if coalesce(v_bal,0) < c.budget_nano then
      raise exception 'insufficient_gram_balance'; end if;
    if exists (select 1 from public.wallet_accounts
        where user_id = c.advertiser_id and frozen) then
      raise exception 'wallet_frozen'; end if;
    perform public.flash_ads_wallet_move(c.advertiser_id, -c.budget_nano,
      'ads_budget_hold', public.flash_ads_platform_owner(),
      'ads-hold-' || c.id::text, 'Flash Ads: campaign budget hold', null);
    update public.flash_ads_campaigns
       set status='approved', held_nano = budget_nano,
           review_reason = p_reason, reviewed_by = auth.uid(),
           reviewed_at = now(), starts_at = now(), updated_at = now()
     where id = c.id;
  else
    if c.status = 'pending' then
      update public.flash_ads_campaigns
         set status='rejected', review_reason = p_reason,
             reviewed_by = auth.uid(), reviewed_at = now(),
             updated_at = now()
       where id = c.id;
    elsif c.status in ('approved','paused') then
      update public.flash_ads_campaigns
         set status='stopped', review_reason = p_reason,
             reviewed_by = auth.uid(), reviewed_at = now(),
             updated_at = now()
       where id = c.id;
      perform public.flash_ads_refund_hold(c.id);
    else raise exception 'campaign_state_invalid'; end if;
  end if;
  perform public.admin_audit(
    case when p_approve then 'flash_ads_approve' else 'flash_ads_reject' end,
    'flash_ads_campaign', p_campaign::text,
    jsonb_build_object('reason', p_reason, 'budget_nano', c.budget_nano));
  return jsonb_build_object('ok', true);
end $$;

create or replace function public.admin_flash_ads_config(
  p_enabled boolean, p_cpm_nano bigint, p_revenue_share_percent int,
  p_min_subscribers bigint, p_frequency_cap int, p_posts_between int,
  p_min_budget_nano bigint)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare v_cfg jsonb := public.flash_ads_cfg();
begin
  perform public.admin_assert();
  if p_cpm_nano < 1000 or p_cpm_nano % 1000 <> 0 then
    raise exception 'cpm_invalid'; end if;
  if p_revenue_share_percent not between 0 and 100 then
    raise exception 'revenue_share_invalid'; end if;
  v_cfg := v_cfg || jsonb_build_object(
    'enabled', p_enabled, 'cpm_nano', p_cpm_nano,
    'revenue_share_percent', p_revenue_share_percent,
    'min_subscribers', greatest(0, p_min_subscribers),
    'frequency_cap_per_user_day', greatest(0, p_frequency_cap),
    'posts_between', greatest(0, p_posts_between),
    'min_budget_nano', greatest(1, p_min_budget_nano));
  insert into public.app_config(key, value) values ('flash_ads', v_cfg)
    on conflict (key) do update set value = excluded.value,
      updated_at = now();
  perform public.admin_audit('flash_ads_config', 'app_config', 'flash_ads',
    v_cfg);
  return v_cfg;
end $$;

create or replace function public.admin_flash_ads_channel(
  p_chat uuid, p_admin_disabled boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
begin
  perform public.admin_assert();
  insert into public.flash_ads_channel_settings(
      chat_id, admin_disabled, updated_by)
    values (p_chat, p_admin_disabled, auth.uid())
    on conflict (chat_id) do update
      set admin_disabled = excluded.admin_disabled,
          updated_by = excluded.updated_by, updated_at = now();
  perform public.admin_audit('flash_ads_channel', 'chat', p_chat::text,
    jsonb_build_object('admin_disabled', p_admin_disabled));
  return jsonb_build_object('ok', true);
end $$;

create or replace function public.admin_flash_ads_report_action(
  p_report uuid, p_status text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
begin
  perform public.admin_assert();
  if p_status not in ('resolved','dismissed','open') then
    raise exception 'report_status_invalid'; end if;
  update public.flash_ads_reports set status = p_status where id = p_report;
  perform public.admin_audit('flash_ads_report', 'flash_ads_report',
    p_report::text, jsonb_build_object('status', p_status));
  return jsonb_build_object('ok', true);
end $$;

revoke all on function public.flash_ads_wallet_move(uuid,bigint,text,uuid,text,text,uuid) from public, anon, authenticated;
revoke all on function public.flash_ads_refund_hold(uuid) from public, anon, authenticated;
revoke all on function public.flash_ads_platform_owner() from public, anon, authenticated;
grant execute on function public.flash_ads_config() to authenticated;
grant execute on function public.flash_ads_search_channels(text,int) to authenticated;
grant execute on function public.flash_ads_create(text,text,uuid[],bigint,bigint,int) to authenticated;
grant execute on function public.flash_ads_my() to authenticated;
grant execute on function public.flash_ads_pause(uuid,boolean) to authenticated;
grant execute on function public.flash_ads_serve(uuid) to authenticated;
grant execute on function public.flash_ads_view(uuid) to authenticated;
grant execute on function public.flash_ads_click(uuid) to authenticated;
grant execute on function public.flash_ads_report(uuid,text) to authenticated;
grant execute on function public.flash_ads_channel_stats(uuid) to authenticated;
grant execute on function public.flash_ads_channel_set_enabled(uuid,boolean) to authenticated;
grant execute on function public.admin_flash_ads_overview() to authenticated;
grant execute on function public.admin_flash_ads_review(uuid,boolean,text) to authenticated;
grant execute on function public.admin_flash_ads_config(boolean,bigint,int,bigint,int,int,bigint) to authenticated;
grant execute on function public.admin_flash_ads_channel(uuid,boolean) to authenticated;
grant execute on function public.admin_flash_ads_report_action(uuid,text) to authenticated;
