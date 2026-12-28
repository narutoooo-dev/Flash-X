-- Flash X bio/description editing (2026-12-28)
-- Original screens only; no schema/data change. Aligns server
-- limits/errors with the original edit surfaces and makes empty
-- clear explicit everywhere:
--  * group/channel/community description: 255, null = clear
--    (flash_chat_settings; permissions unchanged: owner/admin
--    change_info, or member allowed by default/exception)
--  * bot about 120 / description 512 (owner_edit_bot_profile,
--    same as BotFather botfather_update_bot; owner-only unchanged)
--  * profile bio null = clear, limit from app_limits bio_chars
--    70 free / 140 Premium (guard_bio_limit)
--  * business intro title 32 / description 70, clear always
--    allowed (flash_save_business_public; Premium gate unchanged)

CREATE OR REPLACE FUNCTION public.flash_chat_settings(p_chat uuid, p_patch jsonb)
 RETURNS chats
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_chat public.chats; v_role text; v_key text;
  v_change_info boolean; v_owner boolean;
  v_allowed text[] := array[
    'title','description','avatar_url','username','is_public','ttl_period',
    'slow_mode_seconds','join_to_send','join_request','history_hidden',
    'signatures','signature_profiles','noforwards','permissions',
    'linked_discussion_chat_id','comments_enabled','reactions_enabled',
    'available_reactions','reactions_limit','paid_reactions_enabled',
    'location','antispam','participants_hidden','translations_disabled',
    'view_forum_as_messages','forum_tabs','forum_sidebar','boosts_unrestrict',
    'color_index','profile_color_index','background_emoji_id',
    'profile_background_emoji_id','emoji_status_document_id',
    'emoji_status_until','collectible_style','chat_theme_emoticon',
    'wallpaper','type'];
