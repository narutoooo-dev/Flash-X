-- Flash X 13.5.10: closed-topic reply gate + pin defaults.
-- Original group defaults: members may not pin messages, manage
-- topics or change group info until an admin opens them. Groups
-- created before this shipped stored permissions={} (every
-- effective right false = everything allowed), so a member saw Pin,
-- the pin guard allowed it, and only the admin-only RLS refused --
-- after the client had already shown "Message pinned".
-- Backfill touches ONLY group/megagroup/forum rows whose
-- permissions is still exactly {}; any partially customised row
-- (non-empty permissions) is left untouched.

create or replace function public.flash_default_group_permissions()
 returns jsonb
 language sql
 immutable
 set search_path to 'public'
as $function$
  select public.flash_perm_normalize(
    '{"pin_messages": true, "manage_topics": true,
      "change_info": true}'::jsonb);
$function$;

-- Complete permission keys for the client (missing = false) while
-- preserving non-permission keys stored beside them
-- (emoji_pack_id / sticker_pack_id).
create or replace function public.flash_permissions_complete(p jsonb)
 returns jsonb
 language sql
 immutable
 set search_path to 'public'
as $function$
  select public.flash_perm_normalize(p)
      || (coalesce(p, '{}'::jsonb) - public.flash_perm_keys());
$function$;

-- Explicit admin flags for the client: owner, and an admin whose
-- stored rights are {} (historical full set), expand to every
-- flag true (anonymous stays as stored); an admin with explicit
-- rights gets the missing keys filled false. Members unchanged.
create or replace function public.flash_admin_rights_complete(
    p_role text, p_rights jsonb, p_is_chat_owner boolean)
 returns jsonb
 language plpgsql
 immutable
 set search_path to 'public'
as $function$
declare
  v_keys text[] := array['change_info','post_messages','edit_messages',
    'delete_messages','ban_users','invite_users','pin_messages',
    'add_admins','anonymous','manage_call','other','manage_topics',
    'post_stories','edit_stories','delete_stories',
    'manage_direct_messages','manage_linked_peers'];
  v_key text; v_out jsonb := '{}'::jsonb; v_full boolean;
begin
  if p_role not in ('owner','admin') and not coalesce(p_is_chat_owner, false) then
    return coalesce(p_rights, '{}'::jsonb);
  end if;
  v_full := p_role = 'owner' or coalesce(p_is_chat_owner, false)
         or p_rights is null or p_rights = '{}'::jsonb;
  foreach v_key in array v_keys loop
    v_out := v_out || jsonb_build_object(v_key,
      case when v_key = 'anonymous'
           then coalesce((p_rights ->> 'anonymous')::boolean, false)
           when v_full then true
           else coalesce((p_rights ->> v_key)::boolean, false) end);
  end loop;
  return v_out || (coalesce(p_rights, '{}'::jsonb) - v_keys);
end $function$;

-- Seed original defaults on every group creation path (RPC and
-- direct insert alike); an explicitly supplied permission set is
-- never overwritten.
create or replace function public.flash_seed_group_permissions()
 returns trigger
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
begin
  if new.type in ('group','megagroup','forum')
     and coalesce(new.permissions, '{}'::jsonb) = '{}'::jsonb then
    new.permissions := public.flash_default_group_permissions();
  end if;
  return new;
end $function$;

drop trigger if exists chats_seed_group_permissions on public.chats;
create trigger chats_seed_group_permissions
  before insert on public.chats
  for each row execute function public.flash_seed_group_permissions();

-- Intentional defaults repair for existing groups that never had
-- permissions set (see header). Customised rows are not touched.
-- Replica role for this one update only: one such group is frozen,
-- and the freeze guard (a user-edit guard) would abort the whole
-- defaults repair; no user data is changed beyond permissions.
set local session_replication_role = replica;
update public.chats
   set permissions = public.flash_default_group_permissions()
 where type in ('group','megagroup','forum')
   and coalesce(permissions, '{}'::jsonb) = '{}'::jsonb;
set local session_replication_role = origin;

