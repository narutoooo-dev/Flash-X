-- Flash X send reliability: parked-send server half.
-- 1) send_message dedup-first + BotFather/@stickers re-drive on
--    dedup hit (processed-table dedup prevents duplicate replies).
-- 2) create_direct_chat bot peer returns the bot chat (no FK 409
--    retry ladder); unknown peer raises peer_not_found.
-- 3) Bot/business enqueue triggers exception-isolated so bot
--    machinery can never fail the sender's insert.
-- No schema/data change; grants unchanged (CREATE OR REPLACE
-- preserves them).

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
  -- Dedup FIRST: a retry of an already-stored send returns the
  -- stored row untouched. Guards below (banned/member/channel/
  -- story/media-size) must not reject the ack of a message that
  -- already exists -- that turned a lost-ack retry into a red
  -- bubble for a delivered message.
  if p_client_msg_id is not null then
    select * into v_row from public.messages
     where chat_id = p_chat and sender_id = v_uid
       and client_msg_id = p_client_msg_id;
    if v_row.id is not null then
      -- Bot re-drive: if the original insert's BotFather/@stickers
      -- handling failed (processed row rolled back with it), this
      -- retry is the only chance to produce the reply; the
      -- processed-table dedup inside handle_for makes re-driving
      -- a successfully handled message a no-op (no duplicate
      -- reply). Exception-isolated: never fail the ack.
      begin
        if exists (select 1 from public.chats c
                     join public.bots b on b.id = c.bot_id
                    where c.id = p_chat and b.is_system) then
          perform public.botfather_handle_for(v_uid, p_chat, v_row.id,
            v_row.text, v_row.kind, coalesce(v_row.media, '{}'::jsonb));
        elsif exists (select 1 from public.chats c
                     join public.bots b on b.id = c.bot_id
                    where c.id = p_chat
                      and b.system_kind = 'stickers') then
          perform public.stickers_handle_for(v_uid, p_chat, v_row.id,
            v_row.text, v_row.kind, coalesce(v_row.media, '{}'::jsonb));
        end if;
      exception when others then null;
      end;
      return v_row;
    end if;
  end if;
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

CREATE OR REPLACE FUNCTION public.create_direct_chat(p_other uuid)
 RETURNS uuid
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare v_chat uuid; v_ttl integer;
begin
  if auth.uid() is null or p_other is null then
    raise exception 'invalid direct chat peer';
  end if;
  perform pg_advisory_xact_lock(hashtextextended(
    'direct:' || least(auth.uid()::text, p_other::text)
              || ':' || greatest(auth.uid()::text, p_other::text), 0));
  if p_other = auth.uid() then
    select c.id into v_chat from public.chats c
     where c.type = 'direct'
       and c.bot_id is null
       and exists (select 1 from public.chat_members m
                    where m.chat_id = c.id and m.user_id = auth.uid())
       and not exists (select 1 from public.chat_members m
                        where m.chat_id = c.id
                          and m.user_id <> auth.uid())
     order by c.created_at asc
     limit 1;
    if v_chat is not null then return v_chat; end if;
    v_ttl := public.flash_effective_default_ttl(auth.uid());
    insert into public.chats(type, owner_id, ttl_period)
    values ('direct', auth.uid(), nullif(v_ttl, 0))
      returning id into v_chat;
    insert into public.chat_members(chat_id, user_id, role)
      values (v_chat, auth.uid(), 'member');
    if v_ttl > 0 then
      insert into public.messages(chat_id, sender_id, text, kind, media)
      values (v_chat, auth.uid(), '', 'service',
              jsonb_build_object('type', 'set_messages_ttl',
                                 'period', v_ttl,
                                 'auto_setting_from', auth.uid()));
    end if;
    return v_chat;
  end if;
  if exists (select 1 from public.blocks
              where blocker_id = p_other and blocked_id = auth.uid()) then
    raise exception 'blocked';
  end if;
  -- Bot peer (cold client username cache): return/create the bot
  -- direct chat instead of inserting the bot uuid into
  -- chat_members, whose profiles FK raised a deterministic 409
  -- that the client retried for 45 s before falling back to the
  -- bots lookup (/newbot pending clock, then red, 2026-12-30).
  if exists (select 1 from public.bots b where b.id = p_other) then
    select c.id into v_chat from public.chats c
      join public.chat_members m
        on m.chat_id = c.id and m.user_id = auth.uid()
     where c.bot_id = p_other and c.type = 'direct' limit 1;
    if v_chat is null then
      insert into public.chats(type, title, username, owner_id, bot_id)
      select 'direct', b.display_name, null, auth.uid(), b.id
        from public.bots b where b.id = p_other
      returning id into v_chat;
      insert into public.chat_members(chat_id, user_id, role)
      values (v_chat, auth.uid(), 'member')
      on conflict do nothing;
    end if;
    return v_chat;
  end if;
  if not exists (select 1 from public.profiles where id = p_other) then
    raise exception 'peer_not_found';
  end if;
  select c.id into v_chat from public.chats c
   where c.type = 'direct'
     and c.bot_id is null
     and exists (select 1 from public.chat_members m
                  where m.chat_id = c.id and m.user_id = auth.uid())
     and exists (select 1 from public.chat_members m
                  where m.chat_id = c.id and m.user_id = p_other)
   order by c.created_at asc
   limit 1;
  if v_chat is not null then return v_chat; end if;
  -- Brand-new direct chat started by this user: their default
  -- auto-delete period applies automatically (existing chats above
  -- return untouched).
  v_ttl := public.flash_effective_default_ttl(auth.uid());
  insert into public.chats(type, owner_id, ttl_period)
  values ('direct', auth.uid(), nullif(v_ttl, 0))
    returning id into v_chat;
  insert into public.chat_members(chat_id, user_id, role) values
    (v_chat, auth.uid(), 'member'), (v_chat, p_other, 'member');
  if v_ttl > 0 then
    insert into public.messages(chat_id, sender_id, text, kind, media)
    values (v_chat, auth.uid(), '', 'service',
            jsonb_build_object('type', 'set_messages_ttl',
                               'period', v_ttl,
                               'auto_setting_from', auth.uid()));
  end if;
  return v_chat;
