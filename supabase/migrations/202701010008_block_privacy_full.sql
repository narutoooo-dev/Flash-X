-- Flash X block privacy: the blocked party must not receive the blocker's
-- profile surface (photo/video/bio/badges/gifts/story/presence), while the
-- blocker keeps the original profile + Unblock state. Name/username stay as
-- the minimal identity already present in the existing direct chat.
create or replace function public.flash_blocked_profile_scrub(p_profile jsonb)
returns jsonb
language plpgsql
stable
security definer
set search_path to 'public'
as $$
declare
  v_id uuid;
begin
  if p_profile is null or auth.uid() is null then
    return p_profile;
  end if;
  begin
    v_id := (p_profile ->> 'id')::uuid;
  exception when others then
    return p_profile;
  end;
  if v_id is null or v_id = auth.uid() then
    return p_profile;
  end if;
  if not exists (
    select 1 from public.blocks b
     where b.blocker_id = v_id
       and b.blocked_id = auth.uid()
  ) then
    return p_profile;
  end if;

  return (p_profile
    - 'fallback_avatar_url'
    - 'phone_hash'
    - 'recovery_email'
    - 'recovery_email_verified_at'
    - 'restriction_reason')
    || jsonb_build_object(
      '_blocked_me', true,
      '_blocked_by_me', false,
      '_calls_allowed', false,
      '_display_gifts_button', false,
      '_common_chats', 0,
      '_contact_require_premium', false,
      '_send_paid_messages_stars', 0,
      'avatar_url', null,
      'avatar_video_url', null,
      'avatar_video_start_ts', null,
      'bio', '',
      'birthday', null,
      'last_seen_at', null,
      'is_verified', false,
      'is_official', false,
      'is_support', false,
      'is_premium', false,
      'premium_until', null,
      'emoji_status_document_id', null,
      'emoji_status_until', null,
      'background_emoji_id', null,
      'profile_background_emoji_id', null,
      'personal_channel_id', null,
      'business', '{}'::jsonb,
      'collectible_style', '{}'::jsonb,
      'share_theme', null,
      'worn_gift_id', null,
      'anonymous_number', null,
      'usernames', '[]'::jsonb
    );
end;
$$;

revoke all on function public.flash_blocked_profile_scrub(jsonb) from public, anon;
grant execute on function public.flash_blocked_profile_scrub(jsonb) to authenticated;

-- Patch every central profile payload source in place. Each replacement is
-- asserted so a drifted function body fails the migration instead of silently
-- leaving a leak.
do $$
declare
  v_def text;
  v_new text;