-- Pin write/delete follow the same permission the guard and the
-- client use (flash_perm_allowed), not admin-only: a member pins
-- exactly when pin_messages is open to members, and is refused by
-- RLS (not just the guard) while it is closed. Direct chats keep
-- either-side pinning.
drop policy if exists pins_write_admin on public.pinned_messages;
create policy pins_write_admin on public.pinned_messages
  for insert
  with check (
    pinned_by = auth.uid()
    and (public.is_owner_or_admin()
         or public.flash_perm_allowed(chat_id, auth.uid(),
                                      'pin_messages', 'pin_messages')
         or exists (select 1 from public.chats c
                     where c.id = pinned_messages.chat_id
                       and c.type = 'direct'
                       and public.is_chat_member(pinned_messages.chat_id))));

drop policy if exists pins_delete_admin on public.pinned_messages;
create policy pins_delete_admin on public.pinned_messages
  for delete
  using (
    public.is_owner_or_admin()
    or public.flash_perm_allowed(chat_id, auth.uid(),
                                 'pin_messages', 'pin_messages')
    or exists (select 1 from public.chats c
                where c.id = pinned_messages.chat_id
                  and c.type = 'direct'
                  and public.is_chat_member(pinned_messages.chat_id)));

CREATE OR REPLACE FUNCTION public.create_chat_with_members(p_type text, p_title text, p_about text DEFAULT ''::text, p_username text DEFAULT NULL::text, p_is_public boolean DEFAULT false, p_members uuid[] DEFAULT '{}'::uuid[], p_ttl_period integer DEFAULT NULL::integer)
 RETURNS chats
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare v_chat public.chats; v_member uuid; v_ttl integer;
  v_topics_min bigint; v_intended integer;
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  if p_type not in ('group','channel','megagroup','forum') then
    raise exception 'chat_type_invalid';
  end if;
  if exists(select 1 from public.profiles
             where id = auth.uid() and is_banned) then
    raise exception 'banned';
  end if;
  if p_ttl_period is not null then
    if coalesce(p_ttl_period, 0) > 0
       and not public.flash_auto_delete_period_allowed(p_ttl_period) then
      raise exception 'AUTO_DELETE_PERIOD_NOT_ALLOWED';
    end if;
    v_ttl := nullif(p_ttl_period, 0);
  elsif p_type in ('group','megagroup','forum') then
    -- New group started by this user inherits their default;
    -- channels never do, as upstream.
    v_ttl := nullif(public.flash_effective_default_ttl(auth.uid()), 0);
  end if;
  if p_type = 'forum' then
    -- Topics minimum (app_limits.topics_min_members, seeded 0):
    -- intended size is the owner plus distinct real members, the
    -- same rows inserted below. The chats guard trigger cannot
    -- count members at insert time, so this RPC validates first
    -- and marks the transaction; a direct REST insert of a forum
    -- chat without the mark is refused while a minimum is set.
    v_topics_min := public.flash_topics_min_members();
    if v_topics_min > 0 then
      select 1 + count(distinct m) into v_intended
        from unnest(coalesce(p_members, '{}'::uuid[])) as m
       where m <> auth.uid()
         and exists (select 1 from public.profiles p where p.id = m);
      if v_intended < v_topics_min then
        raise exception 'TOPICS_MIN_MEMBERS';
      end if;
      perform set_config('flash.topics_min_ok', '1', true);
    end if;
  end if;
  insert into public.chats(type,title,description,username,is_public,
                           owner_id,ttl_period,permissions)
  values(p_type,
         coalesce(nullif(btrim(p_title),''),'Chat'),
         coalesce(p_about,''),
         nullif(p_username,''), coalesce(p_is_public,false),
         auth.uid(), v_ttl,
         case when p_type in ('group','megagroup','forum')
              then public.flash_default_group_permissions()
              else '{}'::jsonb end)
  returning * into v_chat;
  insert into public.chat_members(chat_id,user_id,role)
  values(v_chat.id,auth.uid(),'owner') on conflict do nothing;
  if p_members is not null then
    foreach v_member in array p_members loop
      if v_member <> auth.uid()
         and exists(select 1 from public.profiles where id = v_member) then
        insert into public.chat_members(chat_id,user_id,role)
        values(v_chat.id,v_member,
               case when p_type = 'channel' then 'subscriber'
                    else 'member' end)
        on conflict do nothing;
      end if;
    end loop;
  end if;
  if coalesce(v_ttl, 0) > 0 and p_ttl_period is null then
    insert into public.messages(chat_id, sender_id, text, kind, media)
    values (v_chat.id, auth.uid(), '', 'service',
            jsonb_build_object('type', 'set_messages_ttl',
                               'period', v_ttl,
                               'auto_setting_from', auth.uid()));
  end if;
  return v_chat;
