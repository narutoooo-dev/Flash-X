-- 202612300002_miniapp_server_foundation
-- Flash X mini apps: server + Admin + client adapters + demo test
-- receipts, integrated 2026-12-30 from the four staged tracks. Non-destructive: no DROP of tables,
-- columns or data; only additive columns/tables/policies/functions, one
-- seeded limit row, and publication additions guarded by existence checks.
-- Rollback simulation notes are at the end of this file (commented out).
--
-- What this adds
--   1. bot_apps: is_main / is_enabled / sort_order (main mini app +
--      Admin kill switch), https URL check, public read of enabled apps
--      of active bots (today only the bot owner/Admin can read bot_apps,
--      so no ordinary user can resolve a mini app URL at all).
--   2. bot_menu_buttons: per-user menu button override (Bot API
--      setChatMenuButton with chat_id), falling back to bots.menu_button.
--   3. miniapp_sessions: per user+bot(+app) minimized/restorable state
--      that survives app restart, server-enforced cap from app_limits
--      key 'miniapp_minimized_max' (free/premium, null = unlimited,
--      0 = minimizing disabled).
--   4. miniapp_launch: resolves menu/app/inline URL, validates https,
--      rejects suspended/disabled bots/apps, mints signed initData
--      (HMAC-SHA256, secret = HMAC("WebAppData", bot token hash);
--      see REPORT.md for why the raw-token Telegram scheme is
--      impossible here and what bot developers must use instead).
--   5. miniapp_send_data: web_app_data delivery into bot_updates
--      (getUpdates/webhook) + optional visible service message.
--   6. Admin RPCs: admin_miniapp_overview / admin_set_bot_app_enabled /
--      admin_set_bot_menu_button (owner-or-admin, audited).
--   7. app_config key 'miniapp_config' (enabled + initData TTL) and
--      feature_flags row 'mini_apps' for staged rollout.
--   8. Realtime publication: bot_apps, miniapp_sessions (own rows via
--      RLS). app_limits/app_config/feature_flags/bots are already in
--      the publication, so the limit + config reach clients live.

begin;

-- ---------------------------------------------------------------------
-- 1. bot_apps completion
-- ---------------------------------------------------------------------
alter table public.bot_apps
  add column if not exists is_main boolean not null default false,
  add column if not exists is_enabled boolean not null default true,
  add column if not exists sort_order integer not null default 0,
  -- Admin gate: 'approved' (default, BotFather apps work as today),
  -- 'pending' (awaiting Admin approval when approval_required is on),
  -- 'closed' (Admin closed it; never launches, sessions stay stored).
  add column if not exists approval_status text not null
    default 'approved'
    check (approval_status in ('pending','approved','closed')),
  -- Per-app rollout percentage; Admin picks from the ready list
  -- (0,1,5,10,25,50,100) enforced in admin_set_bot_app_rollout.
  add column if not exists rollout_percent integer not null default 100
    check (rollout_percent between 0 and 100);

-- One main mini app per bot (partial unique index; additive only).
create unique index if not exists bot_apps_one_main_per_bot
  on public.bot_apps (bot_id) where is_main;

-- URLs are https-only everywhere else (BotFather enforces the prefix);
-- enforce it at the table too. NOT VALID so existing rows (none today)
-- can never block the migration; new/updated rows are checked.
do $$
begin
  if not exists (select 1 from pg_constraint
                  where conname = 'bot_apps_url_https'
                    and conrelid = 'public.bot_apps'::regclass) then
    alter table public.bot_apps
      add constraint bot_apps_url_https check (url like 'https://%')
      not valid;
  end if;
end $$;

alter table public.bot_apps enable row level security;

-- Ordinary users must be able to resolve an enabled mini app of an
-- active, non-deleted bot (deep link / attach menu / profile). The
-- existing owner/Admin policy stays untouched.
drop policy if exists bot_apps_public_read on public.bot_apps;
create policy bot_apps_public_read on public.bot_apps
  for select to authenticated
  using (is_enabled and approval_status <> 'closed' and exists (
    select 1 from public.bots b
     where b.id = bot_apps.bot_id
       and b.is_active and b.deleted_at is null
       and (b.suspended_until is null or b.suspended_until <= now())));

-- ---------------------------------------------------------------------
-- 2. Per-user menu button override (setChatMenuButton with chat_id)
-- ---------------------------------------------------------------------
create table if not exists public.bot_menu_buttons (
  bot_id uuid not null references public.bots(id) on delete cascade,
  user_id uuid not null references public.profiles(id) on delete cascade,
  menu_button jsonb not null default '{"type":"default"}'::jsonb,
  updated_at timestamptz not null default now(),
  primary key (bot_id, user_id)
);
alter table public.bot_menu_buttons enable row level security;
drop policy if exists bot_menu_buttons_own_read on public.bot_menu_buttons;
create policy bot_menu_buttons_own_read on public.bot_menu_buttons
  for select to authenticated
  using (user_id = auth.uid() or public.is_owner_or_admin());
-- Writes go through RPCs / service role only (no insert/update policy).

-- ---------------------------------------------------------------------
-- 3. Minimized / restorable mini app sessions (per user + bot + app)
-- ---------------------------------------------------------------------
create table if not exists public.miniapp_sessions (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.profiles(id) on delete cascade,
  bot_id uuid not null references public.bots(id) on delete cascade,
  app_id uuid references public.bot_apps(id) on delete cascade,
  -- '' for the bot menu-button / main app surface; short_name otherwise.
  app_key text not null default '',
  url text not null,
  title text not null default '',
  state text not null default 'minimized'
    check (state in ('open','minimized')),
  -- Opaque client restore payload (scroll, route, draft...). Capped
  -- server-side in miniapp_session_upsert; never trusted for auth.
  restore_state jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  last_active_at timestamptz not null default now(),
  unique (user_id, bot_id, app_key)
);
create index if not exists miniapp_sessions_user_idx
  on public.miniapp_sessions (user_id, last_active_at desc);
alter table public.miniapp_sessions enable row level security;
drop policy if exists miniapp_sessions_own_read on public.miniapp_sessions;
create policy miniapp_sessions_own_read on public.miniapp_sessions
  for select to authenticated
  using (user_id = auth.uid());
-- Writes only via the RPCs below (cap enforcement cannot be bypassed
-- by a direct PostgREST insert: there is no insert/update/delete
-- policy, and the RPCs are security definer).

-- ---------------------------------------------------------------------
-- 4. Config + limit seeds (idempotent; Admin values are never reset)
-- ---------------------------------------------------------------------
insert into public.app_limits (key, free_value, premium_value, note)
values ('miniapp_minimized_max', 3, 10,
        'Max minimized mini apps kept per user; null = unlimited; 0 = minimizing disabled')
on conflict (key) do nothing;

insert into public.app_config (key, value)
values ('miniapp_config',
        '{"enabled":true,"approval_required":false,"init_data_ttl_seconds":86400,"restore_state_max_bytes":16384,"theme_sync":true,"haptics":true,"close_confirmation":true}'::jsonb)
on conflict (key) do nothing;

insert into public.feature_flags
  (key, description, is_enabled, audience, rollout_percent,
   title_ar, description_ar, scope_ar)
values ('mini_apps', 'Bot mini apps (web apps) launch + minimized restore',
        true, 'all', 100,
        'التطبيقات المصغّرة للبوتات',
        'تشغيل التطبيقات المصغّرة داخل البوتات مع حفظ الجلسات المصغّرة واستعادتها بعد إعادة تشغيل التطبيق.',
        'كل المستخدمين')
on conflict (key) do nothing;

-- ---------------------------------------------------------------------
-- 5. Helpers
-- ---------------------------------------------------------------------
create or replace function public.miniapp_config()
returns jsonb
language sql stable security definer
set search_path to 'public'
as $$
  select coalesce(
    (select value from public.app_config where key = 'miniapp_config'),
    '{"enabled":true,"approval_required":false,"init_data_ttl_seconds":86400,"restore_state_max_bytes":16384,"theme_sync":true,"haptics":true,"close_confirmation":true}'::jsonb);
$$;

