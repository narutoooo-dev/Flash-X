-- Flash X block persistence (2026-12-27). Telegram Supabase
-- iupoiaczrjmuuiqawziy only. Root cause: blocks rows persisted,
-- but getFullUser never set UserFull.blocked (flags.0), so after
-- leaving/reopening the chat or app the composer + "Block User"
-- banner returned as if unblocked. Server now reports the state
-- with the profile + peer settings, and enforces it for direct
-- messages, calls and presence. Groups/channels/bots/Saved
-- Messages are untouched (original semantics).

-- 1) Profile read: _blocked_by_me for the original UserFull,
--    presence hidden from a user I blocked, calls off either way.
create or replace function public.flash_profiles_for(p_ids uuid[])
 returns setof jsonb
 language plpgsql
 stable security definer
 set search_path to 'public'
 set plan_cache_mode to 'force_generic_plan'
as $function$
declare r record; v jsonb; v_gifts boolean;
  v_my boolean; v_peer boolean;
  v_blocked_by_me boolean; v_blocked_me boolean;
begin
  if p_ids is null then return; end if;
  for r in select p.* from public.profiles p where p.id = any(p_ids)
  loop
    v_blocked_by_me := auth.uid() is not null and auth.uid() <> r.id
      and exists (select 1 from public.blocks b
                   where b.blocker_id = auth.uid()
                     and b.blocked_id = r.id);
    v_blocked_me := auth.uid() is not null and auth.uid() <> r.id
      and exists (select 1 from public.blocks b
                   where b.blocker_id = r.id
                     and b.blocked_id = auth.uid());
    v := to_jsonb(r) - 'phone_hash' - 'recovery_email'
         - 'recovery_email_verified_at' - 'restriction_reason';
    if auth.uid() is distinct from r.id then
      v := v - 'fallback_avatar_url';
    end if;
    if not public.flash_privacy_allows(r.id, 'photo') then
      v := jsonb_set(v, '{avatar_url}',
        case when public.flash_public_photo_enabled()
                  and r.fallback_avatar_url is not null
             then to_jsonb(r.fallback_avatar_url)
             else 'null'::jsonb end);
    end if;
    if auth.uid() is distinct from r.id and (
         not public.flash_privacy_allows(r.id, 'photo')
         or not (coalesce(r.is_premium,false)
                 and (r.premium_until is null or r.premium_until > now())
                 or r.role = 'owner')) then
      v := jsonb_set(v, '{avatar_video_url}', 'null'::jsonb);
    end if;
    if not public.flash_privacy_allows(r.id, 'about') then
      v := jsonb_set(v, '{bio}', '""'::jsonb); end if;
    if not public.flash_privacy_allows(r.id, 'birthday') then
      v := jsonb_set(v, '{birthday}', 'null'::jsonb); end if;
    -- Blocked party sees no presence (original: "last seen a
    -- long time ago"), whatever the last_seen privacy says.
    if v_blocked_me
       or not public.flash_privacy_allows(r.id, 'last_seen') then
      v := jsonb_set(v, '{last_seen_at}', 'null'::jsonb); end if;
    select coalesce((us.privacy ->> 'display_gifts_button')::boolean, true)
      into v_gifts from public.user_settings us where us.user_id = r.id;
    v_my := false; v_peer := false;
    if auth.uid() is not null and auth.uid() <> r.id then
      select coalesce(c.noforwards, false)
               and (c.noforwards_both or c.noforwards_by = auth.uid()),
             coalesce(c.noforwards, false)
               and (c.noforwards_both or c.noforwards_by = r.id)
        into v_my, v_peer
        from public.chats c
       where c.type = 'direct'
         and exists (select 1 from public.chat_members a
                      where a.chat_id = c.id and a.user_id = auth.uid())
         and exists (select 1 from public.chat_members b
                      where b.chat_id = c.id and b.user_id = r.id)
       limit 1;
      v_my := coalesce(v_my, false);
      v_peer := coalesce(v_peer, false);
    end if;
    v := v || jsonb_build_object(
      '_blocked_by_me', v_blocked_by_me,
      '_noforwards_my_enabled', v_my,
      '_noforwards_peer_enabled', v_peer,
      '_contact', auth.uid() is not null and exists (
        select 1 from public.contacts c
         where c.owner_id = auth.uid() and c.contact_id = r.id),
      '_mutual_contact', auth.uid() is not null and exists (
        select 1 from public.contacts c
         where c.owner_id = auth.uid() and c.contact_id = r.id)
        and exists (select 1 from public.contacts c2
         where c2.owner_id = r.id and c2.contact_id = auth.uid()),
      '_close_friend', auth.uid() is not null and exists (
        select 1 from public.contacts c
         where c.owner_id = auth.uid() and c.contact_id = r.id
           and c.is_close_friend),
      '_calls_allowed', public.flash_privacy_allows(r.id, 'calls')
        and not v_blocked_by_me and not v_blocked_me,
      '_display_gifts_button', coalesce(v_gifts, true),
      '_common_chats', case when auth.uid() is null or auth.uid() = r.id
        then 0 else (select count(*) from public.chat_members a
          join public.chat_members b on b.chat_id = a.chat_id
          join public.chats ch on ch.id = a.chat_id
         where a.user_id = auth.uid() and b.user_id = r.id
           and ch.type <> 'direct') end);
    v := v || jsonb_build_object('usernames', public.flash_usernames_json(r.id, null, auth.uid() = r.id));
    return next v;
  end loop;
end;
$function$;

-- 2) Peer settings: report blocked so the original Block User
--    banner / add-contact / share-phone bars stay off while
--    blocked (Unblock bar comes from UserFull.blocked).
create or replace function public.flash_peer_phone_settings(p_other uuid)
 returns jsonb
 language plpgsql
 stable security definer
 set search_path to 'public'