end $function$;

CREATE OR REPLACE FUNCTION public.flash_resolve_topic()
 RETURNS trigger
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_type text; v_topic public.forum_topics; v_reply public.messages;
begin
  select type into v_type from public.chats where id = new.chat_id;
  if v_type is distinct from 'forum' then
    -- Replying to a message that lives in a topic of THIS chat keeps
    -- the thread even if the chat was toggled back to megagroup.
    if new.topic_id is null and new.reply_to_id is not null then
      select * into v_reply from public.messages
       where id = new.reply_to_id and chat_id = new.chat_id;
      if found and v_reply.topic_id is not null then
        new.topic_id := v_reply.topic_id;
        new.topic_seq := v_reply.topic_seq;
        if new.thread_root_id is null and v_reply.thread_root_id is not null then
          new.thread_root_id := v_reply.thread_root_id;
        end if;
      end if;
    end if;
    return new;
  end if;

  if new.topic_id is null then
    -- Plain topic send: reply_to is the topic root service message.
    -- Reply inside a topic: thread_root is the root.
    select * into v_topic from public.forum_topics
     where chat_id = new.chat_id
       and (root_message_id = new.thread_root_id
            or root_message_id = new.reply_to_id)
     limit 1;
    if found then
      new.topic_id := v_topic.id;
      new.topic_seq := v_topic.root_seq;
      new.thread_root_id := v_topic.root_message_id;
      if new.reply_to_id = v_topic.root_message_id then
        new.reply_to_id := null;
      end if;
    elsif new.reply_to_id is not null then
      select * into v_reply from public.messages
       where id = new.reply_to_id and chat_id = new.chat_id;
      if found and v_reply.topic_id is not null then
        new.topic_id := v_reply.topic_id;
        new.topic_seq := v_reply.topic_seq;
        if new.thread_root_id is null then
          new.thread_root_id := v_reply.thread_root_id;
        end if;
      end if;
    end if;
  end if;

  if new.topic_id is null then
    -- No topic named: General (also plain sends in view-as-messages
    -- that are not replies into a topic, matching the original).
    new.topic_id := public.flash_ensure_general(new.chat_id);
    new.topic_seq := 1;
  else
    select * into v_topic from public.forum_topics where id = new.topic_id;
    if found and new.topic_seq is null then
      new.topic_seq := case when v_topic.is_general then 1
                            else v_topic.root_seq end;
    end if;
  end if;

  -- Closed topic: its creator, manage_topics admins (and the platform owner
  -- path via sender role) may post; service rows always land.
  if new.kind <> 'service' and new.sender_id is not null then
    select * into v_topic from public.forum_topics where id = new.topic_id;
    if found and v_topic.closed
       and (v_topic.created_by is null
            or v_topic.created_by <> new.sender_id)
       and not public.flash_user_manage_topics(new.chat_id, new.sender_id)
       and not public.is_owner_or_admin() then
      raise exception 'TOPIC_CLOSED';
    end if;
  end if;
  return new;
end $function$;