create or replace function public.miniapp_enabled()
returns boolean
language sql stable security definer
set search_path to 'public'
as $$
  select coalesce((public.miniapp_config()->>'enabled')::boolean, true)
     and coalesce((select is_enabled from public.feature_flags
                    where key = 'mini_apps'), true);
$$;

-- Deterministic per-user bucket 0..99 for percentage rollouts
-- (same user always in/out for a given salt; no flicker on restart).
create or replace function public.miniapp_rollout_bucket(
  p_user uuid, p_salt text)
returns integer
language sql immutable
set search_path to 'public'
as $$
  select (abs(hashtextextended(p_user::text || ':' || p_salt, 31)) % 100)::integer;
$$;

-- Global switch + feature-flag percentage rollout for this user.
create or replace function public.miniapp_enabled_for(p_user uuid)
returns boolean
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v_flag public.feature_flags%rowtype;
begin
  if not coalesce((public.miniapp_config()->>'enabled')::boolean, true) then
    return false;
  end if;
  select * into v_flag from public.feature_flags where key = 'mini_apps';
  if v_flag.key is null then return true; end if;
  if not v_flag.is_enabled then return false; end if;
  if v_flag.rollout_percent >= 100 then return true; end if;
  if v_flag.rollout_percent <= 0 then return false; end if;
  return public.miniapp_rollout_bucket(p_user, 'mini_apps')
         < v_flag.rollout_percent;
end $$;

-- Effective minimized cap for a user: app_limits free/premium value.
-- null = unlimited. Missing row falls back to 3 (never unlimited by
-- accident). 0 = minimizing disabled by the Admin.
create or replace function public.miniapp_minimized_limit(p_user uuid)
returns bigint
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v bigint; v_found boolean;
begin
  select case when public.flash_is_premium(p_user)
              then premium_value else free_value end, true
    into v, v_found
    from public.app_limits where key = 'miniapp_minimized_max';
  if not coalesce(v_found, false) then return 3; end if;
  return v; -- may be null = unlimited
end $$;

-- Canonical menu button shape for clients/Bot API:
--   {"type":"default"} | {"type":"commands"} |
--   {"type":"web_app","text":"...","web_app":{"url":"https://..."}}
-- Stored bots.menu_button uses the flat BotFather shape
-- {"type":"web_app","text":"...","url":"https://..."}; normalize here
-- so every consumer sees one shape.
create or replace function public.miniapp_normalize_menu_button(p jsonb)
returns jsonb
language plpgsql immutable
set search_path to 'public'
as $$
declare v_type text := coalesce(p->>'type', 'default');
begin
  if v_type = 'commands' then
    return jsonb_build_object('type', 'commands');
  elsif v_type = 'web_app' then
    return jsonb_build_object(
      'type', 'web_app',
      'text', coalesce(nullif(p->>'text', ''), 'Menu'),
      'web_app', jsonb_build_object(
        'url', coalesce(p->'web_app'->>'url', p->>'url', '')));
  end if;
  return jsonb_build_object('type', 'default');
end $$;

-- ---------------------------------------------------------------------
-- 6. Launch: resolve URL + mint signed initData
--    p_source: 'menu' (menu button), 'app' (bot_apps short_name),
--              'main' (bot main mini app), 'inline' (web_app button
--              URL supplied by the message; https + bot must be live).
--    Returns {url, init_data, bot:{...}, app:{...}|null,
--             menu_button, minimized_limit, config}
-- ---------------------------------------------------------------------
create or replace function public.miniapp_launch(
  p_bot uuid, p_source text default 'menu',
  p_short_name text default null, p_url text default null,
  p_start_param text default null, p_chat uuid default null)
returns jsonb
language plpgsql security definer
set search_path to 'public', 'extensions'
as $$
declare
  v_me uuid := auth.uid();
  v_bot public.bots%rowtype;
  v_app public.bot_apps%rowtype;
  v_profile public.profiles%rowtype;
  v_url text;
  v_menu jsonb;
  v_auth_date bigint := extract(epoch from now())::bigint;
  v_user jsonb;
  v_pairs text;
  v_secret bytea;
  v_hash text;
  v_token_hash text;
  v_query_id text;
  v_chat_type text;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  if not public.miniapp_enabled_for(v_me) then
    raise exception 'miniapp_disabled';
  end if;
  select * into v_bot from public.bots
   where id = p_bot and is_active and deleted_at is null;
  if v_bot.id is null then raise exception 'bot_not_found'; end if;
  if v_bot.suspended_until is not null
     and v_bot.suspended_until > now() then
    raise exception 'bot_suspended';
  end if;
  if exists (select 1 from public.bot_blocks
              where user_id = v_me and bot_id = p_bot) then
    raise exception 'bot_blocked';
  end if;

  -- Per-user override wins over the bot-wide menu button.
  select menu_button into v_menu from public.bot_menu_buttons
   where bot_id = p_bot and user_id = v_me;
  v_menu := public.miniapp_normalize_menu_button(
              coalesce(v_menu, v_bot.menu_button));

  if p_source = 'app' then
    select * into v_app from public.bot_apps
     where bot_id = p_bot and short_name = lower(coalesce(p_short_name, ''));
    if v_app.id is null then raise exception 'miniapp_not_found'; end if;
    if not v_app.is_enabled or v_app.approval_status = 'closed' then
      raise exception 'miniapp_disabled';
    end if;
    if v_app.approval_status = 'pending'
       and coalesce((public.miniapp_config()->>'approval_required')::boolean,
                    false) then
      raise exception 'miniapp_pending_approval';
    end if;
    if public.miniapp_rollout_bucket(v_me, 'app:' || v_app.id::text)
         >= v_app.rollout_percent then
      raise exception 'miniapp_rollout_excluded';
    end if;
    v_url := v_app.url;
  elsif p_source = 'main' then
    select * into v_app from public.bot_apps
     where bot_id = p_bot and is_main;
    if v_app.id is null then raise exception 'miniapp_not_found'; end if;
    if not v_app.is_enabled or v_app.approval_status = 'closed' then
      raise exception 'miniapp_disabled';
    end if;
    if v_app.approval_status = 'pending'
       and coalesce((public.miniapp_config()->>'approval_required')::boolean,
                    false) then
      raise exception 'miniapp_pending_approval';
    end if;
    if public.miniapp_rollout_bucket(v_me, 'app:' || v_app.id::text)
         >= v_app.rollout_percent then
      raise exception 'miniapp_rollout_excluded';
    end if;
    v_url := v_app.url;
  elsif p_source = 'inline' then
    v_url := nullif(trim(coalesce(p_url, '')), '');
    if v_url is null then raise exception 'miniapp_url_invalid'; end if;
  else -- 'menu'
    if v_menu->>'type' <> 'web_app' then
      raise exception 'miniapp_not_found';
    end if;
    v_url := v_menu->'web_app'->>'url';
  end if;
  if v_url is null or v_url not like 'https://%' then
    raise exception 'miniapp_url_invalid';
  end if;

  select * into v_profile from public.profiles where id = v_me;
  v_user := jsonb_build_object(
    'id', v_profile.numeric_id,
    'first_name', coalesce(nullif(v_profile.first_name, ''),
                           v_profile.display_name, ''),
    'last_name', coalesce(v_profile.last_name, ''),
    'username', coalesce(v_profile.username, ''),
    'language_code', 'ar',
    'is_premium', coalesce(v_profile.is_premium, false),
    'photo_url', coalesce(v_profile.avatar_url, ''));
  v_query_id := encode(extensions.gen_random_bytes(16), 'hex');
  if p_chat is not null then
    select type into v_chat_type from public.chats where id = p_chat;
  end if;

  -- initData: Telegram data-check-string layout (sorted key=value
  -- lines), HMAC-SHA256. The raw bot token does not exist server-side
  -- (only its sha256 in bot_tokens), so the secret is derived from
  -- that hash: secret = HMAC_SHA256(key="WebAppData",
  -- msg=token_hash_hex). Bot developers validate with the sha256 hex
  -- of their token in place of the token (documented in REPORT.md).
  select token_hash into v_token_hash from public.bot_tokens
   where bot_id = p_bot;
  if v_token_hash is null then raise exception 'bot_token_missing'; end if;
  v_pairs := 'auth_date=' || v_auth_date
          || E'\nquery_id=' || v_query_id
          || case when nullif(trim(coalesce(p_start_param, '')), '')
                       is not null
                  then E'\nstart_param=' || trim(p_start_param) else '' end
          || E'\nuser=' || v_user::text;
  v_secret := extensions.hmac(v_token_hash, 'WebAppData', 'sha256');
  v_hash := encode(extensions.hmac(convert_to(v_pairs, 'UTF8'), v_secret, 'sha256'), 'hex');

  return jsonb_build_object(
    'url', v_url,
    'init_data',
      'query_id=' || v_query_id
      || '&user=' || public.miniapp_url_encode(v_user::text)
      || '&auth_date=' || v_auth_date
      || case when nullif(trim(coalesce(p_start_param, '')), '')
                   is not null
              then '&start_param='
                   || public.miniapp_url_encode(trim(p_start_param))
              else '' end
      || '&hash=' || v_hash,
    'auth_date', v_auth_date,
    'init_data_ttl_seconds',
      coalesce((public.miniapp_config()->>'init_data_ttl_seconds')::bigint,
               86400),
    'chat_type', coalesce(v_chat_type, 'private'),
    'bot', jsonb_build_object('id', v_bot.id,
                              'numeric_id', v_bot.numeric_id,
                              'username', v_bot.username,
                              'display_name', v_bot.display_name),
    'app', case when v_app.id is null then null else jsonb_build_object(
             'id', v_app.id, 'short_name', v_app.short_name,
             'title', v_app.title, 'description', v_app.description,
             'is_main', v_app.is_main) end,
    'menu_button', v_menu,
    'minimized_limit', public.miniapp_minimized_limit(v_me),
    'config', public.miniapp_config());