end $function$;

CREATE OR REPLACE FUNCTION public.enqueue_bot_update()
 RETURNS trigger
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare v_bot public.bots%rowtype; v_chat public.chats%rowtype;
        v_from public.profiles%rowtype; v_update jsonb;
begin  begin
 if new.scheduled_at is not null and new.scheduled_at > now() then return new; end if;
  if new.sender_id is null or new.deleted_at is not null then return new; end if;
  select * into v_chat from public.chats where id = new.chat_id;
  if v_chat.bot_id is not null then
    select * into v_bot from public.bots where id = v_chat.bot_id;
  elsif v_chat.type in ('group','channel') then
    return new;
  else
    return new;
  end if;
  if v_bot.id is null or v_bot.username = 'botfather'
     or v_bot.system_kind is not null or not v_bot.is_active
     or v_bot.deleted_at is not null
     or (v_bot.suspended_until is not null and v_bot.suspended_until > now()) then
    return new;
  end if;
  select * into v_from from public.profiles where id = new.sender_id;
  v_update := jsonb_build_object('message', jsonb_build_object(
    'message_id', abs(hashtext(new.id::text))::bigint,
    'message_uuid', new.id,
    'from', jsonb_build_object('id', v_from.numeric_id, 'is_bot', false,
      'first_name', coalesce(v_from.first_name, v_from.display_name, ''),
      'username', v_from.username),
    'chat', jsonb_build_object('id', v_chat.numeric_id,
      'type', case v_chat.type when 'direct' then 'private' else v_chat.type end,
      'title', v_chat.title, 'username', v_chat.username),
    'date', extract(epoch from new.created_at)::bigint,
    'text', new.text));
  insert into public.bot_updates(bot_id, update) values (v_bot.id, v_update);
  return new;
  exception when others then
    -- Bot/business enqueue machinery must never fail
    -- the sender's insert (BotFather/@stickers and
    -- business_auto_reply are already isolated).
    return new;
  end;
end
$function$;

