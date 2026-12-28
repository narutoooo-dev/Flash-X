-- Flash X Saved Messages tags, full original functions (2026-12-28)
-- Client half staged alongside. Server half:
--  1. flash_saved_tags_peer: tag list with counts scoped to one
--     saved dialog (peer), global list includes named count-0
--     tags; emoji variation-selector twins merged (counts and
--     titles), custom emoji tags included.
--  2. flash_saved_tags(): same normalized global list (delegate).
--  3. flash_update_saved_tag: normalized emoji key, title capped
--     at the original 12 chars, Premium/owner naming gate kept.
--  4. flash_saved_search: tag filter (multi-tag AND), text+tag,
--     tag-name search, saved-dialog scope, media filter, paging,
--     REAL total count. Replaces the client fetching every tagged
--     message id into a URL (OR union, no scope, count=page size).
--  5. flash_set_reactions: per-message cap from Admin app_limits
--     (reactions_per_message free/premium) instead of hardcoded
--     1/3, owner counts as Premium (multi-tag for the owner even
--     without is_premium), self-chat distinct cap never below the
--     per-message cap, adding tags in Saved Messages is Premium
--     (original; removing tags always allowed).
-- No schema/data change. saved_reaction_tags is already in the
-- supabase_realtime publication with own-rows RLS; the client now
-- subscribes to it.

CREATE OR REPLACE FUNCTION public.flash_saved_peer_match(
    p_message public.messages, p_peer uuid,
    p_is_self boolean, p_anonymous boolean, p_me uuid)
 RETURNS boolean
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
  select case
    when coalesce(p_is_self, false) then
      -- Own saved dialog: written directly to myself (or forwarded
      -- without author), no forward origin.
      p_message.forward_from_chat_id is null
      and (p_message.media -> 'forward') is null
    when coalesce(p_anonymous, false) then
      -- Forward-privacy anonymous saved dialog (2666000).
      (p_message.media -> 'forward') is not null
      and (p_message.media -> 'forward' ->> 'from_user') is null
      and (p_message.media -> 'forward' ->> 'from_chat') is null
      and p_message.forward_from_chat_id is null
    when p_peer is null then true
    else
      -- Group/channel saved dialog: forwarded from that chat.
      p_message.forward_from_chat_id = p_peer
      -- User saved dialog: forwarded message authored by them...
      or (p_message.media -> 'forward' ->> 'from_user')
           = p_peer::text
      or p_message.sender_id = p_peer
      -- ...or forwarded from my DM with them (incl. my own
      -- messages in that DM, whose author is me).
      or exists (
        select 1
          from public.chat_members cm
          join public.chats c on c.id = cm.chat_id
         where cm.chat_id = p_message.forward_from_chat_id
           and c.type = 'direct'
           and cm.user_id = p_peer
           and (select count(*) from public.chat_members cm2
                 where cm2.chat_id = cm.chat_id) = 2
           and exists (select 1 from public.chat_members cm3
                        where cm3.chat_id = cm.chat_id
                          and cm3.user_id = p_me))
  end
$function$;

CREATE OR REPLACE FUNCTION public.flash_saved_tags_peer(
    p_peer uuid DEFAULT NULL, p_is_self boolean DEFAULT false,
    p_anonymous boolean DEFAULT false)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare v_uid uuid := auth.uid();
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  return coalesce((
    select jsonb_agg(jsonb_build_object(
      'emoji', t.emoji, 'title', t.title, 'count', t.cnt)
      order by t.cnt desc, t.emoji)
    from (
      select replace(r.emoji, U&'\FE0F', '') as emoji,
             max(st.title) as title,
             count(distinct r.message_id)::int as cnt
        from public.message_reactions r
        join public.messages m on m.id = r.message_id
        join public.chats c on c.id = m.chat_id
        left join public.saved_reaction_tags st
          on st.user_id = v_uid
         and replace(st.emoji, U&'\FE0F', '')
             = replace(r.emoji, U&'\FE0F', '')
       where r.user_id = v_uid and r.emoji <> 'paid'
         and c.type = 'direct'
         and exists (select 1 from public.chat_members cm
                      where cm.chat_id = c.id
                        and cm.user_id = v_uid)
         and (select count(*) from public.chat_members cm2
               where cm2.chat_id = c.id) = 1
         and m.deleted_at is null
         and public.flash_saved_peer_match(
               m, p_peer, p_is_self, p_anonymous, v_uid)
       group by replace(r.emoji, U&'\FE0F', '')
      union all
      -- Named tags with no messages yet: global list only
      -- (original; a saved-dialog list shows used tags only).
      select replace(st.emoji, U&'\FE0F', ''), st.title, 0
        from public.saved_reaction_tags st
       where st.user_id = v_uid and st.title is not null
         and p_peer is null
         and not coalesce(p_is_self, false)
         and not coalesce(p_anonymous, false)
         and not exists (
           select 1 from public.message_reactions r
           join public.messages m on m.id = r.message_id
           join public.chats c on c.id = m.chat_id
          where r.user_id = v_uid
            and replace(r.emoji, U&'\FE0F', '')
                = replace(st.emoji, U&'\FE0F', '')
            and c.type = 'direct'
            and (select count(*) from public.chat_members cm2
                  where cm2.chat_id = c.id) = 1
            and m.deleted_at is null)
    ) t
  ), '[]'::jsonb);
