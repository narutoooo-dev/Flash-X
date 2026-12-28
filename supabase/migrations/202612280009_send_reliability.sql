-- Flash X send reliability (2026-12-28)
-- Rich/new messages delayed or red sometimes; long/rich quote in
-- Saved Messages. Server half (client half staged alongside):
--  1. send_message dedup: ON CONFLICT DO NOTHING + return the
--     existing row. The old DO UPDATE rewrote the row on every
--     retry: UPDATE triggers re-ran (entity completion regex over
--     the whole long text, freeze/noforwards guards could REJECT
--     a retry of an already-stored message -> red bubble for a
--     delivered message), edited_at moved, a realtime UPDATE echo
--     fired, and a late retry could overwrite an edit made since.
--  2. Cross-chat quote: reply/thread targets from another chat are
--     nulled (quote snapshot in media.quote is the original
--     cross-chat shape); the row no longer points into a foreign
--     chat.
--  3. flash_complete_entities: fast path when the text has no
--     '@' and no internal-domain link (most rich/long bodies),
--     and overlap checks against arrays extracted ONCE instead of
--     re-scanning jsonb_array_elements(entities) for every match
--     (O(matches x entities) jsonb work on rich formatting).
--  4. business_auto_reply: exception-isolated, so a malformed
--     greeting/away template cannot fail the sender's insert.
-- No schema/data change; permissions/grants unchanged.

CREATE OR REPLACE FUNCTION public.send_message(p_chat uuid, p_text text DEFAULT ''::text, p_kind text DEFAULT 'text'::text, p_media jsonb DEFAULT '{}'::jsonb, p_reply_to uuid DEFAULT NULL::uuid, p_thread_root uuid DEFAULT NULL::uuid, p_client_msg_id text DEFAULT NULL::text, p_reply_to_story uuid DEFAULT NULL::uuid, p_ttl_seconds integer DEFAULT NULL::integer, p_silent boolean DEFAULT false, p_grouped_id text DEFAULT NULL::text, p_entities jsonb DEFAULT '[]'::jsonb, p_scheduled_at timestamp with time zone DEFAULT NULL::timestamp with time zone, p_forward_from_message uuid DEFAULT NULL::uuid, p_forward_from_chat uuid DEFAULT NULL::uuid, p_before_after boolean DEFAULT false)
 RETURNS messages
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
 SET plan_cache_mode TO 'force_generic_plan'
AS $function$
declare
  v_uid uuid := auth.uid();
  v_type text;
  v_row public.messages;
  v_reply_to uuid := p_reply_to;
  v_thread_root uuid := p_thread_root;
begin
  if v_uid is null then raise exception 'not authenticated'; end if;
  if exists (select 1 from public.profiles where id = v_uid and is_banned) then
    raise exception 'banned';
  end if;
  select type into v_type from public.chats where id = p_chat;
  if v_type is null then raise exception 'chat not found'; end if;
  if not public.is_chat_member(p_chat) then raise exception 'not a member'; end if;
  if v_type = 'channel' and not public.is_chat_admin(p_chat) then
    raise exception 'channel admins only';
  end if;
  if p_reply_to_story is not null and not public.can_view_story(p_reply_to_story) then
    raise exception 'story_not_visible';
  end if;
  if p_media is not null and octet_length(p_media::text) > 2000000 then
    raise exception 'MEDIA_TOO_LARGE';
  end if;
  -- Cross-chat quote/reply: keep only the media.quote snapshot.
  if v_reply_to is not null and not exists (
       select 1 from public.messages
        where id = v_reply_to and chat_id = p_chat) then
    v_reply_to := null;
  end if;
  if v_thread_root is not null and not exists (
       select 1 from public.messages
        where id = v_thread_root and chat_id = p_chat) then
    v_thread_root := null;
  end if;
  insert into public.messages
    (chat_id, sender_id, text, kind, media, entities, reply_to_id,
     thread_root_id, reply_to_story_id, ttl_seconds, silent, grouped_id,
     client_msg_id, scheduled_at, forward_from_message_id,
     forward_from_chat_id, before_after)
  values
    (p_chat, v_uid, coalesce(p_text, ''), coalesce(p_kind, 'text'),
     coalesce(p_media, '{}'::jsonb),
     case when jsonb_typeof(coalesce(p_entities, '[]'::jsonb)) = 'array'
          then p_entities else '[]'::jsonb end,
     v_reply_to, v_thread_root, p_reply_to_story, p_ttl_seconds,
     coalesce(p_silent, false),
     case when coalesce(p_before_after,false) then null else p_grouped_id end,
     p_client_msg_id, p_scheduled_at, p_forward_from_message,
     p_forward_from_chat, coalesce(p_before_after,false))
  on conflict (chat_id, sender_id, client_msg_id)
    where client_msg_id is not null
  do nothing
  returning * into v_row;
  if v_row.id is null and p_client_msg_id is not null then
    -- Idempotent retry of an already-stored send: return the
    -- existing row untouched (no UPDATE triggers, no edited_at
    -- bump, no realtime UPDATE echo, no guard re-rejection).
    select * into v_row from public.messages
     where chat_id = p_chat and sender_id = v_uid
       and client_msg_id = p_client_msg_id;
  end if;
  return v_row;