end $$;

-- Resolve a bot's mini apps + effective menu button for the client
-- (attach menu / profile / deep link), without minting initData.
create or replace function public.miniapp_bot_surface(p_bot uuid)
returns jsonb
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid(); v_bot public.bots%rowtype; v_menu jsonb;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  select * into v_bot from public.bots
   where id = p_bot and is_active and deleted_at is null;
  if v_bot.id is null then raise exception 'bot_not_found'; end if;
  select menu_button into v_menu from public.bot_menu_buttons
   where bot_id = p_bot and user_id = v_me;
  return jsonb_build_object(
    'enabled', public.miniapp_enabled(),
    'menu_button', public.miniapp_normalize_menu_button(
                     coalesce(v_menu, v_bot.menu_button)),
    'apps', coalesce((select jsonb_agg(jsonb_build_object(
                        'id', a.id, 'short_name', a.short_name,
                        'title', a.title, 'description', a.description,
                        'url', a.url, 'is_main', a.is_main,
                        'photo_media', a.photo_media)
                        order by a.is_main desc, a.sort_order, a.created_at)
                       from public.bot_apps a
                      where a.bot_id = p_bot and a.is_enabled), '[]'::jsonb),
    'minimized_limit', public.miniapp_minimized_limit(v_me),
    'config', public.miniapp_config());
end $$;

-- ---------------------------------------------------------------------
-- 7. Minimized session persistence with server-enforced cap
-- ---------------------------------------------------------------------
create or replace function public.miniapp_session_upsert(
  p_bot uuid, p_app_key text default '', p_url text default null,
  p_title text default '', p_state text default 'minimized',
  p_restore_state jsonb default '{}'::jsonb)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid();
  v_limit bigint;
  v_count bigint;
  v_row public.miniapp_sessions%rowtype;
  v_app_id uuid;
  v_max_bytes bigint := coalesce(
    (public.miniapp_config()->>'restore_state_max_bytes')::bigint, 16384);
begin
  if v_me is null then raise exception 'auth_required'; end if;
  if not public.miniapp_enabled() then
    raise exception 'miniapp_disabled';
  end if;
  if p_state not in ('open','minimized') then
    raise exception 'miniapp_state_invalid';
  end if;
  if p_url is null or p_url not like 'https://%' then
    raise exception 'miniapp_url_invalid';
  end if;
  if octet_length(coalesce(p_restore_state, '{}'::jsonb)::text)
       > v_max_bytes then
    raise exception 'miniapp_restore_state_too_large';
  end if;
  if not exists (select 1 from public.bots
                  where id = p_bot and is_active
                    and deleted_at is null) then
    raise exception 'bot_not_found';
  end if;
  select id into v_app_id from public.bot_apps
   where bot_id = p_bot and short_name = lower(coalesce(p_app_key, ''));

  -- Serialize cap checks per user so two devices cannot race past it.
  perform pg_advisory_xact_lock(hashtextextended(v_me::text, 77));

  if p_state = 'minimized' then
    v_limit := public.miniapp_minimized_limit(v_me);
    if v_limit is not null then
      if v_limit <= 0 then raise exception 'miniapp_minimized_limit'; end if;
      select count(*) into v_count from public.miniapp_sessions
       where user_id = v_me and state = 'minimized'
         and not (bot_id = p_bot
                  and app_key = coalesce(p_app_key, ''));
      if v_count >= v_limit then
        raise exception 'miniapp_minimized_limit';
      end if;
    end if;
  end if;

  insert into public.miniapp_sessions
    (user_id, bot_id, app_id, app_key, url, title, state,
     restore_state, last_active_at, updated_at)
  values (v_me, p_bot, v_app_id, coalesce(p_app_key, ''), p_url,
          coalesce(p_title, ''), p_state,
          coalesce(p_restore_state, '{}'::jsonb), now(), now())
  on conflict (user_id, bot_id, app_key) do update
    set app_id = excluded.app_id, url = excluded.url,
        title = excluded.title, state = excluded.state,
        restore_state = excluded.restore_state,
        last_active_at = now(), updated_at = now()
  returning * into v_row;

  return jsonb_build_object(
    'session', to_jsonb(v_row),
    'minimized_limit', public.miniapp_minimized_limit(v_me),
    'minimized_count', (select count(*) from public.miniapp_sessions
                         where user_id = v_me and state = 'minimized'));
end $$;

-- Restore list after app restart (newest first), joined with bot/app
-- display data so the client can render minimized chips immediately.
create or replace function public.miniapp_sessions_list()
returns jsonb
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid();
begin
  if v_me is null then raise exception 'auth_required'; end if;
  return jsonb_build_object(
    'enabled', public.miniapp_enabled(),
    'minimized_limit', public.miniapp_minimized_limit(v_me),
    'config', public.miniapp_config(),
    'sessions', coalesce((
      select jsonb_agg(jsonb_build_object(
               'id', s.id, 'bot_id', s.bot_id, 'app_id', s.app_id,
               'app_key', s.app_key, 'url', s.url, 'title', s.title,
               'state', s.state, 'restore_state', s.restore_state,
               'last_active_at', s.last_active_at,
               'bot_username', b.username,
               'bot_display_name', b.display_name,
               'bot_photo_url', b.photo_url,
               'bot_photo_media', b.photo_media,
               'app_title', a.title, 'app_photo_media', a.photo_media,
               'app_enabled', coalesce(a.is_enabled, true),
               'bot_active', b.is_active)
               order by s.last_active_at desc)
        from public.miniapp_sessions s
        join public.bots b on b.id = s.bot_id
        left join public.bot_apps a on a.id = s.app_id
       where s.user_id = v_me), '[]'::jsonb));
end $$;

create or replace function public.miniapp_session_close(
  p_bot uuid, p_app_key text default '')
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid(); v_deleted int;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  delete from public.miniapp_sessions
   where user_id = v_me and bot_id = p_bot
     and app_key = coalesce(p_app_key, '');
  get diagnostics v_deleted = row_count;
  return jsonb_build_object('closed', v_deleted > 0,
    'minimized_limit', public.miniapp_minimized_limit(v_me),
    'minimized_count', (select count(*) from public.miniapp_sessions
                         where user_id = v_me and state = 'minimized'));
end $$;

