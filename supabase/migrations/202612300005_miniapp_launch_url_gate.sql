-- 202612300005_miniapp_launch_url_gate (PREPARED, NOT APPLIED by audit child B)
-- Flash X mini apps audit 2026-12-30, base flash-server c42d80d.
-- Additive / replace-function only. No DROP, no balance change, no secrets.
--
-- Problem: miniapp_launch(p_source='inline') signs ANY https URL the
-- client supplies for ANY bot, and flash_miniapp_open maps every
-- menu/inline/simple/side_menu launch that carries a URL to 'inline'.
-- A modified client can therefore mint signed initData (user id, name,
-- username, premium, photo) delivered to an arbitrary site, and can
-- launch a menu URL even after Admin closes the app / excludes the
-- user by rollout (the app gate only runs for source app/main).
--
-- Fix: a client-supplied URL is signed only if it is already known to
-- belong to this bot: bot-wide menu button, this user's menu override,
-- an enabled non-closed bot_apps URL of this bot, or a URL on the
-- bot's BotFather /setdomain host. Inline web_app buttons a bot really
-- sent use its own app/menu/domain URLs, so legitimate buttons keep
-- working; arbitrary URLs fail with miniapp_url_invalid.
-- Coordinator: apply as migration 202612300005 after reviewing, then
-- retest menu/inline/simple launch + Admin-closed app + arbitrary URL.

create or replace function public.miniapp_url_allowed_for_bot(
  p_bot uuid, p_user uuid, p_url text)
returns boolean
language plpgsql stable security definer
set search_path to 'public'
as $$
declare
  v_bot public.bots%rowtype;
  v_host text;
begin
  if p_url is null or p_url not like 'https://%' then
    return false;
  end if;
  select * into v_bot from public.bots
   where id = p_bot and is_active and deleted_at is null;
  if v_bot.id is null then return false; end if;

  -- Bot-wide menu button (flat {type,text,url} or canonical shape).
  if p_url = public.miniapp_normalize_menu_button(v_bot.menu_button)
               ->'web_app'->>'url' then
    return true;
  end if;
  -- This user's per-chat menu override.
  if exists (select 1 from public.bot_menu_buttons m
              where m.bot_id = p_bot and m.user_id = p_user
                and p_url = public.miniapp_normalize_menu_button(
                              m.menu_button)->'web_app'->>'url') then
    return true;
  end if;
  -- A registered, enabled, non-closed app of this bot. Pending apps
  -- follow the same approval_required switch as miniapp_launch.
  if exists (select 1 from public.bot_apps a
              where a.bot_id = p_bot and a.url = p_url
                and a.is_enabled
                and a.approval_status <> 'closed'
                and (a.approval_status <> 'pending'
                     or not coalesce(
                          (public.miniapp_config()
                             ->>'approval_required')::boolean, false))
                and public.miniapp_rollout_bucket(
                      p_user, 'app:' || a.id::text)
                    < a.rollout_percent) then
    return true;
  end if;
  -- BotFather /setdomain host (exact host match only).
  v_host := lower(split_part(split_part(p_url, '://', 2), '/', 1));
  v_host := split_part(v_host, ':', 1);
  if nullif(trim(coalesce(v_bot.domain, '')), '') is not null
     and v_host = lower(trim(v_bot.domain)) then
    return true;
  end if;
  return false;
end $$;

revoke all on function public.miniapp_url_allowed_for_bot(uuid,uuid,text)
  from public, anon, authenticated;

-- Gate inside flash_miniapp_open (the only client launch adapter):
-- identical to 202612300002 except the URL allowlist check before
-- delegating to miniapp_launch for URL-carrying kinds.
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
      from public.bot_apps where id = p_app_id
       and bot_id = v_bot;
  end if;
  if v_bot is null then raise exception 'bot_not_found'; end if;
  v_source := case
    when p_kind = 'app' then 'app'
    when p_kind = 'main' then 'main'
    when nullif(trim(coalesce(p_url, '')), '') is not null then 'inline'
    else 'menu' end;
  if v_source = 'inline'
     and not public.miniapp_url_allowed_for_bot(
               v_bot, auth.uid(), trim(p_url)) then
    raise exception 'miniapp_url_invalid';
  end if;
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

-- Admin: approval_required switch.
-- (admin_set_bot_menu_button already exists live from 202612300002;
-- the Admin app still shows the menu button read-only and has no
-- approval_required toggle. This RPC is the missing server half for
-- the toggle, audited; wire Admin rows to both.)
create or replace function public.admin_set_miniapp_approval_required(
  p_required boolean)
returns jsonb
language plpgsql security definer
set search_path to 'public'
as $$
declare v_cfg jsonb;
begin
  if not public.is_owner_or_admin() then
    raise exception 'admin_only';
  end if;
  update public.app_config
     set value = value || jsonb_build_object(
                   'approval_required', coalesce(p_required, false))
   where key = 'miniapp_config'
   returning value into v_cfg;
  if v_cfg is null then raise exception 'miniapp_not_found'; end if;
  perform public.admin_audit('set_miniapp_approval_required',
    'app_config', 'miniapp_config',
    jsonb_build_object('approval_required', coalesce(p_required, false)));
  return v_cfg;
end $$;

revoke all on function
  public.admin_set_miniapp_approval_required(boolean)
  from public, anon;
grant execute on function
  public.admin_set_miniapp_approval_required(boolean)
  to authenticated;