end $function$;

CREATE OR REPLACE FUNCTION public.flash_saved_tags()
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
  select public.flash_saved_tags_peer(null, false, false)
$function$;

CREATE OR REPLACE FUNCTION public.flash_update_saved_tag(
    p_emoji text, p_title text)
 RETURNS boolean
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_uid uuid := auth.uid();
  v_premium boolean;
  v_emoji text := replace(coalesce(p_emoji, ''), U&'\FE0F', '');
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  if length(v_emoji) = 0 or length(v_emoji) > 64
     or v_emoji = 'paid' then
    raise exception 'invalid_emoji';
  end if;
  select coalesce(is_premium, false)
         or coalesce(role, '') = 'owner'
    into v_premium from public.profiles where id = v_uid;
  -- Original Telegram: naming a Saved Messages tag is Premium.
  if p_title is not null and length(trim(p_title)) > 0
     and not coalesce(v_premium, false) then
    raise exception 'PREMIUM_REQUIRED';
  end if;
  if p_title is null or length(trim(p_title)) = 0 then
    delete from public.saved_reaction_tags
     where user_id = v_uid
       and replace(emoji, U&'\FE0F', '') = v_emoji;
  else
    -- Original cap: 12 chars.
    insert into public.saved_reaction_tags(user_id, emoji, title)
    values (v_uid, v_emoji, left(trim(p_title), 12))
    on conflict (user_id, emoji)
    do update set title = excluded.title, updated_at = now();
  end if;
  return true;
end $function$;