-- ---------------------------------------------------------------------
-- 8. web_app_data: mini app -> bot (Bot API update shape)
-- ---------------------------------------------------------------------
create or replace function public.miniapp_send_data(
  p_bot uuid, p_data text, p_button_text text default '')
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid();
  v_bot public.bots%rowtype;
  v_profile public.profiles%rowtype;
  v_chat public.chats%rowtype;
  v_update_id bigint;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  if not public.miniapp_enabled() then
    raise exception 'miniapp_disabled';
  end if;
  if p_data is null or octet_length(p_data) = 0
     or octet_length(p_data) > 4096 then
    raise exception 'miniapp_data_invalid';
  end if;
  select * into v_bot from public.bots
   where id = p_bot and is_active and deleted_at is null;
  if v_bot.id is null then raise exception 'bot_not_found'; end if;
  if exists (select 1 from public.bot_blocks
              where user_id = v_me and bot_id = p_bot) then
    raise exception 'bot_blocked';
  end if;
  select * into v_profile from public.profiles where id = v_me;
  select * into v_chat from public.chats
   where bot_id = p_bot and type = 'direct' and owner_id = v_me
   limit 1;

  insert into public.bot_updates (bot_id, update, status)
  values (p_bot, jsonb_build_object(
    'message', jsonb_build_object(
      'message_id', 0,
      'from', jsonb_build_object(
        'id', v_profile.numeric_id, 'is_bot', false,
        'first_name', coalesce(nullif(v_profile.first_name, ''),
                               v_profile.display_name, ''),
        'username', coalesce(v_profile.username, '')),
      'chat', jsonb_build_object(
        'id', coalesce(v_chat.numeric_id, v_profile.numeric_id),
        'type', 'private'),
      'date', extract(epoch from now())::bigint,
      'web_app_data', jsonb_build_object(
        'data', p_data,
        'button_text', coalesce(p_button_text, '')))), 'pending')
  returning id into v_update_id;

  return jsonb_build_object('ok', true, 'update_id', v_update_id);
end $$;

-- ---------------------------------------------------------------------
-- 9. Admin controls (owner-or-admin, audited; Fusha strings live in
--    the Admin app, keys/codes stay stable English here)
-- ---------------------------------------------------------------------
create or replace function public.admin_miniapp_overview()
returns jsonb
language plpgsql stable security definer
set search_path to 'public'
as $$
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  return jsonb_build_object(
    'config', public.miniapp_config(),
    'enabled', public.miniapp_enabled(),
    'minimized_limit_row', (select to_jsonb(l) from public.app_limits l
                             where key = 'miniapp_minimized_max'),
    'bots', coalesce((
      select jsonb_agg(jsonb_build_object(
               'id', b.id, 'username', b.username,
               'display_name', b.display_name,
               'is_active', b.is_active,
               'menu_button', public.miniapp_normalize_menu_button(
                                b.menu_button),
               'apps', coalesce((
                 select jsonb_agg(jsonb_build_object(
                          'id', a.id, 'short_name', a.short_name,
                          'title', a.title, 'url', a.url,
                          'is_main', a.is_main,
                          'is_enabled', a.is_enabled,
                          'approval_status', a.approval_status,
                          'rollout_percent', a.rollout_percent)
                          order by a.is_main desc, a.sort_order,
                                   a.created_at)
                   from public.bot_apps a where a.bot_id = b.id),
                 '[]'::jsonb),
               'minimized_sessions', (select count(*)
                   from public.miniapp_sessions s
                  where s.bot_id = b.id and s.state = 'minimized'))
               order by b.created_at desc)
        from public.bots b where b.deleted_at is null), '[]'::jsonb));
end $$;

create or replace function public.admin_set_bot_app_enabled(
  p_app uuid, p_enabled boolean)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_row public.bot_apps%rowtype;
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  update public.bot_apps
     set is_enabled = p_enabled, updated_at = now()
   where id = p_app returning * into v_row;
  if v_row.id is null then raise exception 'miniapp_not_found'; end if;
  perform public.admin_audit('set_bot_app_enabled', 'bot_app',
    p_app::text, jsonb_build_object('enabled', p_enabled,
                                    'bot_id', v_row.bot_id));
  return to_jsonb(v_row);
end $$;

-- Admin sets/clears a bot-wide menu button. p_menu_button uses the
-- canonical shape; stored back in the flat BotFather shape so the
-- existing client botInfo mapping keeps working unchanged.
create or replace function public.admin_set_bot_menu_button(
  p_bot uuid, p_menu_button jsonb)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_menu jsonb := public.miniapp_normalize_menu_button(p_menu_button);
        v_stored jsonb;
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  if v_menu->>'type' = 'web_app' then
    if coalesce(v_menu->'web_app'->>'url', '') not like 'https://%' then
      raise exception 'miniapp_url_invalid';
    end if;
    v_stored := jsonb_build_object('type', 'web_app',
                  'text', v_menu->>'text',
                  'url', v_menu->'web_app'->>'url');
  else
    v_stored := v_menu;
  end if;
  update public.bots set menu_button = v_stored, updated_at = now()
   where id = p_bot;
  if not found then raise exception 'bot_not_found'; end if;
  perform public.admin_audit('set_bot_menu_button', 'bot', p_bot::text,
    jsonb_build_object('menu_button', v_menu));
  return jsonb_build_object('bot_id', p_bot, 'menu_button', v_menu);
end $$;

-- ---------------------------------------------------------------------
-- 9b. Admin approval / close / percentage rollout (ready lists only:
--     the Admin app offers selections, never a typed key or percent;
--     the RPCs re-validate against the same ready lists server-side)
-- ---------------------------------------------------------------------
create or replace function public.admin_set_bot_app_approval(
  p_app uuid, p_status text)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_row public.bot_apps%rowtype;
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  if p_status not in ('pending','approved','closed') then
    raise exception 'miniapp_approval_invalid';
  end if;
  update public.bot_apps
     set approval_status = p_status, updated_at = now()
   where id = p_app returning * into v_row;
  if v_row.id is null then raise exception 'miniapp_not_found'; end if;
  perform public.admin_audit('set_bot_app_approval', 'bot_app',
    p_app::text, jsonb_build_object('status', p_status,
                                    'bot_id', v_row.bot_id));
  return to_jsonb(v_row);
end $$;

create or replace function public.admin_set_bot_app_rollout(
  p_app uuid, p_percent integer)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_row public.bot_apps%rowtype;
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  if p_percent not in (0,1,5,10,25,50,100) then
    raise exception 'miniapp_rollout_invalid';
  end if;
  update public.bot_apps
     set rollout_percent = p_percent, updated_at = now()
   where id = p_app returning * into v_row;
  if v_row.id is null then raise exception 'miniapp_not_found'; end if;
  perform public.admin_audit('set_bot_app_rollout', 'bot_app',
    p_app::text, jsonb_build_object('percent', p_percent,
                                    'bot_id', v_row.bot_id));
  return to_jsonb(v_row);
end $$;

-- Global mini-apps rollout percentage (feature_flags.mini_apps),
-- same ready list; reaches clients realtime via feature_flags.
create or replace function public.admin_set_miniapp_rollout(
  p_percent integer, p_enabled boolean default true)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_row public.feature_flags%rowtype;
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  if p_percent not in (0,1,5,10,25,50,100) then
    raise exception 'miniapp_rollout_invalid';
  end if;
  update public.feature_flags
     set rollout_percent = p_percent, is_enabled = p_enabled,
         updated_at = now()
   where key = 'mini_apps' returning * into v_row;
  if v_row.key is null then raise exception 'miniapp_not_found'; end if;
  perform public.admin_audit('set_miniapp_rollout', 'feature_flag',
    'mini_apps', jsonb_build_object('percent', p_percent,
                                    'enabled', p_enabled));
  return to_jsonb(v_row);
end $$;

-- ---------------------------------------------------------------------
-- 9c. Mini app payments: Stars (XTR) + GRAM wallet, server-verified.
--     Bot creates an invoice (Bot API createInvoiceLink -> row here,
--     service role). The user pays ONLY through miniapp_invoice_pay:
--     balances move inside one transaction with ledger entries on
--     both sides and a successful_payment update to the bot. The
--     mini app itself can never mark anything paid.
--     amount: whole Stars for XTR; nano-GRAM (1 GRAM = 1e9) for GRAM,
--     matching wallet_accounts.balance units.
-- ---------------------------------------------------------------------
create table if not exists public.miniapp_invoices (
  id uuid primary key default gen_random_uuid(),
  bot_id uuid not null references public.bots(id) on delete cascade,
  app_id uuid references public.bot_apps(id) on delete set null,
  title text not null default '',
  description text not null default '',
  payload text not null default '',
  currency text not null check (currency in ('XTR','GRAM')),
  amount bigint not null check (amount > 0),
  status text not null default 'pending'
    check (status in ('pending','paid','cancelled','expired','refunded')),
  payer_id uuid references public.profiles(id) on delete set null,
  idempotency_key text,
  charge_id text,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null default (now() + interval '7 days'),
  paid_at timestamptz,
  refunded_at timestamptz
);
create unique index if not exists miniapp_invoices_idempotency_idx
  on public.miniapp_invoices (payer_id, idempotency_key)
  where idempotency_key is not null;
