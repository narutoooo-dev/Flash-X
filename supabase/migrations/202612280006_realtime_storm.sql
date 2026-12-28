-- mark_read: do not rewrite already-read receipts on every read.
-- Rewriting N receipts per read fanned out N realtime events to the
-- sender and competed with send/receive. Only new/undelivered rows
-- are inserted/updated now; read-by semantics are unchanged.
create or replace function public.mark_read(p_chat uuid, p_message uuid)
 returns void
 language plpgsql
 security definer
 set search_path to 'public'
as $function$
declare v_msg public.messages; v_current_seq bigint;
begin
  if auth.uid() is null or not public.is_chat_member(p_chat) then
    raise exception 'not a member'; end if;
  select * into v_msg from public.messages
   where id = p_message and chat_id = p_chat;
  if not found then raise exception 'MSG_ID_INVALID'; end if;
  if v_msg.topic_id is not null then
    insert into public.forum_topic_members
      (chat_id, topic_id, user_id, last_read_seq)
    values (p_chat, v_msg.topic_id, auth.uid(), v_msg.seq)
    on conflict (topic_id, user_id) do update
      set last_read_seq = greatest(
            public.forum_topic_members.last_read_seq,
            excluded.last_read_seq),
          updated_at = now();
  end if;
  select greatest(coalesce(cm.last_read_seq, 0), coalesce(lm.seq, 0))
    into v_current_seq
    from public.chat_members cm
    left join public.messages lm on lm.id = cm.last_read_message_id
   where cm.chat_id = p_chat and cm.user_id = auth.uid();
  if v_current_seq is not null and v_current_seq > v_msg.seq then
    return;
  end if;
  update public.chat_members
     set last_read_seq = greatest(coalesce(last_read_seq, 0), v_msg.seq),
         last_read_message_id = case
           when coalesce(last_read_seq, 0) <= v_msg.seq then p_message
           else last_read_message_id end,
         last_read_at = now(),
         last_delivered_message_id = p_message,
         last_delivered_at = now()
   where chat_id = p_chat and user_id = auth.uid();
  insert into public.message_receipts
    (message_id, chat_id, user_id, delivered_at, read_at)
  select m.id, p_chat, auth.uid(), now(), now()
    from public.messages m
   where m.chat_id = p_chat and m.seq <= v_msg.seq
     and m.seq > coalesce(v_current_seq, 0)
     and m.deleted_at is null
     and (m.scheduled_at is null or m.scheduled_at <= now())
     and (m.sender_id is null or m.sender_id <> auth.uid())
     and (v_msg.topic_id is null or m.topic_id = v_msg.topic_id)
     and (m.created_at > now() - interval '8 days' or m.id = p_message)
     and not exists (
       select 1 from public.message_receipts r
        where r.message_id = m.id and r.user_id = auth.uid()
          and r.read_at is not null)
  on conflict (message_id, user_id) do update
     set delivered_at = coalesce(
           public.message_receipts.delivered_at, now()),
         read_at = coalesce(public.message_receipts.read_at, now());
end $function$;