CREATE OR REPLACE FUNCTION public.flash_saved_search(
    p_chat uuid, p_tags text[] DEFAULT '{}',
    p_query text DEFAULT '', p_saved_peer uuid DEFAULT NULL,
    p_saved_is_self boolean DEFAULT false,
    p_saved_anonymous boolean DEFAULT false,
    p_filter text DEFAULT 'empty', p_offset_id int DEFAULT 0,
    p_add_offset int DEFAULT 0, p_limit int DEFAULT 21,
    p_max_id int DEFAULT 0, p_min_id int DEFAULT 0,
    p_from uuid DEFAULT NULL, p_min_date int DEFAULT 0,
    p_max_date int DEFAULT 0, p_top_msg_id int DEFAULT 0)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_uid uuid := auth.uid();
  v_tags text[];
  v_q text := trim(coalesce(p_query, ''));
  v_limit int := least(greatest(coalesce(p_limit, 21), 1), 100);
  v_newer boolean := coalesce(p_offset_id, 0) > 0
                     and coalesce(p_add_offset, 0) < 0;
  v_total int;
  v_messages jsonb;
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  -- Only my own Saved Messages chat (direct, sole member).
  if not exists (
    select 1 from public.chats c
     where c.id = p_chat and c.type = 'direct'
       and exists (select 1 from public.chat_members cm
                    where cm.chat_id = c.id and cm.user_id = v_uid)
       and (select count(*) from public.chat_members cm2
             where cm2.chat_id = c.id) = 1) then
    raise exception 'CHAT_ID_INVALID';
  end if;
  select coalesce(array_agg(distinct
           replace(t, U&'\FE0F', '')), '{}')
    into v_tags
    from unnest(coalesce(p_tags, '{}'::text[])) t
   where coalesce(t, '') <> '' and t <> 'paid';

  with matched as (
    select m.*
      from public.messages m
     where m.chat_id = p_chat
       and m.deleted_at is null
       and public.flash_saved_peer_match(
             m, p_saved_peer, p_saved_is_self,
             p_saved_anonymous, v_uid)
       -- Multi-tag: message carries EVERY selected tag.
       and (cardinality(v_tags) = 0 or (
         select count(distinct replace(r.emoji, U&'\FE0F', ''))
           from public.message_reactions r
          where r.message_id = m.id and r.user_id = v_uid
            and replace(r.emoji, U&'\FE0F', '') = any (v_tags)
       ) = cardinality(v_tags))
       -- Text search inside the tag filter; a tag NAME also
       -- matches its tagged messages (original search hint).
       and (v_q = ''
         or position(lower(v_q) in lower(coalesce(m.text, ''))) > 0
         or (p_filter in ('music', 'document') and (
              position(lower(v_q) in lower(
                coalesce(m.media ->> 'title', ''))) > 0
              or position(lower(v_q) in lower(
                coalesce(m.media ->> 'performer', ''))) > 0
              or position(lower(v_q) in lower(
                coalesce(m.media ->> 'file_name', ''))) > 0
              or position(lower(v_q) in lower(
                coalesce(m.media ->> 'name', ''))) > 0))
         or exists (
              select 1
                from public.saved_reaction_tags st
                join public.message_reactions r
                  on r.message_id = m.id and r.user_id = v_uid
                 and replace(r.emoji, U&'\FE0F', '')
                     = replace(st.emoji, U&'\FE0F', '')
               where st.user_id = v_uid
                 and st.title is not null
                 and position(lower(v_q)
                       in lower(st.title)) > 0))
       and (case coalesce(p_filter, 'empty')
         when 'empty' then true
         when 'photo' then m.kind = 'photo'
           and coalesce(m.media ->> 'kind', '')
               not in ('sticker', 'custom_emoji', 'gif')
         when 'video' then m.kind = 'video'
         when 'photovideo' then m.kind in ('photo', 'video')
         when 'photovideodoc' then
           m.kind in ('photo', 'video', 'file')
         when 'document' then m.kind = 'file'
           and coalesce(m.media ->> 'kind', '')
               not in ('sticker', 'custom_emoji', 'gif')
         when 'gif' then m.kind = 'gif'
           or m.media ->> 'kind' = 'gif'
           or m.media ->> 'mime' = 'image/gif'
         when 'voice' then m.kind in ('voice', 'video_note')
         when 'roundvideo' then m.kind = 'video_note'
         when 'music' then m.kind = 'audio'
           or m.media ->> 'kind' = 'audio'
           or (m.kind = 'file'
               and coalesce(m.media ->> 'mime', '')
                   like 'audio%')
         when 'geo' then m.kind = 'location'
         when 'contact' then m.kind = 'contact'
         when 'poll' then m.kind = 'poll'
         when 'url' then coalesce(m.text, '') ilike '%http%'
         when 'call' then m.kind = 'call'
         else false
       end)
       and (coalesce(p_from, v_uid) = v_uid
            or m.sender_id = p_from)
       and (coalesce(p_min_date, 0) = 0
            or m.created_at >= to_timestamp(p_min_date))
       and (coalesce(p_max_date, 0) = 0
            or m.created_at <= to_timestamp(p_max_date))
       and (coalesce(p_top_msg_id, 0) = 0
            or m.topic_seq = p_top_msg_id)
       and (coalesce(p_max_id, 0) = 0 or m.seq <= p_max_id)
       and (coalesce(p_min_id, 0) = 0 or m.seq >= p_min_id)
  ), counted as (
    select count(*)::int as total from matched
  ), page as (
    select *
      from matched
     where coalesce(p_offset_id, 0) = 0
        or (v_newer and seq >= p_offset_id)
        or (not v_newer and seq < p_offset_id)
     order by case when v_newer then seq end asc,
              case when not v_newer then seq end desc
     limit v_limit
     offset case when not v_newer
                  and coalesce(p_add_offset, 0) > 0
                 then p_add_offset else 0 end
  )
  select (select total from counted),
         coalesce((select jsonb_agg(to_jsonb(page)
                     order by case when v_newer then seq end asc,
                              case when not v_newer then seq end
                                desc)
                     from page), '[]'::jsonb)
    into v_total, v_messages;

  return jsonb_build_object(
    'count', coalesce(v_total, 0),
    'messages', coalesce(v_messages, '[]'::jsonb));
end $function$;