create index if not exists miniapp_invoices_bot_idx
  on public.miniapp_invoices (bot_id, created_at desc);
alter table public.miniapp_invoices enable row level security;
drop policy if exists miniapp_invoices_own_read on public.miniapp_invoices;
create policy miniapp_invoices_own_read on public.miniapp_invoices
  for select to authenticated
  using (payer_id = auth.uid() or public.is_owner_or_admin()
         or exists (select 1 from public.bots b
                     where b.id = miniapp_invoices.bot_id
                       and b.owner_id = auth.uid()));
-- No insert/update policy: creation is Bot API (service role),
-- payment/refund only through the RPCs below.

create or replace function public.miniapp_invoice_get(p_invoice uuid)
returns jsonb
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid(); v_inv public.miniapp_invoices%rowtype;
        v_bot public.bots%rowtype; v_balance bigint;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  select * into v_inv from public.miniapp_invoices where id = p_invoice;
  if v_inv.id is null then raise exception 'invoice_not_found'; end if;
  select * into v_bot from public.bots where id = v_inv.bot_id;
  if v_inv.currency = 'XTR' then
    select balance into v_balance from public.stars_balances
     where user_id = v_me;
  else
    select balance into v_balance from public.wallet_accounts
     where user_id = v_me;
  end if;
  return jsonb_build_object(
    'id', v_inv.id, 'bot_id', v_inv.bot_id,
    'bot_username', v_bot.username,
    'bot_display_name', v_bot.display_name,
    'title', v_inv.title, 'description', v_inv.description,
    'currency', v_inv.currency, 'amount', v_inv.amount,
    'status', case when v_inv.status = 'pending'
                        and v_inv.expires_at <= now()
                   then 'expired' else v_inv.status end,
    'expires_at', v_inv.expires_at,
    'my_balance', coalesce(v_balance, 0),
    'can_pay', v_inv.status = 'pending' and v_inv.expires_at > now()
               and coalesce(v_balance, 0) >= v_inv.amount
               and v_bot.is_active and v_bot.deleted_at is null);
end $$;

create or replace function public.miniapp_invoice_pay(
  p_invoice uuid, p_idempotency_key text default null)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid();
  v_inv public.miniapp_invoices%rowtype;
  v_bot public.bots%rowtype;
  v_profile public.profiles%rowtype;
  v_balance bigint;
  v_owner_balance bigint;
  v_charge text;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  if not public.miniapp_enabled_for(v_me) then
    raise exception 'miniapp_disabled';
  end if;
  select * into v_inv from public.miniapp_invoices
   where id = p_invoice for update;
  if v_inv.id is null then raise exception 'invoice_not_found'; end if;
  -- Idempotent replay: same payer + key (or already paid by me)
  -- returns the settled invoice, never charges twice.
  if v_inv.status = 'paid' and v_inv.payer_id = v_me then
    return jsonb_build_object('status', 'paid', 'invoice_id', v_inv.id,
      'charge_id', v_inv.charge_id, 'currency', v_inv.currency,
      'amount', v_inv.amount, 'already_paid', true);
  end if;
  if v_inv.status <> 'pending' then
    raise exception 'invoice_not_payable';
  end if;
  if v_inv.expires_at <= now() then
    update public.miniapp_invoices set status = 'expired'
     where id = v_inv.id;
    raise exception 'invoice_expired';
  end if;
  select * into v_bot from public.bots where id = v_inv.bot_id;
  if v_bot.id is null or not v_bot.is_active
     or v_bot.deleted_at is not null
     or (v_bot.suspended_until is not null
         and v_bot.suspended_until > now()) then
    raise exception 'bot_not_found';
  end if;
  if v_bot.owner_id is null then raise exception 'bot_owner_missing'; end if;
  if exists (select 1 from public.bot_blocks
              where user_id = v_me and bot_id = v_inv.bot_id) then
    raise exception 'bot_blocked';
  end if;
  v_charge := 'miniapp_' || replace(v_inv.id::text, '-', '');

  if v_inv.currency = 'XTR' then
    -- flash_stars_move is service-role only for direct calls; nested
    -- inside this security-definer function it runs as the owner and
    -- raises insufficient_stars before any credit happens.
    v_balance := public.flash_stars_move(v_me, -v_inv.amount,
      'miniapp_payment', 'miniapp_invoice', v_inv.id::text,
      'miniapp:' || v_inv.id::text || ':debit',
      'Mini app payment to @' || v_bot.username);
    v_owner_balance := public.flash_stars_move(v_bot.owner_id,
      v_inv.amount, 'miniapp_earning', 'miniapp_invoice',
      v_inv.id::text, 'miniapp:' || v_inv.id::text || ':credit',
      'Mini app earning from @' || v_bot.username);
  else -- GRAM wallet (nano units), frozen wallets cannot pay
    perform public.wallet_ensure(v_me);
    perform public.wallet_ensure(v_bot.owner_id);
    if exists (select 1 from public.wallet_accounts
                where user_id = v_me and frozen) then
      raise exception 'wallet_frozen';
    end if;
    update public.wallet_accounts
       set balance = balance - v_inv.amount, updated_at = now()
     where user_id = v_me and balance >= v_inv.amount
    returning balance into v_balance;
    if v_balance is null then raise exception 'insufficient_gram'; end if;
    insert into public.wallet_ledger
      (user_id, delta, balance_after, kind, counterparty_id, fee,
       idempotency_key, comment)
    values (v_me, -v_inv.amount, v_balance, 'miniapp_payment',
            v_bot.owner_id, 0,
            'miniapp:' || v_inv.id::text || ':debit',
            'Mini app payment to @' || v_bot.username);
    update public.wallet_accounts
       set balance = balance + v_inv.amount, updated_at = now()
     where user_id = v_bot.owner_id
    returning balance into v_owner_balance;
    insert into public.wallet_ledger
      (user_id, delta, balance_after, kind, counterparty_id, fee,
       idempotency_key, comment)
    values (v_bot.owner_id, v_inv.amount, v_owner_balance,
            'miniapp_earning', v_me, 0,
            'miniapp:' || v_inv.id::text || ':credit',
            'Mini app earning from @' || v_bot.username);
  end if;

  update public.miniapp_invoices
     set status = 'paid', payer_id = v_me, paid_at = now(),
         charge_id = v_charge,
         idempotency_key = nullif(left(coalesce(p_idempotency_key,''),128),'')
   where id = v_inv.id;

  select * into v_profile from public.profiles where id = v_me;
  insert into public.bot_updates (bot_id, update, status)
  values (v_inv.bot_id, jsonb_build_object(
    'message', jsonb_build_object(
      'message_id', 0,
      'from', jsonb_build_object(
        'id', v_profile.numeric_id, 'is_bot', false,
        'first_name', coalesce(nullif(v_profile.first_name, ''),
                               v_profile.display_name, ''),
        'username', coalesce(v_profile.username, '')),
      'chat', jsonb_build_object('id', v_profile.numeric_id,
                                 'type', 'private'),
      'date', extract(epoch from now())::bigint,
      'successful_payment', jsonb_build_object(
        'currency', v_inv.currency,
        'total_amount', v_inv.amount,
        'invoice_payload', v_inv.payload,
        'telegram_payment_charge_id', v_charge,
        'provider_payment_charge_id', v_charge))), 'pending');

  return jsonb_build_object('status', 'paid', 'invoice_id', v_inv.id,
    'charge_id', v_charge, 'currency', v_inv.currency,
    'amount', v_inv.amount, 'my_balance', v_balance,
    'already_paid', false);