begin
  select pg_get_functiondef(p.oid) into v_def
    from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public' and p.proname = 'flash_profiles_for';
  v_new := replace(v_def, 'return next v;',
                   'return next public.flash_blocked_profile_scrub(v);');
  if v_new = v_def then
    raise exception 'flash_profiles_for patch target not found';
  end if;
  execute v_new;

  select pg_get_functiondef(p.oid) into v_def
    from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public' and p.proname = 'get_dialogs_full_ad_impl';
  v_new := replace(
    v_def,
    '''profile'', case when p.id is null then null' || chr(10) ||
    '                           else ((',
    '''profile'', case when p.id is null then null' || chr(10) ||
    '                           else public.flash_blocked_profile_scrub(((');
  if v_new = v_def then
    raise exception 'get_dialogs_full_ad_impl profile patch target not found';
  end if;
  v_def := v_new;
  v_new := replace(
    v_def,
    'p.id = (select uid from me)))) end)) as members',
    'p.id = (select uid from me))))) end)) as members');
  if v_new = v_def then
    raise exception 'get_dialogs_full_ad_impl closing patch target not found';
  end if;
  execute v_new;

  select pg_get_functiondef(p.oid) into v_def
    from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public' and p.proname = 'resolve_username';
  v_new := replace(
    v_def,
    '    return jsonb_build_object(' || chr(10) ||
    '      ''type'', ''user'', ''id'', v_profile.id,',
    '    v_payload := public.flash_blocked_profile_scrub(v_payload);' || chr(10) ||
    '    return jsonb_build_object(' || chr(10) ||
    '      ''type'', ''user'', ''id'', v_profile.id,');
  if v_new = v_def then
    raise exception 'resolve_username scrub patch target not found';
  end if;
  v_def := v_new;
  v_new := replace(
    v_def,
    '      ''usernames'', public.flash_usernames_json(' || chr(10) ||
    '        v_profile.id, null, auth.uid() = v_profile.id),' || chr(10) ||
    '      ''profile'', v_payload || jsonb_build_object(' || chr(10) ||
    '        ''usernames'', public.flash_usernames_json(' || chr(10) ||
    '          v_profile.id, null, auth.uid() = v_profile.id)));',
    '      ''usernames'', case when coalesce((v_payload ->> ''_blocked_me'')::boolean, false)' || chr(10) ||
    '        then ''[]''::jsonb' || chr(10) ||
    '        else public.flash_usernames_json(' || chr(10) ||
    '          v_profile.id, null, auth.uid() = v_profile.id) end,' || chr(10) ||
    '      ''profile'', v_payload);');
  if v_new = v_def then
    raise exception 'resolve_username usernames patch target not found';
  end if;
  execute v_new;
end;
$$;

-- Direct table reads must not bypass the scrub for a blocked viewer. The
-- blocker still reads the blocked party (original Unblock surface), and
-- security-definer dialog/profile RPCs above still return the minimal
-- name/username identity for the existing chat.
drop policy if exists profiles_read on public.profiles;
create policy profiles_read on public.profiles
  for select to authenticated
  using (
    id = auth.uid()
    or is_owner_or_admin()
    or not exists (
      select 1 from public.blocks b
       where b.blocker_id = profiles.id
         and b.blocked_id = auth.uid()
    )
  );

-- Stories: a blocked viewer never reads the blocker's stories, whatever the
-- story privacy audience says.
drop policy if exists stories_read on public.stories;
create policy stories_read on public.stories
  for select to authenticated
  using (
    author_id = auth.uid()
    or is_owner()
    or (
      not exists (
        select 1 from public.blocks b
         where b.blocker_id = stories.author_id
           and b.blocked_id = auth.uid()
      )
      and (
        (
          chat_id is not null
          and can_read_chat(chat_id)
          and ((expires_at > now()) or is_pinned or flash_story_in_visible_album(id))
        )
        or (
          ((expires_at > now()) or is_pinned or flash_story_in_visible_album(id))
          and not (auth.uid() = any (privacy_disallow_users))
          and (
            privacy = 'everyone'
            or auth.uid() = any (privacy_allow_users)
            or (privacy = 'contacts' and story_privacy_contact(author_id, false))
            or (privacy = 'close_friends' and story_privacy_contact(author_id, true))
            or (privacy = 'selected' and auth.uid() = any (privacy_allow_users))
          )
        )
      )
    )
  );

-- Presence had two permissive policies; the contacts/shared-chat one defeated
-- the block guard in the other. Guard both.
drop policy if exists user_presence_read on public.user_presence;
create policy user_presence_read on public.user_presence
  for select to authenticated
  using (
    user_id = auth.uid()
    or (
      not exists (
        select 1 from public.blocks b
         where b.blocker_id = user_presence.user_id
           and b.blocked_id = auth.uid()
      )
      and (
        exists (
          select 1 from public.contacts c
           where c.owner_id = auth.uid()
             and c.contact_id = user_presence.user_id
        )
        or exists (
          select 1
            from public.chat_members a
            join public.chat_members b on b.chat_id = a.chat_id
           where a.user_id = auth.uid()
             and b.user_id = user_presence.user_id
        )
        or is_owner_or_admin()
      )
    )
  );