CREATE OR REPLACE FUNCTION public.enqueue_group_bot_updates()
 RETURNS trigger
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare v_chat public.chats%rowtype; v_from public.profiles%rowtype; r record;
begin  begin

  if new.scheduled_at is not null and new.scheduled_at > now() then return new; end if;
  if new.sender_id is null or new.deleted_at is not null then return new; end if;
  select * into v_chat from public.chats where id = new.chat_id;
  if v_chat.type not in ('group','channel','megagroup','forum') then return new; end if;
  select * into v_from from public.profiles where id = new.sender_id;
  for r in select b.* from public.bot_chat_members m
             join public.bots b on b.id = m.bot_id
            where m.chat_id = new.chat_id and b.is_active
              and b.deleted_at is null
              and (b.suspended_until is null or b.suspended_until <= now())
  loop
    if not r.can_read_all_group_messages
       and coalesce(new.text, '') !~ '^/'
       and position('@' || r.username in lower(coalesce(new.text, ''))) = 0
       and new.reply_to_id is null then
      continue;
    end if;
    insert into public.bot_updates(bot_id, update) values (r.id,
      jsonb_build_object('message', jsonb_build_object(
        'message_id', abs(hashtext(new.id::text))::bigint,
        'message_uuid', new.id,
        'message_thread_id', case when new.topic_seq > 1
                                  then new.topic_seq end,
        'is_topic_message', coalesce(new.topic_seq, 0) > 1,
        'from', jsonb_build_object('id', v_from.numeric_id, 'is_bot', false,
          'first_name', coalesce(v_from.first_name, v_from.display_name, ''),
          'username', v_from.username),
        'chat', jsonb_build_object('id', v_chat.numeric_id,
          'type', case v_chat.type when 'channel' then 'channel' else 'supergroup' end,
          'is_forum', v_chat.type = 'forum',
          'title', v_chat.title, 'username', v_chat.username),
        'date', extract(epoch from new.created_at)::bigint,
        'text', new.text)));
  end loop;
  return new;
  exception when others then
    -- Bot/business enqueue machinery must never fail
    -- the sender's insert (BotFather/@stickers and
    -- business_auto_reply are already isolated).
    return new;
  end;
end
$function$;

CREATE OR REPLACE FUNCTION public.flash_business_bot_enqueue()
 RETURNS trigger
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_chat public.chats%rowtype;
  v_owner uuid;
  v_priv jsonb;
  v_bot_cfg jsonb;
  v_bot public.bots%rowtype;
  v_from public.profiles%rowtype;
  v_owner_row public.profiles%rowtype;
begin  begin

  if new.kind = 'service' or new.sender_bot_id is not null then
    return new;
  end if;
  if new.scheduled_at is not null and new.scheduled_at > now() then
    return new;
  end if;
  select * into v_chat from public.chats where id = new.chat_id;
  if v_chat.type <> 'direct' or v_chat.bot_id is not null then
    return new;
  end if;
  select user_id into v_owner from public.chat_members
   where chat_id = new.chat_id and user_id <> new.sender_id
   limit 1;
  if v_owner is null or v_owner = new.sender_id then return new; end if;
  if not public.flash_is_premium(v_owner) then return new; end if;

  select business into v_priv from public.user_settings
   where user_id = v_owner;
  if v_priv is null then return new; end if;
  if coalesce(v_priv -> 'paused_peers', '[]'::jsonb)
       @> to_jsonb(new.sender_id::text) then
    return new;
  end if;
  if exists (select 1 from public.blocks
              where blocker_id = v_owner
                and blocked_id = new.sender_id) then
    return new;
  end if;

  select * into v_from from public.profiles where id = new.sender_id;
  select * into v_owner_row from public.profiles where id = v_owner;

  for v_bot_cfg in
    select bot from jsonb_array_elements(
      coalesce(v_priv -> 'connected_bots', '[]'::jsonb)) bot
  loop
    if not public.flash_business_recipients_allow(
         v_owner, new.sender_id, new.chat_id, new.id,
         v_bot_cfg -> 'recipients') then
      continue;
    end if;
    select * into v_bot from public.bots
     where id = nullif(v_bot_cfg ->> 'bot_id', '')::uuid
       and is_active and deleted_at is null
       and (suspended_until is null or suspended_until <= now());
    if v_bot.id is null then continue; end if;
    insert into public.bot_updates (bot_id, update, status)
    values (v_bot.id, jsonb_build_object(
      'business_message', jsonb_build_object(
        'message_id', abs(hashtext(new.id::text))::bigint,
        'message_uuid', new.id,
        'business_connection_id',
          coalesce(v_bot_cfg ->> 'connection_id',
                   v_owner::text || ':' || v_bot.id::text),
        'from', jsonb_build_object(
          'id', v_from.numeric_id, 'is_bot', false,
          'first_name',
            coalesce(v_from.first_name, v_from.display_name, ''),
          'username', v_from.username),
        'chat', jsonb_build_object(
          'id', v_from.numeric_id, 'type', 'private',
          'first_name',
            coalesce(v_from.first_name, v_from.display_name, ''),
          'username', v_from.username),
        'date', extract(epoch from new.created_at)::bigint,
        'text', new.text,
        'business_owner', jsonb_build_object(
          'id', v_owner_row.numeric_id,
          'username', v_owner_row.username))),
      'pending');
  end loop;
  return new;
  exception when others then
    -- Bot/business enqueue machinery must never fail
    -- the sender's insert (BotFather/@stickers and
    -- business_auto_reply are already isolated).
    return new;
  end;
end
$function$;