end $$;

-- Refund (Admin, or bot owner through Bot API refundStarPayment which
-- calls the service-role twin below). Reverses both ledger sides;
-- fails honestly if the bot owner already spent the proceeds.
create or replace function public.miniapp_invoice_refund_internal(
  p_invoice uuid)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_inv public.miniapp_invoices%rowtype;
        v_bot public.bots%rowtype; v_balance bigint;
begin
  select * into v_inv from public.miniapp_invoices
   where id = p_invoice for update;
  if v_inv.id is null then raise exception 'invoice_not_found'; end if;
  if v_inv.status = 'refunded' then
    return jsonb_build_object('status', 'refunded',
                              'invoice_id', v_inv.id,
                              'already_refunded', true);
  end if;
  if v_inv.status <> 'paid' then
    raise exception 'invoice_not_refundable';
  end if;
  select * into v_bot from public.bots where id = v_inv.bot_id;
  if v_inv.currency = 'XTR' then
    perform public.flash_stars_move(v_bot.owner_id, -v_inv.amount,
      'miniapp_refund', 'miniapp_invoice', v_inv.id::text,
      'miniapp:' || v_inv.id::text || ':refund-debit',
      'Mini app refund @' || v_bot.username);
    v_balance := public.flash_stars_move(v_inv.payer_id, v_inv.amount,
      'miniapp_refund', 'miniapp_invoice', v_inv.id::text,
      'miniapp:' || v_inv.id::text || ':refund-credit',
      'Mini app refund @' || v_bot.username);
  else
    update public.wallet_accounts
       set balance = balance - v_inv.amount, updated_at = now()
     where user_id = v_bot.owner_id and balance >= v_inv.amount
    returning balance into v_balance;
    if v_balance is null then raise exception 'insufficient_gram'; end if;
    insert into public.wallet_ledger
      (user_id, delta, balance_after, kind, counterparty_id, fee,
       idempotency_key, comment)
    values (v_bot.owner_id, -v_inv.amount, v_balance,
            'miniapp_refund', v_inv.payer_id, 0,
            'miniapp:' || v_inv.id::text || ':refund-debit',
            'Mini app refund @' || v_bot.username);
    update public.wallet_accounts
       set balance = balance + v_inv.amount, updated_at = now()
     where user_id = v_inv.payer_id
    returning balance into v_balance;
    insert into public.wallet_ledger
      (user_id, delta, balance_after, kind, counterparty_id, fee,
       idempotency_key, comment)
    values (v_inv.payer_id, v_inv.amount, v_balance,
            'miniapp_refund', v_bot.owner_id, 0,
            'miniapp:' || v_inv.id::text || ':refund-credit',
            'Mini app refund @' || v_bot.username);
  end if;
  update public.miniapp_invoices
     set status = 'refunded', refunded_at = now() where id = v_inv.id;
  return jsonb_build_object('status', 'refunded',
                            'invoice_id', v_inv.id,
                            'already_refunded', false);
end $$;

create or replace function public.admin_miniapp_invoice_refund(
  p_invoice uuid)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_result jsonb;
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  v_result := public.miniapp_invoice_refund_internal(p_invoice);
  perform public.admin_audit('miniapp_invoice_refund', 'miniapp_invoice',
    p_invoice::text, v_result);
  return v_result;
end $$;

-- ---------------------------------------------------------------------
-- 10. Grants + realtime publication (guarded, idempotent)
-- ---------------------------------------------------------------------
revoke all on function public.miniapp_launch(uuid,text,text,text,text,uuid)
  from public, anon;
revoke all on function public.miniapp_bot_surface(uuid) from public, anon;
revoke all on function
  public.miniapp_session_upsert(uuid,text,text,text,text,jsonb)
  from public, anon;
revoke all on function public.miniapp_sessions_list() from public, anon;
revoke all on function public.miniapp_session_close(uuid,text)
  from public, anon;
revoke all on function public.miniapp_send_data(uuid,text,text)
  from public, anon;
revoke all on function public.admin_miniapp_overview() from public, anon;
revoke all on function public.admin_set_bot_app_enabled(uuid,boolean)
  from public, anon;
revoke all on function public.admin_set_bot_menu_button(uuid,jsonb)
  from public, anon;
revoke all on function public.admin_set_bot_app_approval(uuid,text)
  from public, anon;
revoke all on function public.admin_set_bot_app_rollout(uuid,integer)
  from public, anon;
revoke all on function public.admin_set_miniapp_rollout(integer,boolean)
  from public, anon;
revoke all on function public.miniapp_invoice_get(uuid) from public, anon;
revoke all on function public.miniapp_invoice_pay(uuid,text)
  from public, anon;
revoke all on function public.admin_miniapp_invoice_refund(uuid)
  from public, anon;
-- Internal refund twin: service role only (Bot API refundStarPayment).
revoke all on function public.miniapp_invoice_refund_internal(uuid)
  from public, anon, authenticated;
grant execute on function
  public.miniapp_launch(uuid,text,text,text,text,uuid),
  public.miniapp_bot_surface(uuid),
  public.miniapp_session_upsert(uuid,text,text,text,text,jsonb),
  public.miniapp_sessions_list(),
  public.miniapp_session_close(uuid,text),
  public.miniapp_send_data(uuid,text,text),
  public.admin_miniapp_overview(),
  public.admin_set_bot_app_enabled(uuid,boolean),
  public.admin_set_bot_menu_button(uuid,jsonb),
  public.admin_set_bot_app_approval(uuid,text),
  public.admin_set_bot_app_rollout(uuid,integer),
  public.admin_set_miniapp_rollout(integer,boolean),
  public.miniapp_invoice_get(uuid),
  public.miniapp_invoice_pay(uuid,text),
  public.admin_miniapp_invoice_refund(uuid)
  to authenticated;
grant execute on function public.miniapp_invoice_refund_internal(uuid)
  to service_role;

do $$
begin
  if not exists (select 1 from pg_publication_tables
                  where pubname = 'supabase_realtime'
                    and schemaname = 'public'
                    and tablename = 'bot_apps') then
    alter publication supabase_realtime add table public.bot_apps;
  end if;
  if not exists (select 1 from pg_publication_tables
                  where pubname = 'supabase_realtime'
                    and schemaname = 'public'
                    and tablename = 'miniapp_sessions') then
    alter publication supabase_realtime add table public.miniapp_sessions;
  end if;
end $$;

-- ---------------------------------------------------------------------
-- 11. Integrator reconciliation (2026-12-30): ONE contract.
-- Canonical RPCs are the miniapp_* family above. The Android client
-- (FlashMiniApp / FlashEconomy) calls the flash_miniapp_* adapters
-- below, which return rows (client reads row 0) and delegate to the
-- canonical functions -- no second implementation of launch/payment.
-- Limit: app_limits.miniapp_minimized_max is the single Admin limit;
-- FlashExtra maps it to the client's tab cap. Percentage: feature
-- flag mini_apps (global) + bot_apps.rollout_percent (per app).
-- ---------------------------------------------------------------------

-- Percent-encode for initData values (data-check-string keeps the
-- decoded values, Telegram-style; a display name containing & or =
-- must not corrupt parsing or the HMAC check string).
create or replace function public.miniapp_url_encode(p text)
returns text
language plpgsql immutable
set search_path to 'public'
as $$
declare
  v_bytes bytea := convert_to(coalesce(p, ''), 'UTF8');
  v_out text := '';
  v_b int;
  i int;
begin
  for i in 0 .. octet_length(v_bytes) - 1 loop
    v_b := get_byte(v_bytes, i);
    if (v_b between 48 and 57) or (v_b between 65 and 90)
       or (v_b between 97 and 122)
       or v_b in (45, 46, 95, 126) then
      v_out := v_out || chr(v_b);
    else
      v_out := v_out || '%' || lpad(to_hex(v_b), 2, '0');
    end if;
  end loop;
  return v_out;
end $$;