end $function$;

CREATE OR REPLACE FUNCTION public.flash_complete_entities()
 RETURNS trigger
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_text text := coalesce(new.text, '');
  v_entities jsonb := coalesce(new.entities, '[]'::jsonb);
  v_match text[];
  v_token text;
  v_offset int;
  v_search int;
  v_offsets int[];
  v_lengths int[];
  v_types text[];
  v_i int;
  v_blocked boolean;
begin
  if v_text = '' then
    return new;
  end if;
  if jsonb_typeof(v_entities) <> 'array' then
    v_entities := '[]'::jsonb;
  end if;
  -- Fast path: nothing this trigger can complete. Most rich/long
  -- bodies have no mention and no internal-domain link; scanning
  -- them with two global regexes on every insert (and, before this
  -- migration, on every dedup UPDATE retry) was pure send latency.
  if position('@' in v_text) = 0
     and position('flash.deltadev.me' in lower(v_text)) = 0 then
    new.entities := v_entities;
    return new;
  end if;
  -- Extract existing entity ranges ONCE. The old body ran
  -- jsonb_array_elements(v_entities) inside every match iteration,
  -- re-parsing the whole array each time (rich formatting carries
  -- many entities, and v_entities grows as matches are appended).
  select coalesce(array_agg((e ->> 'offset')::int), '{}'),
         coalesce(array_agg((e ->> 'length')::int), '{}'),
         coalesce(array_agg(e ->> 'type'), '{}')
    into v_offsets, v_lengths, v_types
    from jsonb_array_elements(v_entities) e
   where (e ->> 'offset') ~ '^-?[0-9]+$'
     and (e ->> 'length') ~ '^-?[0-9]+$';

  -- Mentions: @name at a word boundary, 3..32 chars (3-char premium
  -- names included). Offsets are character offsets like TL entities
  -- for BMP text; the client drops/re-adds a mention whose marker
  -- is not at the stored offset (astral chars before it).
  if position('@' in v_text) > 0 then
    v_search := 1;
    for v_match in
      select regexp_matches(v_text,
        '(^|[^A-Za-z0-9_@])(@[A-Za-z][A-Za-z0-9_]{2,31})', 'g')
    loop
      v_token := v_match[2];
      v_offset := position(v_token in substr(v_text, v_search));
      if v_offset = 0 then continue; end if;
      v_offset := v_search + v_offset - 2; -- 0-based offset of '@'
      v_search := v_offset + length(v_token) + 1;
      v_blocked := false;
      for v_i in 1 .. coalesce(array_length(v_offsets, 1), 0) loop
        if v_offsets[v_i] < v_offset + length(v_token)
           and v_offsets[v_i] + v_lengths[v_i] > v_offset
           and v_types[v_i] in ('mention', 'mention_name', 'url',
                                'text_url', 'email', 'phone', 'code',
                                'pre', 'custom_emoji') then
          v_blocked := true; exit;
        end if;
      end loop;
      if v_blocked then continue; end if;
      v_entities := v_entities || jsonb_build_array(jsonb_build_object(
        'type', 'mention', 'offset', v_offset,
        'length', length(v_token)));
      v_offsets := v_offsets || v_offset;
      v_lengths := v_lengths || length(v_token);
      v_types := v_types || 'mention'::text;
    end loop;
  end if;

  -- Internal domain links, schemeless or http/https.
  if position('flash.deltadev.me' in lower(v_text)) > 0 then
    v_search := 1;
    for v_match in
      select regexp_matches(v_text,
        '((https?://)?(www\.)?flash\.deltadev\.me/[A-Za-z0-9_+./?&=%#-]+)',
        'gi')
    loop
      v_token := v_match[1];
      v_offset := position(v_token in substr(v_text, v_search));
      if v_offset = 0 then continue; end if;
      v_offset := v_search + v_offset - 2;
      v_search := v_offset + length(v_token) + 1;
      v_blocked := false;
      for v_i in 1 .. coalesce(array_length(v_offsets, 1), 0) loop
        if v_offsets[v_i] < v_offset + length(v_token)
           and v_offsets[v_i] + v_lengths[v_i] > v_offset
           and v_types[v_i] in ('url', 'text_url', 'code', 'pre') then
          v_blocked := true; exit;
        end if;
      end loop;
      if v_blocked then continue; end if;
      v_entities := v_entities || jsonb_build_array(jsonb_build_object(
        'type', 'url', 'offset', v_offset, 'length', length(v_token)));
      v_offsets := v_offsets || v_offset;
      v_lengths := v_lengths || length(v_token);
      v_types := v_types || 'url'::text;
    end loop;
  end if;

  new.entities := v_entities;
  return new;