begin
  if auth.uid() is null then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  select * into v_chat from public.chats where id = p_chat for update;
  if not found then raise exception 'CHAT_ID_INVALID'; end if;
  v_role := public.flash_chat_role(p_chat);
  v_owner := v_role = 'owner';
  v_change_info := public.flash_admin_right(p_chat, 'change_info');
  if p_patch is null or p_patch = '{}'::jsonb then
    raise exception 'CHAT_ID_INVALID';
  end if;
  for v_key in select jsonb_object_keys(p_patch) loop
    if not (v_key = any(v_allowed)) then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    -- Username / public-private / linked discussion / forum conversion /
    -- boosts are owner-level in the original app.
    if v_key in ('username','is_public','linked_discussion_chat_id',
                 'type','boosts_unrestrict') and not v_owner then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    -- Members allowed by default/exception may change title,
    -- description and photo only; every other key stays admin-only.
    if v_key in ('title','description','avatar_url') then
      if not public.can_change_chat_info(p_chat) then
        raise exception 'CHAT_ADMIN_REQUIRED';
      end if;
    elsif not v_change_info then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  end loop;
  if p_patch ? 'username' and nullif(p_patch ->> 'username','') is not null then
    if (p_patch ->> 'username') !~ '^[a-z][a-z0-9_]{4,31}$' then
      raise exception 'USERNAME_INVALID';
    end if;
    if exists (select 1 from public.profiles
               where lower(username) = lower(p_patch ->> 'username'))
       or exists (select 1 from public.chats
                  where lower(username) = lower(p_patch ->> 'username')
                    and id <> p_chat) then
      raise exception 'USERNAME_OCCUPIED';
    end if;
  end if;
  if p_patch ? 'linked_discussion_chat_id'
     and nullif(p_patch ->> 'linked_discussion_chat_id','') is not null then
    if not exists (select 1 from public.chats
                   where id = (p_patch ->> 'linked_discussion_chat_id')::uuid
                     and type in ('megagroup','forum','group')) then
      raise exception 'LINK_NOT_MODIFIED';
    end if;
    if not public.flash_admin_right(
        (p_patch ->> 'linked_discussion_chat_id')::uuid, 'change_info') then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  end if;
  if p_patch ? 'type' then
    -- Forum toggle only: megagroup <-> forum, never a type escape.
    if not ((v_chat.type = 'megagroup' and p_patch ->> 'type' = 'forum')
         or (v_chat.type = 'forum' and p_patch ->> 'type' = 'megagroup')) then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  end if;
  -- Original ChatEditActivity description limit (255); empty
  -- string is the explicit clear and always allowed.
  if p_patch ? 'description'
     and char_length(coalesce(p_patch ->> 'description', '')) > 255 then
    raise exception 'ABOUT_TOO_LONG';
  end if;
  if p_patch ? 'slow_mode_seconds'
     and (p_patch ->> 'slow_mode_seconds')::int not in
         (0,10,30,60,300,900,3600,21600,43200,86400) then
    raise exception 'SLOWMODE_WAIT_0';
  end if;
  -- permissions patch merges, so sticker/emoji pack keys stored in the
  -- same jsonb survive a default-banned-rights edit and vice versa.
  if p_patch ? 'permissions' then
    p_patch := jsonb_set(p_patch, '{permissions}',
      coalesce(v_chat.permissions, '{}'::jsonb) || (p_patch -> 'permissions'));
  end if;
  -- A public username means public; clearing it means private.
  if p_patch ? 'username' and not (p_patch ? 'is_public') then
    p_patch := p_patch || jsonb_build_object('is_public',
      nullif(p_patch ->> 'username','') is not null);
  end if;
  update public.chats c set
    title = case when p_patch ? 'title' then p_patch ->> 'title' else c.title end,
    description = case when p_patch ? 'description' then coalesce(p_patch ->> 'description', '') else c.description end,
    avatar_url = case when p_patch ? 'avatar_url' then nullif(p_patch ->> 'avatar_url','') else c.avatar_url end,
    username = case when p_patch ? 'username' then nullif(lower(p_patch ->> 'username'),'') else c.username end,
    is_public = case when p_patch ? 'is_public' then (p_patch ->> 'is_public')::boolean else c.is_public end,
    ttl_period = case when p_patch ? 'ttl_period' then (p_patch ->> 'ttl_period')::int else c.ttl_period end,
    slow_mode_seconds = case when p_patch ? 'slow_mode_seconds' then (p_patch ->> 'slow_mode_seconds')::int else c.slow_mode_seconds end,
    join_to_send = case when p_patch ? 'join_to_send' then (p_patch ->> 'join_to_send')::boolean else c.join_to_send end,
    join_request = case when p_patch ? 'join_request' then (p_patch ->> 'join_request')::boolean else c.join_request end,
    history_hidden = case when p_patch ? 'history_hidden' then (p_patch ->> 'history_hidden')::boolean else c.history_hidden end,
    signatures = case when p_patch ? 'signatures' then (p_patch ->> 'signatures')::boolean else c.signatures end,
    signature_profiles = case when p_patch ? 'signature_profiles' then (p_patch ->> 'signature_profiles')::boolean else c.signature_profiles end,
    noforwards = case when p_patch ? 'noforwards' then (p_patch ->> 'noforwards')::boolean else c.noforwards end,
    permissions = case when p_patch ? 'permissions' then p_patch -> 'permissions' else c.permissions end,
    linked_discussion_chat_id = case when p_patch ? 'linked_discussion_chat_id'
      then nullif(p_patch ->> 'linked_discussion_chat_id','')::uuid
      else c.linked_discussion_chat_id end,
    comments_enabled = case when p_patch ? 'comments_enabled' then (p_patch ->> 'comments_enabled')::boolean else c.comments_enabled end,
    reactions_enabled = case when p_patch ? 'reactions_enabled' then (p_patch ->> 'reactions_enabled')::boolean else c.reactions_enabled end,
    available_reactions = case when p_patch ? 'available_reactions' then p_patch -> 'available_reactions' else c.available_reactions end,
    reactions_limit = case when p_patch ? 'reactions_limit' then (p_patch ->> 'reactions_limit')::int else c.reactions_limit end,
    paid_reactions_enabled = case when p_patch ? 'paid_reactions_enabled' then (p_patch ->> 'paid_reactions_enabled')::boolean else c.paid_reactions_enabled end,
    location = case when p_patch ? 'location' then p_patch -> 'location' else c.location end,
    antispam = case when p_patch ? 'antispam' then (p_patch ->> 'antispam')::boolean else c.antispam end,
    participants_hidden = case when p_patch ? 'participants_hidden' then (p_patch ->> 'participants_hidden')::boolean else c.participants_hidden end,
    translations_disabled = case when p_patch ? 'translations_disabled' then (p_patch ->> 'translations_disabled')::boolean else c.translations_disabled end,
    view_forum_as_messages = case when p_patch ? 'view_forum_as_messages' then (p_patch ->> 'view_forum_as_messages')::boolean else c.view_forum_as_messages end,
    forum_tabs = case when p_patch ? 'forum_tabs' then (p_patch ->> 'forum_tabs')::boolean else c.forum_tabs end,
    forum_sidebar = case when p_patch ? 'forum_sidebar' then (p_patch ->> 'forum_sidebar')::boolean else c.forum_sidebar end,
    boosts_unrestrict = case when p_patch ? 'boosts_unrestrict' then (p_patch ->> 'boosts_unrestrict')::int else c.boosts_unrestrict end,
    color_index = case when p_patch ? 'color_index' then nullif(p_patch ->> 'color_index','')::int else c.color_index end,
    profile_color_index = case when p_patch ? 'profile_color_index' then nullif(p_patch ->> 'profile_color_index','')::int else c.profile_color_index end,
    background_emoji_id = case when p_patch ? 'background_emoji_id' then nullif(p_patch ->> 'background_emoji_id','') else c.background_emoji_id end,
    profile_background_emoji_id = case when p_patch ? 'profile_background_emoji_id' then nullif(p_patch ->> 'profile_background_emoji_id','') else c.profile_background_emoji_id end,
    emoji_status_document_id = case when p_patch ? 'emoji_status_document_id' then nullif(p_patch ->> 'emoji_status_document_id','') else c.emoji_status_document_id end,
    emoji_status_until = case when p_patch ? 'emoji_status_until' then nullif(p_patch ->> 'emoji_status_until','')::bigint else c.emoji_status_until end,
    collectible_style = case when p_patch ? 'collectible_style' then p_patch -> 'collectible_style' else c.collectible_style end,
    chat_theme_emoticon = case when p_patch ? 'chat_theme_emoticon' then nullif(p_patch ->> 'chat_theme_emoticon','') else c.chat_theme_emoticon end,
    wallpaper = case when p_patch ? 'wallpaper' then p_patch -> 'wallpaper' else c.wallpaper end,
    type = case when p_patch ? 'type' then p_patch ->> 'type' else c.type end,
    updated_at = now()
  where c.id = p_chat
  returning c.* into v_chat;
  -- Forum on: guarantee the original General topic exists.
  if v_chat.type = 'forum' and not exists (
      select 1 from public.forum_topics
      where chat_id = p_chat and is_general) then
    insert into public.forum_topics(chat_id, title, is_general, created_by)
    values (p_chat, 'General', true, auth.uid());
  end if;
  return v_chat;