as $function$
declare
  v_me uuid := auth.uid();
  v_is_contact boolean;
  v_mutual boolean;
  v_has_my_phone boolean;
  v_my_privacy text;
  v_they_see boolean;
  v_i_see boolean;
  v_disallow boolean;
  v_visible_after_add boolean;
  v_need_exception boolean;
  v_blocked boolean;
begin
  if v_me is null or p_other is null or p_other = v_me then
    return jsonb_build_object(
      'blocked', false,
      'is_contact', false, 'mutual_contact', false,
      'has_my_phone', false, 'my_phone_privacy', 'contacts',
      'they_can_see_my_phone', false, 'i_can_see_their_phone', false,
      'need_contacts_exception', false, 'share_contact', false,
      'add_contact', false);
  end if;
  v_blocked := exists (select 1 from public.blocks b
                        where b.blocker_id = v_me
                          and b.blocked_id = p_other)
    or exists (select 1 from public.bot_blocks bb
                where bb.user_id = v_me and bb.bot_id = p_other);
  if not exists (select 1 from public.profiles p
                  where p.id = p_other and p.deleted_at is null) then
    return jsonb_build_object(
      'blocked', v_blocked,
      'is_contact', false, 'mutual_contact', false,
      'has_my_phone', false, 'my_phone_privacy', 'contacts',
      'they_can_see_my_phone', false, 'i_can_see_their_phone', false,
      'need_contacts_exception', false, 'share_contact', false,
      'add_contact', false);
  end if;

  v_is_contact := exists (select 1 from public.contacts c
                           where c.owner_id = v_me
                             and c.contact_id = p_other);
  v_mutual := v_is_contact and exists (
    select 1 from public.contacts c
     where c.owner_id = p_other and c.contact_id = v_me);
  v_has_my_phone :=
    exists (select 1 from public.profile_private pp
             where pp.user_id = v_me and pp.phone_e164 is not null)
    or exists (select 1 from public.phone_identities pi
                where pi.user_id = v_me);
  v_my_privacy := public.flash_phone_setting(v_me, 'phone');
  v_they_see := v_has_my_phone
    and public.flash_phone_visible_to(v_me, p_other);
  v_i_see := public.flash_phone_visible_to(p_other, v_me);
  v_disallow := public.flash_privacy_exception(
    v_me, 'phone', p_other, 'disallow');

  v_visible_after_add := v_they_see
    or (not v_disallow and v_my_privacy in ('everyone', 'contacts'));
  v_need_exception := v_has_my_phone and not v_visible_after_add;

  return jsonb_build_object(
    'blocked', v_blocked,
    'is_contact', v_is_contact,
    'mutual_contact', v_mutual,
    'has_my_phone', v_has_my_phone,
    'my_phone_privacy', v_my_privacy,
    'they_can_see_my_phone', v_they_see,
    'i_can_see_their_phone', v_i_see,
    'need_contacts_exception', v_need_exception and not v_blocked,
    'share_contact', v_is_contact and v_has_my_phone
                     and not v_they_see and not v_blocked,
    'add_contact', not v_is_contact and not v_blocked);
end $function$;

-- 3) Calls: a block either way refuses the call request.
create or replace function public.flash_guard_call_privacy()
 returns trigger
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
begin
  if new.to_user_id is not null and new.from_user_id is not null
     and new.from_user_id <> new.to_user_id
     and coalesce(new.kind,'') = 'request'
     and (exists (select 1 from public.blocks b
                   where (b.blocker_id = new.to_user_id
                          and b.blocked_id = new.from_user_id)
                      or (b.blocker_id = new.from_user_id
                          and b.blocked_id = new.to_user_id))
          or not public.flash_privacy_allows(new.to_user_id, 'calls')) then
    raise exception 'USER_PRIVACY_RESTRICTED';
  end if;
  return new;
end $function$;

-- 4) Direct messages: neither side can send while a block row
--    exists either way. Groups/channels/monoforum/Saved
--    Messages (self) and bot replies (sender_bot_id) untouched.
create or replace function public.flash_guard_blocked_direct()
 returns trigger
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
declare v_type text; v_other uuid;
begin
  if new.sender_id is null or new.sender_bot_id is not null then
    return new;
  end if;
  select c.type into v_type from public.chats c where c.id = new.chat_id;
  if v_type is distinct from 'direct' then
    return new;
  end if;
  select m.user_id into v_other
    from public.chat_members m
   where m.chat_id = new.chat_id and m.user_id <> new.sender_id
   limit 1;
  if v_other is null or v_other = new.sender_id then
    return new;
  end if;
  if exists (select 1 from public.blocks b
              where (b.blocker_id = new.sender_id
                     and b.blocked_id = v_other)
                 or (b.blocker_id = v_other
                     and b.blocked_id = new.sender_id)) then
    raise exception 'USER_BLOCKED';
  end if;
  return new;
end $function$;

drop trigger if exists flash_guard_blocked_direct_trg
  on public.messages;
create trigger flash_guard_blocked_direct_trg
  before insert on public.messages
  for each row execute function public.flash_guard_blocked_direct();

-- 5) Realtime DELETE must carry bot_id so the client can flip
--    the cached UserFull on unblock from another device.
alter table public.bot_blocks replica identity full;