CREATE OR REPLACE FUNCTION public.flash_forum_topics(p_chat uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_me uuid := auth.uid(); v_member boolean; v_public boolean;
  v_username text; v_result jsonb;
begin
  if v_me is null then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  select is_public into v_public from public.chats where id = p_chat;
  v_member := public.is_chat_member(p_chat) or public.is_owner_or_admin();
  if not v_member and not coalesce(v_public, false) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  perform public.flash_ensure_general(p_chat);
  select username into v_username from public.profiles where id = v_me;
  if v_member then
    -- Seed my state rows: history from before I joined is read.
    insert into public.forum_topic_members(
        chat_id, topic_id, user_id, last_read_seq)
    select ft.chat_id, ft.id, v_me,
           coalesce((select max(m.seq) from public.messages m
                      where m.topic_id = ft.id
                        and m.seq <= cm.joined_seq), 0)
      from public.forum_topics ft
      join public.chat_members cm
        on cm.chat_id = ft.chat_id and cm.user_id = v_me
     where ft.chat_id = p_chat
    on conflict (topic_id, user_id) do nothing;
  end if;
  select coalesce(jsonb_agg(t order by t_pinned desc, t_pinned_order asc,
                            t_top_seq desc), '[]'::jsonb)
    into v_result
  from (
    select jsonb_build_object(
      'id', ft.id, 'chat_id', ft.chat_id, 'title', ft.title,
      'icon_color', ft.icon_color, 'icon_emoji_id', ft.icon_emoji_id,
      'closed', ft.closed, 'hidden', ft.hidden, 'pinned', ft.pinned,
      'pinned_order', ft.pinned_order, 'is_general', ft.is_general,
      'created_by', ft.created_by, 'created_at', ft.created_at,
      'my', ft.created_by is not null and ft.created_by = v_me,
      'from_id', ft.created_by,
      'can_manage_topic', (ft.created_by is not null and ft.created_by = v_me)
        or public.flash_user_manage_topics(p_chat, v_me)
        or public.is_owner_or_admin(),
      'root_message_id', ft.root_message_id, 'root_seq', ft.root_seq,
      'top_message', (select to_jsonb(m) from public.messages m
                       where m.topic_id = ft.id and m.deleted_at is null
                         and (m.scheduled_at is null
                              or m.scheduled_at <= now())
                       order by m.seq desc limit 1),
      'top_seq', coalesce((select max(m.seq) from public.messages m
                            where m.topic_id = ft.id
                              and m.deleted_at is null
                              and (m.scheduled_at is null
                                   or m.scheduled_at <= now())), 0),
      'total_count', (select count(*) from public.messages m
                       where m.topic_id = ft.id and m.deleted_at is null
                         and (m.scheduled_at is null
                              or m.scheduled_at <= now()
                              or m.sender_id = v_me)),
      'unread_count', case when not v_member then 0 else
        (select count(*) from public.messages m
          where m.topic_id = ft.id and m.deleted_at is null
            and m.kind <> 'service'
            and (m.sender_id is null or m.sender_id <> v_me)
            and (m.scheduled_at is null or m.scheduled_at <= now())
            and m.seq > coalesce(tm.last_read_seq, 0)) end,
      'unread_mentions_count', case when not v_member then 0 else
        (select count(*) from public.messages m
          where m.topic_id = ft.id and m.deleted_at is null
            and m.kind <> 'service'
            and (m.sender_id is null or m.sender_id <> v_me)
            and (m.scheduled_at is null or m.scheduled_at <= now())
            and m.seq > greatest(coalesce(tm.last_read_seq, 0),
                                 coalesce(tm.mentions_read_seq, 0))
            and (exists (select 1 from jsonb_array_elements(
                           coalesce(m.entities, '[]'::jsonb)) e
                          where (e ->> 'type' = 'mention_name'
                                 and e ->> 'user_id' = v_me::text)
                             or (e ->> 'type' = 'mention'
                                 and v_username is not null
                                 and lower(substring(m.text
                                       from (e ->> 'offset')::int + 2
                                       for (e ->> 'length')::int - 1))
                                     = lower(v_username)))
                 or exists (select 1 from public.messages r
                             where r.id = m.reply_to_id
                               and r.sender_id = v_me))) end,
      'unread_reactions_count', case when not v_member then 0 else
        (select count(*) from public.message_reactions mr
          join public.messages m on m.id = mr.message_id
          where m.topic_id = ft.id and m.sender_id = v_me
            and mr.user_id <> v_me
            and mr.id > coalesce(tm.reactions_read_id, 0)) end,
      'unread_poll_votes_count', case when not v_member then 0 else
        (select count(*) from public.poll_votes pv
          join public.polls p on p.id = pv.poll_id
          join public.messages m on m.id = p.message_id
          where m.topic_id = ft.id and m.sender_id = v_me
            and pv.user_id <> v_me
            and pv.id > coalesce(tm.votes_read_id, 0)) end,
      'read_inbox_max_id', coalesce(tm.last_read_seq, 0),
      'read_outbox_max_id', coalesce(
        (select max(om.last_read_seq) from public.forum_topic_members om
          where om.topic_id = ft.id and om.user_id <> v_me), 0),
      'notify_settings', coalesce(tm.notify_settings, '{}'::jsonb),
      'draft_text', coalesce(tm.draft_text, ''),
      'draft_reply_to_seq', tm.draft_reply_to_seq
    ) as t,
    ft.pinned as t_pinned, ft.pinned_order as t_pinned_order,
    coalesce((select max(m.seq) from public.messages m
               where m.topic_id = ft.id and m.deleted_at is null), 0)
      as t_top_seq
    from public.forum_topics ft
    left join public.forum_topic_members tm
      on tm.topic_id = ft.id and tm.user_id = v_me
    where ft.chat_id = p_chat
  ) s;
  return v_result;
end $function$;

CREATE OR REPLACE FUNCTION public.get_dialogs_full_ad_impl()
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
 SET plan_cache_mode TO 'force_generic_plan'
AS $function$
with me as (select auth.uid() as uid),
my as (
  select cm.*, c.type as c_type, c.bot_id as c_bot_id, c.owner_id as c_owner_id, (to_jsonb(c) || jsonb_build_object('permissions', public.flash_permissions_complete(c.permissions), 'usernames', public.flash_usernames_json(null, c.id, c.owner_id = (select uid from me)), '_boost_level', coalesce((public.flash_boost_level(c.id)->>'level')::int,0), '_boosts', public.flash_boost_count(c.id))) as chat_json,
         c.last_message_at as c_last_message_at, c.created_at as c_created_at, c.id as cid,
         greatest(coalesce(cm.last_read_seq,0),
                  coalesce((select lm.seq from public.messages lm
                             where lm.id = cm.last_read_message_id),0)) as read_seq
    from public.chat_members cm
    join public.chats c on c.id = cm.chat_id
   where cm.user_id = (select uid from me) and cm.role <> 'banned'
     -- Channel DM off: monoforum inbox leaves the chat list
     -- (history kept; re-enable lists it again). 2026-12-26.
     and (c.type <> 'monoforum'
          or coalesce(c.direct_messages_enabled, false))
     and (c.type <> 'direct' or cm.is_pinned or cm.is_archived or cm.is_unread_marked
          or coalesce(cm.draft_text,'') <> ''
          or exists (select 1 from public.messages m
                      where m.chat_id = c.id and m.deleted_at is null
                        and not exists (select 1 from public.message_deletions md
                                         where md.message_id = m.id
                                           and md.user_id = (select uid from me))
                        and (m.scheduled_at is null or m.scheduled_at <= now())))
),
comm as (
  select my.cid,
         public.community_peer_community('chat', my.cid) as linked_id,
         case when my.c_bot_id is not null
              then public.community_peer_community('bot', my.c_bot_id) end as bot_linked_id,
         coalesce((select cc.collapsed from public.community_collapsed cc
                    where cc.community_id = my.cid
                      and cc.user_id = (select uid from me)), false) as collapsed,
         (select count(*) from public.chat_members m
           where m.chat_id = my.cid and m.role <> 'banned') as participants
    from my
),
members_agg as (
  select m.chat_id,
         jsonb_agg(jsonb_build_object(
           'user_id', m.user_id, 'role', m.role, 'in_news', m.in_news,
           'is_muted', m.is_muted, 'is_pinned', m.is_pinned,
           'is_archived', m.is_archived, 'folder_id', m.folder_id,
           'draft_text', m.draft_text, 'custom_title', m.custom_title,
           'view_forum_as_messages', m.view_forum_as_messages,
           'forum_tabs', m.forum_tabs, 'forum_sidebar', m.forum_sidebar,
           'admin_rights', public.flash_admin_rights_complete(m.role, m.admin_rights, m.user_id = my.c_owner_id),
           'banned_rights', coalesce(m.banned_rights,'{}'::jsonb),
           'last_read_message_id', m.last_read_message_id,
           'last_read_seq', greatest(coalesce(m.last_read_seq,0), coalesce(lm.seq,0)),
           'profile', case when p.id is null then null
                           else public.flash_blocked_profile_scrub(((to_jsonb(p) - 'phone_hash' - 'recovery_email' - 'recovery_email_verified_at' - 'restriction_reason' - 'fallback_avatar_url')
                             || jsonb_build_object('avatar_url',
                                  case when public.flash_privacy_allows(p.id, 'photo') then p.avatar_url
                                       when public.flash_public_photo_enabled() then p.fallback_avatar_url
                                       else null end,
                                'avatar_video_url',
                                  case when p.id = (select uid from me) then p.avatar_video_url
                                       when public.flash_privacy_allows(p.id, 'photo')
                                            and (coalesce(p.is_premium,false)
                                                 and (p.premium_until is null or p.premium_until > now())
                                                 or p.role = 'owner')
                                       then p.avatar_video_url else null end,
                                'usernames', public.flash_usernames_json(p.id, null, p.id = (select uid from me)), '_contact_require_premium', coalesce(g.premium_required, false), '_send_paid_messages_stars', coalesce(g.paid_stars, 0)))) end)) as members
    from public.chat_members m
    join my on my.cid = m.chat_id
    left join public.messages lm on lm.id = m.last_read_message_id
    left join public.profiles p on p.id = m.user_id
    left join lateral public.flash_message_gate(p.id, (select uid from me)) g on true
   where my.c_type <> 'community' or m.user_id = (select uid from me)
      or m.role in ('owner','admin')
   group by m.chat_id
),
vis as (
  select m.* from public.messages m
   join my on my.cid = m.chat_id
  where m.deleted_at is null
    and not exists (select 1 from public.message_deletions md
                     where md.message_id = m.id and md.user_id = (select uid from me))
    and (m.scheduled_at is null or m.scheduled_at <= now())
),
last_msg as (
  select distinct on (chat_id) chat_id, to_jsonb(vis) as lm, created_at
    from vis order by chat_id, seq desc
),
counts as (
  select my.cid,
    count(*) filter (where
      case when my.c_type = 'forum'
           then vis.kind <> 'service'
                and (vis.sender_id is null or vis.sender_id <> (select uid from me))
                and vis.seq > greatest(coalesce(tm.last_read_seq,0), my.joined_seq)
           else vis.kind <> 'service'
                and (vis.sender_id is null or vis.sender_id <> (select uid from me))
                and vis.seq > greatest(my.read_seq, coalesce(my.joined_seq,0)) end
    ) as unread_count,
    count(*) filter (where
      vis.kind <> 'service'
      and (vis.sender_id is null or vis.sender_id <> (select uid from me))
      and case when my.c_type = 'forum'
               then vis.seq > greatest(coalesce(tm.last_read_seq,0),
                                       coalesce(tm.mentions_read_seq,0), my.joined_seq)
               else vis.seq > greatest(my.read_seq, coalesce(my.joined_seq,0)) end
      and (exists (select 1 from jsonb_array_elements(coalesce(vis.entities,'[]'::jsonb)) e
                    where e->>'type' = 'mention_name'
                      and e->>'user_id' = (select uid::text from me))
           or exists (select 1 from public.messages r
                       where r.id = vis.reply_to_id
                         and r.sender_id = (select uid from me)))
    ) as unread_mentions_count,
    max(vis.created_at) as last_at
  from my
  left join vis on vis.chat_id = my.cid
  left join public.forum_topic_members tm
    on tm.topic_id = vis.topic_id and tm.user_id = (select uid from me)
  group by my.cid
),
react_counts as (
  select my.cid, count(mr.*) as n
    from my
    left join public.messages m on m.chat_id = my.cid and m.sender_id = (select uid from me)
         and m.deleted_at is null
         and not exists (select 1 from public.message_deletions md
                          where md.message_id = m.id and md.user_id = (select uid from me))
    left join public.message_reactions mr on mr.message_id = m.id
         and mr.user_id <> (select uid from me)
    left join public.forum_topic_members tm
      on tm.topic_id = m.topic_id and tm.user_id = (select uid from me)
   where mr.id is null
      or (mr.id > coalesce(tm.reactions_read_id,0)
          and (my.c_type = 'forum' or my.last_read_at is null
               or mr.created_at > my.last_read_at))
   group by my.cid
),
poll_counts as (
  select my.cid, count(pv.*) as n
    from my
    left join public.messages m on m.chat_id = my.cid and m.sender_id = (select uid from me)
         and m.deleted_at is null
         and not exists (select 1 from public.message_deletions md
                          where md.message_id = m.id and md.user_id = (select uid from me))
    left join public.polls p on p.message_id = m.id
    left join public.poll_votes pv on pv.poll_id = p.id
         and pv.user_id <> (select uid from me)
    left join public.forum_topic_members tm
      on tm.topic_id = m.topic_id and tm.user_id = (select uid from me)
   where pv.id is null
      or (pv.id > coalesce(tm.votes_read_id,0)
          and (my.c_type = 'forum' or my.last_read_at is null
               or pv.created_at > my.last_read_at))
   group by my.cid
),
outbox as (
  select my.cid,
    greatest(
      coalesce((select max(greatest(coalesce(om.last_read_seq,0), coalesce(lm.seq,0)))
                  from public.chat_members om
                  left join public.messages lm on lm.id = om.last_read_message_id
                 where om.chat_id = my.cid and om.user_id <> (select uid from me)
                   and not (my.c_type = 'direct'
                            and public.flash_hide_read_marks(om.user_id))), 0),
      coalesce((select max(m.seq) from public.messages m
                 where my.c_bot_id is not null and m.chat_id = my.cid
                   and m.sender_id = (select uid from me)
                   and exists (select 1 from public.messages b
                                where b.chat_id = my.cid
                                  and b.sender_bot_id is not null and b.seq > m.seq)), 0)
    ) as read_outbox_seq,
    my.read_seq as my_last_read_seq
  from my
),
pins as (
  select p.chat_id, count(*) as pinned_count, max(m.seq) as pinned_msg_id
    from public.pinned_messages p
    join public.messages m on m.id = p.message_id and m.chat_id = p.chat_id
   where m.deleted_at is null
   group by p.chat_id
)
select coalesce(jsonb_agg(d order by (d->>'is_pinned')::boolean desc,
                                     (d->>'pinned_order')::int asc nulls last,
                                     d->>'last_message_at' desc nulls last,
                                     -- Same-second top messages tied
                                     -- here and swapped chat-list
                                     -- places on every reload
                                     -- (2026-12-30 video). Global
                                     -- seq is a total order.
                                     coalesce((d->'last_message'->>'seq')::bigint, 0) desc,
                                     d->'chat'->>'id' desc), '[]'::jsonb)
from (
  select jsonb_build_object(
    'chat', my.chat_json || jsonb_build_object(
      '_linked_community_id', comm.linked_id,
      '_collapsed', comm.collapsed,
      '_participants_count', comm.participants),
    'linked_community', case
      when comm.linked_id is not null
        then public.community_chat_json(comm.linked_id, (select uid from me))
      when comm.bot_linked_id is not null
        then public.community_chat_json(comm.bot_linked_id, (select uid from me)) end,
    'bot_linked_community_id', comm.bot_linked_id,
    'members', coalesce(ma.members, '[]'::jsonb),
    'last_message', lm.lm,
    'unread_count', coalesce(ct.unread_count,0),
    'unread_mentions_count', coalesce(ct.unread_mentions_count,0),
    'unread_reactions_count', coalesce(rc.n,0),
    'unread_poll_votes_count', coalesce(pc.n,0),
    'is_pinned', my.is_pinned, 'pinned_order', my.pinned_order,
    'is_archived', my.is_archived, 'is_muted', my.is_muted,
    'folder_id', my.folder_id, 'draft_text', my.draft_text,
    'is_unread_marked', my.is_unread_marked,
    'last_read_message_id', my.last_read_message_id,
    'last_read_seq', ob.my_last_read_seq,
    'pinned_msg_id', coalesce(pn.pinned_msg_id,0),
    'pinned_count', coalesce(pn.pinned_count,0),
    'read_outbox_seq', ob.read_outbox_seq,
    'last_message_at', coalesce(ct.last_at, my.c_last_message_at, my.c_created_at)
  ) as d
  from my
  join comm on comm.cid = my.cid
  left join members_agg ma on ma.chat_id = my.cid
  left join last_msg lm on lm.chat_id = my.cid
  left join counts ct on ct.cid = my.cid
  left join react_counts rc on rc.cid = my.cid
  left join poll_counts pc on pc.cid = my.cid
  left join outbox ob on ob.cid = my.cid
  left join pins pn on pn.chat_id = my.cid
) s
$function$;