end $function$
;

CREATE OR REPLACE FUNCTION public.owner_edit_bot_profile(p_bot uuid, p_name text DEFAULT NULL::text, p_about text DEFAULT NULL::text, p_description text DEFAULT NULL::text, p_photo_url text DEFAULT NULL::text, p_username text DEFAULT NULL::text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_bot public.bots%rowtype;
  v_username text;
  v_changed text[] := '{}';
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  select * into v_bot from public.bots where id = p_bot;
  if not found then raise exception 'bot_not_found'; end if;
  if v_bot.is_system then
    if not public.is_platform_owner() then
      raise exception 'owner_only';
    end if;
  elsif v_bot.owner_id is distinct from auth.uid() then
    raise exception 'owner_only';
  end if;

  if p_name is not null then
    if char_length(trim(p_name)) not between 1 and 128 then
      raise exception 'bad_name';
    end if;
    v_changed := v_changed || 'name';
  end if;
  if p_about is not null then
    if char_length(p_about) > 120 then raise exception 'about_too_long'; end if;
    v_changed := v_changed || 'about';
  end if;
  if p_description is not null then
    -- Original BotFather description limit is 512 (same as
    -- botfather_update_bot); the pencil path allowed 1000.
    if char_length(p_description) > 512 then
      raise exception 'description_too_long';
    end if;
    v_changed := v_changed || 'description';
  end if;
  if p_photo_url is not null then
    if trim(p_photo_url) <> ''
       and trim(p_photo_url) not like 'https://%'
       and (trim(p_photo_url) like '%://%'
            or trim(p_photo_url) like '% %'
            or char_length(trim(p_photo_url)) > 512) then
      raise exception 'bad_config';
    end if;
    v_changed := v_changed || 'photo';
  end if;
  if p_username is not null then
    v_username := lower(trim(both ' @' from p_username));
    -- Original bot rule: usernames end in "bot"; the system bot may
    -- also reclaim its reserved @botfather.
    if not (v_username ~ '^[a-z][a-z0-9_]{3,28}bot$'
            or (v_bot.is_system and v_username = 'botfather')) then
      raise exception 'username_must_end_bot';
    end if;
    if v_username <> lower(v_bot.username) and (
         exists (select 1 from public.bots
                  where lower(username) = v_username and id <> p_bot)
      or exists (select 1 from public.profiles
                  where lower(username) = v_username)
      or exists (select 1 from public.chats
                  where lower(username) = v_username)
      or exists (select 1 from public.premium_usernames
                  where username = v_username)) then
      raise exception 'username_taken';
    end if;
    v_changed := v_changed || 'username';
  end if;

  update public.bots set
    display_name = coalesce(nullif(trim(coalesce(p_name, '')), ''),
                            display_name),
    about_text = coalesce(p_about, about_text),
    description = coalesce(p_description, description),
    photo_url = case when p_photo_url is null then photo_url
                     else nullif(trim(p_photo_url), '') end,
    username = coalesce(v_username, username),
    updated_at = now()
   where id = p_bot
   returning * into v_bot;

  -- Direct-chat titles follow the bot name for every user.
  if p_name is not null then
    update public.chats set title = v_bot.display_name
     where bot_id = p_bot and type = 'direct';
  end if;

  perform public.admin_audit('edit_bot_profile', 'bot', p_bot::text,
    jsonb_build_object('fields', v_changed,
                       'username', v_bot.username,
                       'is_system', v_bot.is_system));
  return (select to_jsonb(b) - 'webhook_secret_hash'
            from public.bots b where id = p_bot);
end $function$
;

CREATE OR REPLACE FUNCTION public.flash_save_business_public(p_key text, p_value jsonb)
 RETURNS boolean
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare v_uid uuid := auth.uid();
begin
  if v_uid is null then raise exception 'AUTH_KEY_UNREGISTERED'; end if;
  if p_key not in ('intro', 'location', 'work_hours') then
    raise exception 'BAD_KEY';
  end if;
  if p_value is not null and not public.flash_is_premium(v_uid) then
    raise exception 'PREMIUM_REQUIRED';
  end if;
  -- Original Business intro limits (config intro title /
  -- description length): title 32, description 70. Clearing
  -- (p_value null) is always allowed, Premium or not.
  if p_key = 'intro' and p_value is not null and (
       char_length(coalesce(p_value ->> 'title', '')) > 32
       or char_length(coalesce(p_value ->> 'description', '')) > 70) then
    raise exception 'ABOUT_TOO_LONG';
  end if;
  update public.profiles
     set business = case when p_value is null
                         then coalesce(business, '{}'::jsonb) - p_key
                         else coalesce(business, '{}'::jsonb)
                              || jsonb_build_object(p_key, p_value) end,
         updated_at = now()
   where id = v_uid;
  if not found then raise exception 'PROFILE_NOT_FOUND'; end if;
  return true;
end $function$;

CREATE OR REPLACE FUNCTION public.guard_bio_limit()
 RETURNS trigger
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
begin
  -- Bio is NOT NULL default ''; an explicit null from any writer
  -- is the clear, never a constraint failure on save.
  new.bio := coalesce(new.bio, '');
  if char_length(new.bio) >
     coalesce(public.limit_for('bio_chars', new.id), 70) then
    raise exception 'bio_too_long';
  end if;
  return new;
end $function$;

-- Grants unchanged in effect (authenticated execute, no anon);
-- restated so a fresh replay cannot widen access.
revoke all on function public.flash_chat_settings(uuid, jsonb) from public, anon;
grant execute on function public.flash_chat_settings(uuid, jsonb) to authenticated;
revoke all on function public.owner_edit_bot_profile(uuid, text, text, text, text, text) from public, anon;
grant execute on function public.owner_edit_bot_profile(uuid, text, text, text, text, text) to authenticated;
revoke all on function public.flash_save_business_public(text, jsonb) from public, anon;
grant execute on function public.flash_save_business_public(text, jsonb) to authenticated;