-- Write-access grants (web_app_request_write_access): per user+bot.
create table if not exists public.bot_write_access (
  user_id uuid not null references public.profiles(id) on delete cascade,
  bot_id uuid not null references public.bots(id) on delete cascade,
  allowed boolean not null default true,
  updated_at timestamptz not null default now(),
  primary key (user_id, bot_id)
);
alter table public.bot_write_access enable row level security;
drop policy if exists bot_write_access_own_read on public.bot_write_access;
create policy bot_write_access_own_read on public.bot_write_access
  for select to authenticated
  using (user_id = auth.uid() or public.is_owner_or_admin());
-- Writes only via flash_miniapp_allow_send (security definer).

-- Demo test-payment receipts: records ONLY a test receipt; never
-- touches stars_balances / wallet_accounts / ledgers.
create table if not exists public.miniapp_demo_payments (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.profiles(id) on delete cascade,
  currency text not null check (currency in ('stars','gram')),
  amount bigint not null check (amount > 0),
  idempotency_key text not null,
  created_at timestamptz not null default now(),
  unique (user_id, idempotency_key)
);
alter table public.miniapp_demo_payments enable row level security;
drop policy if exists miniapp_demo_payments_own_read
  on public.miniapp_demo_payments;
create policy miniapp_demo_payments_own_read
  on public.miniapp_demo_payments for select to authenticated
  using (user_id = auth.uid() or public.is_owner_or_admin());

create or replace function public.miniapp_demo_test_payment(
  p_user uuid, p_currency text, p_amount bigint, p_idempotency_key text)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_id uuid;
begin
  if p_currency not in ('stars','gram')
     or (p_currency = 'stars' and p_amount <> 1)
     or (p_currency = 'gram' and p_amount <> 10000000) then
    raise exception 'test_amount_invalid';
  end if;
  insert into public.miniapp_demo_payments
    (user_id, currency, amount, idempotency_key)
  values (p_user, p_currency, p_amount, p_idempotency_key)
  on conflict (user_id, idempotency_key) do nothing
  returning id into v_id;
  if v_id is null then
    select id into v_id from public.miniapp_demo_payments
     where user_id = p_user and idempotency_key = p_idempotency_key;
  end if;
  return jsonb_build_object('receipt_id', v_id, 'test', true);
end $$;

-- Admin: choose a bot's main mini app (profile "Open App"). BotFather
-- has no /setmainapp flow yet; this is the owner/Admin path, audited.
create or replace function public.admin_set_bot_app_main(
  p_app uuid, p_is_main boolean default true)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_row public.bot_apps%rowtype;
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  select * into v_row from public.bot_apps where id = p_app;
  if v_row.id is null then raise exception 'miniapp_not_found'; end if;
  if p_is_main then
    update public.bot_apps set is_main = false, updated_at = now()
     where bot_id = v_row.bot_id and is_main and id <> p_app;
  end if;
  update public.bot_apps
     set is_main = p_is_main, updated_at = now()
   where id = p_app returning * into v_row;
  perform public.admin_audit('set_bot_app_main', 'bot_app',
    p_app::text, jsonb_build_object('is_main', p_is_main,
                                    'bot_id', v_row.bot_id));
  return to_jsonb(v_row);
end $$;

-- Client launch adapter: maps original TL request kinds to
-- miniapp_launch and returns the signed URL (initData in fragment).
create or replace function public.flash_miniapp_open(
  p_kind text default 'inline', p_bot uuid default null,
  p_app_id uuid default null, p_short_name text default null,
  p_url text default null, p_start_param text default null,
  p_platform text default 'android', p_theme_params text default null,
  p_write_allowed boolean default false, p_peer_kind text default null,
  p_peer_id uuid default null, p_reply_to_msg_id bigint default 0,
  p_silent boolean default false, p_compact boolean default false,
  p_fullscreen boolean default false)
returns table(url text, query_id bigint, same_origin boolean,
              fullsize boolean, fullscreen boolean)
language plpgsql security definer
set search_path to 'public'
as $$
declare
  v_bot uuid := p_bot;
  v_short text := p_short_name;
  v_source text;
  v_launch jsonb;
  v_base text;
  v_init text;
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  if v_bot is null and p_app_id is not null then
    select bot_id, short_name into v_bot, v_short
      from public.bot_apps where id = p_app_id;
  elsif p_app_id is not null and v_short is null then
    select short_name into v_short
      from public.bot_apps where id = p_app_id;
  end if;
  if v_bot is null then raise exception 'bot_not_found'; end if;
  v_source := case
    when p_kind = 'app' then 'app'
    when p_kind = 'main' then 'main'
    when nullif(trim(coalesce(p_url, '')), '') is not null then 'inline'
    else 'menu' end;
  v_launch := public.miniapp_launch(
    v_bot, v_source, v_short, p_url, p_start_param,
    case when p_peer_kind in ('chat','channel') then p_peer_id
         else null end);
  v_base := v_launch->>'url';
  v_init := v_launch->>'init_data';
  url := v_base
    || case when position('#' in v_base) > 0 then '&' else '#' end
    || 'tgWebAppData=' || public.miniapp_url_encode(v_init);
  query_id := (abs(hashtextextended(v_init, 7))
               % 9007199254740991)::bigint;
  if query_id = 0 then query_id := 1; end if;
  same_origin := true;
  fullsize := coalesce(p_compact, false) = false
              and p_kind in ('app','main');
  fullscreen := coalesce(p_fullscreen, false);
  return next;
end $$;

create or replace function public.flash_miniapp_get_app(
  p_bot uuid default null, p_short_name text default null,
  p_app_id uuid default null)
returns table(app_id uuid, bot_id uuid, short_name text, title text,
              description text, url text, inactive boolean,
              request_write_access boolean)
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid(); v_app public.bot_apps%rowtype;
        v_inactive boolean;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  select a.* into v_app from public.bot_apps a
    join public.bots b on b.id = a.bot_id
   where b.is_active and b.deleted_at is null
     and ((p_app_id is not null and a.id = p_app_id)
       or (p_bot is not null and a.bot_id = p_bot
           and a.short_name = lower(coalesce(p_short_name, ''))))
   limit 1;
  if v_app.id is null then raise exception 'miniapp_not_found'; end if;
  v_inactive := not v_app.is_enabled
    or v_app.approval_status = 'closed'
    or (v_app.approval_status = 'pending'
        and coalesce((public.miniapp_config()
                      ->>'approval_required')::boolean, false))
    or public.miniapp_rollout_bucket(v_me, 'app:' || v_app.id::text)
         >= v_app.rollout_percent
    or not public.miniapp_enabled_for(v_me);
  app_id := v_app.id; bot_id := v_app.bot_id;
  short_name := v_app.short_name; title := v_app.title;
  description := v_app.description;
  url := case when v_inactive then '' else v_app.url end;
  inactive := v_inactive;
  request_write_access := false;
  return next;
end $$;

create or replace function public.flash_miniapp_bot_info(
  p_bot uuid default null)
returns table(has_main_app boolean, app_settings jsonb)
language sql stable security definer
set search_path to 'public'
as $$
  select exists (select 1 from public.bot_apps
                  where bot_id = p_bot and is_main and is_enabled
                    and approval_status <> 'closed'),
         null::jsonb;
$$;

create or replace function public.flash_miniapp_prolong(
  p_query_id bigint default 0)
returns table(ok boolean)
language plpgsql stable security definer
set search_path to 'public'
as $$
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  ok := true; return next;
end $$;

create or replace function public.flash_miniapp_send_data(
  p_bot uuid default null, p_button_text text default '',
  p_data text default '', p_random_id bigint default 0)
returns table(ok boolean, message_id bigint)
language plpgsql security definer
set search_path to 'public'
as $$
declare v jsonb;
begin
  v := public.miniapp_send_data(p_bot, p_data,
                                coalesce(p_button_text, ''));
  ok := true;
  message_id := coalesce((v->>'update_id')::bigint, 0);
  return next;
end $$;

create or replace function public.flash_miniapp_can_send(
  p_bot uuid default null)
returns table(allowed boolean)
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid();
begin
  if v_me is null then raise exception 'auth_required'; end if;
  allowed := exists (select 1 from public.bot_write_access w
                      where w.user_id = v_me and w.bot_id = p_bot
                        and w.allowed)
    or exists (select 1 from public.chats
                where bot_id = p_bot and type = 'direct'
                  and owner_id = v_me);
  return next;
end $$;

create or replace function public.flash_miniapp_allow_send(
  p_bot uuid default null)