end
$function$;

CREATE OR REPLACE FUNCTION public.business_auto_reply()
 RETURNS trigger
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_chat public.chats%rowtype;
  v_owner uuid;
  v_priv jsonb;
  v_kind text;
  v_cfg jsonb;
  v_last_activity timestamptz;
  v_online boolean;
  v_open boolean;
  v_sent boolean;
  v_msg jsonb;
begin
  begin
  if new.kind = 'service' then return new; end if;
  if new.scheduled_at is not null and new.scheduled_at > now() then
    return new;
  end if;
  if new.sender_bot_id is not null then return new; end if;
  select * into v_chat from public.chats where id = new.chat_id;
  if v_chat.type <> 'direct' or v_chat.bot_id is not null then
    return new;
  end if;
  select user_id into v_owner from public.chat_members
   where chat_id = new.chat_id and user_id <> new.sender_id
   limit 1;
  if v_owner is null or v_owner = new.sender_id then return new; end if;

  -- Business is a Premium feature, enforced on the server.
  if not public.flash_is_premium(v_owner) then return new; end if;
  if exists (select 1 from public.profiles
              where id = v_owner
                and (is_banned or coalesce(is_frozen, false))) then
    return new;
  end if;
  if exists (select 1 from public.blocks
              where blocker_id = v_owner
                and blocked_id = new.sender_id) then
    return new;
  end if;

  select business into v_priv from public.user_settings
   where user_id = v_owner;
  if v_priv is null or v_priv = '{}'::jsonb then return new; end if;
  if coalesce(v_priv -> 'paused_peers', '[]'::jsonb)
       @> to_jsonb(new.sender_id::text) then
    return new;
  end if;

  -- Away first (when its schedule is active), greeting otherwise.
  -- A sender excluded from away may still receive the greeting.
  foreach v_kind in array array['away', 'greeting'] loop
    v_cfg := v_priv -> v_kind;
    if v_cfg is null then continue; end if;

    if v_kind = 'away' then
      if v_cfg ->> 'schedule' = 'outside_work_hours' then
        v_open := public.flash_business_is_open(v_owner);
        -- No hours configured: the original screen hides this
        -- schedule, so it must not degrade into "always".
        if v_open is null or v_open then continue; end if;
      elsif v_cfg ->> 'schedule' = 'custom' then
        if extract(epoch from now())::bigint
             not between coalesce((v_cfg ->> 'start_date')::bigint, 0)
                     and coalesce((v_cfg ->> 'end_date')::bigint, 0) then
          continue;
        end if;
      end if;
      if coalesce((v_cfg ->> 'offline_only')::boolean, false) then
        select coalesce(is_online, false)
                 and coalesce(updated_at, '-infinity'::timestamptz)
                       > now() - interval '150 seconds'
          into v_online
          from public.user_presence where user_id = v_owner;
        if coalesce(v_online, false) then continue; end if;
      end if;
    else
      -- Greeting: first message ever, or after the configured
      -- inactivity window with no chat activity at all.
      select max(created_at) into v_last_activity
        from public.messages
       where chat_id = new.chat_id and id <> new.id
         and kind <> 'service' and deleted_at is null;
      if v_last_activity is not null
         and v_last_activity > now() - make_interval(
               days => greatest(coalesce(
                 (v_cfg ->> 'no_activity_days')::int, 7), 0)) then
        continue;
      end if;
    end if;

    if not public.flash_business_recipients_allow(
         v_owner, new.sender_id, new.chat_id, new.id,
         v_cfg -> 'recipients') then
      continue;
    end if;

    -- The configured quick reply must contain something sendable.
    if not exists (
      select 1
        from jsonb_array_elements(
               coalesce(v_priv -> 'quick_replies', '[]'::jsonb)) reply,
             jsonb_array_elements(
               coalesce(reply -> 'messages', '[]'::jsonb)) msg
       where (reply ->> 'id')::int
             = coalesce((v_cfg ->> 'shortcut_id')::int, -1)
         and (coalesce(msg ->> 'text', '') <> ''
              or msg -> 'media' is not null)) then
      continue;
    end if;

    -- Throttle: one auto-reply per kind per chat per hour.
    insert into public.business_auto_reply_log (owner_id, chat_id, kind)
    values (v_owner, new.chat_id, v_kind)
    on conflict (owner_id, chat_id, kind) do update
      set sent_at = now()
      where public.business_auto_reply_log.sent_at
            < now() - interval '1 hour';
    if not found then continue; end if;

    -- Send every template message as its own message, media and
    -- entities included, exactly as the owner saved it.
    v_sent := false;
    for v_msg in
      select msg
        from jsonb_array_elements(
               coalesce(v_priv -> 'quick_replies', '[]'::jsonb)) reply,
             jsonb_array_elements(
               coalesce(reply -> 'messages', '[]'::jsonb))
               with ordinality as m(msg, ord)
       where (reply ->> 'id')::int
             = coalesce((v_cfg ->> 'shortcut_id')::int, -1)
         and (coalesce(msg ->> 'text', '') <> ''
              or msg -> 'media' is not null)
       order by m.ord
    loop
      insert into public.messages
        (chat_id, sender_id, text, kind, media, entities)
      values (
        new.chat_id, v_owner, coalesce(v_msg ->> 'text', ''),
        coalesce(nullif(v_msg ->> 'kind', ''), 'text'),
        coalesce(v_msg -> 'media', '{}'::jsonb),
        coalesce(v_msg -> 'entities', '[]'::jsonb));
      v_sent := true;
    end loop;
    if v_sent then return new; end if;
  end loop;
  return new;
  exception when others then
    -- A malformed template/config must never red-fail the SENDER's
    -- message: this trigger runs inside the sender's insert
    -- transaction. BotFather already isolates its handler the
    -- same way. The greeting simply does not fire this time.
    return new;
  end;
end $function$
