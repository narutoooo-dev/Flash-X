-- 202612300003_miniapp_launch_hmac_fix
-- pgcrypto hmac(bytea, bytea, text): the data-check-string must be
-- bytea when the secret is bytea. Corrects 202612300002 live.
begin;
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

commit;