returns table(allowed boolean)
language plpgsql security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid();
begin
  if v_me is null then raise exception 'auth_required'; end if;
  if not exists (select 1 from public.bots
                  where id = p_bot and is_active
                    and deleted_at is null) then
    raise exception 'bot_not_found';
  end if;
  insert into public.bot_write_access (user_id, bot_id, allowed)
  values (v_me, p_bot, true)
  on conflict (user_id, bot_id) do update
    set allowed = true, updated_at = now();
  allowed := true; return next;
end $$;

create or replace function public.flash_miniapp_custom_method(
  p_bot uuid default null, p_method text default null,
  p_params jsonb default '{}'::jsonb)
returns table(result jsonb)
language plpgsql security definer
set search_path to 'public'
as $$
begin
  -- No custom methods are defined on this server yet; fail honestly
  -- so the original bridge reports the method as unsupported.
  raise exception 'custom_method_unsupported';
end $$;

create or replace function public.flash_miniapp_requested_button(
  p_bot uuid default null, p_webapp_req_id text default null)
returns table("text" text, url text)
language plpgsql security definer
set search_path to 'public'
as $$
begin
  raise exception 'webapp_req_id_invalid';
end $$;

create or replace function public.flash_miniapp_set_menu_button(
  p_bot uuid default null, p_type text default 'default',
  p_text text default null, p_url text default null)
returns table(ok boolean)
language plpgsql security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid(); v_bot public.bots%rowtype;
        v_menu jsonb;
begin
  if v_me is null then raise exception 'auth_required'; end if;
  select * into v_bot from public.bots
   where id = p_bot and deleted_at is null;
  if v_bot.id is null then raise exception 'bot_not_found'; end if;
  if v_bot.owner_id is distinct from v_me
     and not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  if p_type = 'web_app' then
    if coalesce(p_url, '') not like 'https://%'
       or nullif(trim(coalesce(p_text, '')), '') is null then
      raise exception 'miniapp_url_invalid';
    end if;
    v_menu := jsonb_build_object('type', 'web_app',
                'text', left(trim(p_text), 64), 'url', p_url);
  elsif p_type = 'commands' then
    v_menu := jsonb_build_object('type', 'commands');
  else
    v_menu := jsonb_build_object('type', 'default');
  end if;
  update public.bots set menu_button = v_menu, updated_at = now()
   where id = p_bot;
  ok := true; return next;
end $$;

-- Invoice slug = miniapp_invoices.id (Bot API createInvoiceLink
-- returns flashx://miniapp-invoice/<uuid>; openInvoice takes <uuid>).
create or replace function public.flash_miniapp_invoice_form(
  p_slug text default null)
returns table(status text, invoice_id uuid, bot_id bigint,
              title text, description text, currency text,
              prices jsonb, subscription_period integer)
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v_slug text := regexp_replace(coalesce(p_slug, ''),
          '^flashx://miniapp-invoice/', '');
        v_inv jsonb; v_bot_numeric bigint;
begin
  if v_slug !~ '^[0-9a-fA-F-]{36}$' then
    raise exception 'invoice_unavailable';
  end if;
  v_inv := public.miniapp_invoice_get(v_slug::uuid);
  if v_inv->>'status' <> 'pending' then
    raise exception 'invoice_unavailable';
  end if;
  select numeric_id into v_bot_numeric from public.bots
   where id = (v_inv->>'bot_id')::uuid;
  status := 'ok';
  invoice_id := (v_inv->>'id')::uuid;
  bot_id := coalesce(v_bot_numeric, 0);
  title := v_inv->>'title';
  description := v_inv->>'description';
  currency := v_inv->>'currency';
  prices := jsonb_build_array(jsonb_build_object(
    'label', coalesce(nullif(v_inv->>'title', ''), 'Mini app'),
    'amount', (v_inv->>'amount')::bigint));
  subscription_period := 0;
  return next;
end $$;

create or replace function public.flash_miniapp_invoice_pay(
  p_slug text default null, p_idempotency_key text default null)
returns table(status text)
language plpgsql security definer
set search_path to 'public'
as $$
declare v_slug text := regexp_replace(coalesce(p_slug, ''),
          '^flashx://miniapp-invoice/', '');
        v jsonb;
begin
  if v_slug !~ '^[0-9a-fA-F-]{36}$' then
    raise exception 'invoice_unavailable';
  end if;
  v := public.miniapp_invoice_pay(v_slug::uuid, p_idempotency_key);
  status := v->>'status';
  return next;
end $$;

revoke all on function public.miniapp_url_encode(text)
  from public, anon, authenticated;
revoke all on function public.miniapp_demo_test_payment(uuid,text,bigint,text)
  from public, anon, authenticated;
grant execute on function
  public.miniapp_demo_test_payment(uuid,text,bigint,text)
  to service_role;
revoke all on function public.admin_set_bot_app_main(uuid,boolean)
  from public, anon;
revoke all on function public.flash_miniapp_open(
  text,uuid,uuid,text,text,text,text,text,boolean,text,uuid,bigint,
  boolean,boolean,boolean) from public, anon;
revoke all on function public.flash_miniapp_get_app(uuid,text,uuid)
  from public, anon;
revoke all on function public.flash_miniapp_bot_info(uuid)
  from public, anon;
revoke all on function public.flash_miniapp_prolong(bigint)
  from public, anon;
revoke all on function public.flash_miniapp_send_data(uuid,text,text,bigint)
  from public, anon;
revoke all on function public.flash_miniapp_can_send(uuid)
  from public, anon;
revoke all on function public.flash_miniapp_allow_send(uuid)
  from public, anon;
revoke all on function public.flash_miniapp_custom_method(uuid,text,jsonb)
  from public, anon;
revoke all on function public.flash_miniapp_requested_button(uuid,text)
  from public, anon;
revoke all on function
  public.flash_miniapp_set_menu_button(uuid,text,text,text)
  from public, anon;
revoke all on function public.flash_miniapp_invoice_form(text)
  from public, anon;
revoke all on function public.flash_miniapp_invoice_pay(text,text)
  from public, anon;
grant execute on function
  public.admin_set_bot_app_main(uuid,boolean),
  public.flash_miniapp_open(
    text,uuid,uuid,text,text,text,text,text,boolean,text,uuid,bigint,
    boolean,boolean,boolean),
  public.flash_miniapp_get_app(uuid,text,uuid),
  public.flash_miniapp_bot_info(uuid),
  public.flash_miniapp_prolong(bigint),
  public.flash_miniapp_send_data(uuid,text,text,bigint),
  public.flash_miniapp_can_send(uuid),
  public.flash_miniapp_allow_send(uuid),
  public.flash_miniapp_custom_method(uuid,text,jsonb),
  public.flash_miniapp_requested_button(uuid,text),
  public.flash_miniapp_set_menu_button(uuid,text,text,text),
  public.flash_miniapp_invoice_form(text),
  public.flash_miniapp_invoice_pay(text,text)
  to authenticated;

commit;

-- =====================================================================
-- ROLLBACK SIMULATION NOTES (do not run as part of this migration)
-- The migration is additive; rolling back never needs data deletion:
--   1. Instant kill switch, no schema change:
--        update public.app_config
--           set value = value || '{"enabled":false}'::jsonb
--         where key = 'miniapp_config';
--      (or set feature_flags.mini_apps is_enabled=false; both reach
--      clients realtime and every RPC raises miniapp_disabled.)
--   2. Simulate the full rollback in a transaction first:
--        begin;
--        drop function if exists public.miniapp_launch(uuid,text,text,text,text,uuid);
--        ... (remaining miniapp_*/admin_* functions above)
--        drop policy if exists bot_apps_public_read on public.bot_apps;
--        alter publication supabase_realtime drop table public.bot_apps;
--        alter publication supabase_realtime drop table public.miniapp_sessions;
--        -- inspect: select count(*) from public.miniapp_sessions;
--        rollback;  -- verify nothing else referenced the objects
--   3. Only with the owner's explicit approval for that exact change
--      would miniapp_sessions / bot_menu_buttons / the added
--      bot_apps columns ever be dropped; the seeded app_limits /
--      app_config / feature_flags rows are harmless to keep.
-- =====================================================================
