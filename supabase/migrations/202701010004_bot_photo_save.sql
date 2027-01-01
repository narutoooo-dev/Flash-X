-- A newly saved bot photo_url must win over a stale photo_media:
-- botUser() prefers photo_media, so the old picture kept showing
-- after every save. Clear photo_media when photo is set/removed.
create or replace function public.owner_edit_bot_profile(
  p_bot uuid, p_name text default null, p_about text default null,
  p_description text default null, p_photo_url text default null,
  p_username text default null)
returns jsonb
language plpgsql security definer set search_path to 'public'
as $function$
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
    if char_length(p_about) > 120 then
      raise exception 'about_too_long';
    end if;
    v_changed := v_changed || 'about';
  end if;
  if p_description is not null then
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
    photo_media = case when p_photo_url is null then photo_media
                       else null end,
    username = coalesce(v_username, username),
    updated_at = now()
   where id = p_bot
   returning * into v_bot;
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
end $function$;