CREATE OR REPLACE FUNCTION public.flash_set_reactions(
    p_chat uuid, p_message uuid, p_emojis text[],
    p_big boolean DEFAULT false,
    p_big_emoji text DEFAULT NULL::text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_chat public.chats;
  v_limit int;
  v_cap int;
  v_want text[] := '{}';
  v_emoji text;
  v_stored text;
  v_big text;
  v_distinct int;
  v_new_types int;
  v_premium boolean;
  v_self_chat boolean;
begin
  if auth.uid() is null or not public.is_chat_member(p_chat) then
    raise exception 'not_a_member';
  end if;
  if not exists (select 1 from public.messages
                  where id = p_message and chat_id = p_chat) then
    raise exception 'MSG_ID_INVALID';
  end if;
  select * into v_chat from public.chats where id = p_chat;

  foreach v_emoji in array coalesce(p_emojis, '{}'::text[]) loop
    v_stored := public.flash_reaction_validate(p_chat, v_emoji);
    if not (v_stored = any (v_want)) then
      v_want := v_want || v_stored;
    end if;
  end loop;

  -- Owner counts as Premium everywhere (multi-tag, custom emoji
  -- naming); Admin app_limits drives the per-message cap so the
  -- client config and the server never disagree.
  v_premium := public.is_premium_active(auth.uid())
    or exists (select 1 from public.profiles
                where id = auth.uid()
                  and coalesce(role, '') = 'owner');
  select case when v_premium
              then coalesce(premium_value, 3)
              else coalesce(free_value, 1) end
    into v_limit
    from public.app_limits
   where key = 'reactions_per_message';
  v_limit := greatest(1, coalesce(v_limit,
                     case when v_premium then 3 else 1 end));

  v_self_chat := v_chat.type = 'direct'
    and (select count(*) from public.chat_members cm
          where cm.chat_id = p_chat) = 1;
  -- Saved Messages tags are Premium in the original. Removing
  -- tags (empty set) is always allowed, incl. after Premium ends.
  if v_self_chat and not v_premium
     and coalesce(array_length(v_want, 1), 0) > 0 then
    raise exception 'PREMIUM_REQUIRED';
  end if;
  if coalesce(array_length(v_want, 1), 0) > v_limit then
    raise exception 'reaction_limit';
  end if;

  v_cap := case when coalesce(v_chat.reactions_limit, 0)
                     between 1 and 11
                then v_chat.reactions_limit else 11 end;
  if v_self_chat then
    v_cap := greatest(v_cap, v_limit);
  end if;
  select count(distinct emoji) into v_distinct
    from public.message_reactions
   where message_id = p_message and emoji <> 'paid'
     and user_id <> auth.uid();
  select count(*) into v_new_types
    from unnest(v_want) w
   where not exists (select 1 from public.message_reactions mr
                      where mr.message_id = p_message
                        and mr.emoji = w and mr.user_id <> auth.uid());
  if v_distinct + v_new_types > v_cap then
    raise exception 'reaction_limit';
  end if;

  v_big := case when coalesce(p_big, false)
                then replace(coalesce(p_big_emoji, ''), U&'\FE0F', '')
                else null end;
  if v_big = '' then v_big := null; end if;

  delete from public.message_reactions
   where message_id = p_message and user_id = auth.uid()
     and emoji <> 'paid' and not (emoji = any (v_want));
  insert into public.message_reactions(
    chat_id, message_id, user_id, emoji, is_big)
  select p_chat, p_message, auth.uid(), w,
         coalesce(p_big, false)
           and (v_big is null or w = v_big)
    from unnest(v_want) w
  on conflict (message_id, user_id, emoji)
  do update set is_big = excluded.is_big,
                created_at = case
                  when public.message_reactions.is_big
                       is distinct from excluded.is_big
                  then now()
                  else public.message_reactions.created_at end;
  return jsonb_build_object(
    'count', coalesce(array_length(v_want, 1), 0),
    'limit', v_limit, 'cap', v_cap);
end;
$function$;

REVOKE ALL ON FUNCTION public.flash_saved_peer_match(
  public.messages, uuid, boolean, boolean, uuid)
  FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.flash_saved_tags_peer(
  uuid, boolean, boolean) FROM PUBLIC, anon;
REVOKE ALL ON FUNCTION public.flash_saved_search(
  uuid, text[], text, uuid, boolean, boolean, text, int, int,
  int, int, int, uuid, int, int, int) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.flash_saved_peer_match(
  public.messages, uuid, boolean, boolean, uuid)
  TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.flash_saved_tags_peer(
  uuid, boolean, boolean) TO authenticated, service_role;
GRANT EXECUTE ON FUNCTION public.flash_saved_search(
  uuid, text[], text, uuid, boolean, boolean, text, int, int,
  int, int, int, uuid, int, int, int)
  TO authenticated, service_role;
