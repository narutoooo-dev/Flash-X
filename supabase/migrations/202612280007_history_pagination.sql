-- Flash X history pagination root fix (2026-12-28).
-- Scope: chat history hangs / stuck spinner / duplicate-or-resurrected
-- rows while scrolling. No data is deleted or rewritten here; expired
-- rows are only filtered out of history reads (the existing purge job
-- still owns physical removal).
--
-- Root causes fixed server-side:
--  1. flash_chat_history / flash_history_page wrappers had NO argument
--     defaults, while the client omitted p_before_seq on the first
--     page. PostgREST then answered 404 for every first page and every
--     prefetch, forcing the slow multi-request fallback chain.
--  2. Both wrappers ran flash_purge_expired_messages (a write) on the
--     history read path, contending with the read itself.
--  3. flash_history_page (SECURITY DEFINER via wrapper) had no access
--     check and did not filter per-user deletions, future scheduled
--     rows, or expired rows, unlike flash_chat_history. The fallback
--     page therefore resurrected deleted-for-me / scheduled rows and
--     reported a different total than the main page, which broke
--     end-of-history detection while scrolling.
--  4. flash_history_page numbered EVERY visible row (row_number +
--     count over ()) for every page, including plain older-pages that
--     are a strict seq cursor. Plain pages now use the
--     (chat_id, seq desc) visible index directly; only true jump
--     windows (add_offset / min / max) pay for numbering.
--  5. flash_chat_history returned every member + profile + pin on
--     every older page. Those payloads are first-page only now; the
--     client already tolerates empty members/profiles/pins arrays.
--  6. New flash_thread_history for comments / forum topics
--     (messages.getReplies had no server path and the client request
--     was unhandled, leaving the original screen loading forever).

-- ------------------------------------------------------------------
-- flash_chat_history implementation: unified visibility filters.
-- Future scheduled rows stay out of ordinary history for everyone
-- (the original scheduled view is separate); expired rows are
-- filtered, never purged from the read path.
-- ------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.flash_chat_history_ad_impl(
    p_chat uuid, p_before_seq bigint DEFAULT NULL::bigint,
    p_limit integer DEFAULT 50)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
 SET plan_cache_mode TO 'force_generic_plan'
AS $function$
declare
  v_uid uuid := auth.uid();
  v_limit int := least(greatest(coalesce(p_limit,50),1),200);
  v_hidden boolean; v_role text; v_joined bigint;
  v_first_page boolean := p_before_seq is null;
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  if not (public.is_chat_member(p_chat) or public.is_owner()
          or exists (select 1 from public.chats c
                      where c.id = p_chat and c.is_public
                        and c.type = 'channel')) then
    raise exception 'CHAT_NOT_ACCESSIBLE';
  end if;
  select c.history_hidden into v_hidden from public.chats c where c.id = p_chat;
  select cm.role, cm.joined_seq into v_role, v_joined
    from public.chat_members cm
   where cm.chat_id = p_chat and cm.user_id = v_uid;
  return (
    with msgs as (
      select m.*,
             exists (select 1 from public.pinned_messages pm
                      where pm.chat_id = m.chat_id
                        and pm.message_id = m.id) as is_pinned_msg
        from public.messages m
       where m.chat_id = p_chat and m.deleted_at is null
         and (p_before_seq is null or m.seq < p_before_seq)
         and (m.scheduled_at is null or m.scheduled_at <= now())
         and (m.expire_at is null or m.expire_at > now())
         and not exists (select 1 from public.message_deletions md
                          where md.message_id = m.id and md.user_id = v_uid)
         and not (coalesce(v_hidden,false)
                  and coalesce(v_role,'') not in ('owner','admin')
                  and m.seq <= coalesce(v_joined,0))
       order by m.seq desc limit v_limit
    )
    select jsonb_build_object(
      'messages', coalesce((select jsonb_agg(to_jsonb(ms)
                                order by ms.seq desc) from msgs ms),
                           '[]'::jsonb),
      'count', (select count(*) from public.messages m
                 where m.chat_id = p_chat and m.deleted_at is null
                   and (m.scheduled_at is null
                        or m.scheduled_at <= now())
                   and (m.expire_at is null or m.expire_at > now())
                   and not exists (select 1
                                     from public.message_deletions md
                                    where md.message_id = m.id
                                      and md.user_id = v_uid)
                   and not (coalesce(v_hidden,false)
                            and coalesce(v_role,'')
                                not in ('owner','admin')
                            and m.seq <= coalesce(v_joined,0))),
      -- True when at least one visible row is older than this page:
      -- the client can stop paging without trusting count arithmetic.
      'has_more', exists (
        select 1 from public.messages m
         where m.chat_id = p_chat and m.deleted_at is null
           and (m.scheduled_at is null or m.scheduled_at <= now())
           and (m.expire_at is null or m.expire_at > now())
           and not exists (select 1 from public.message_deletions md
                            where md.message_id = m.id
                              and md.user_id = v_uid)
           and not (coalesce(v_hidden,false)
                    and coalesce(v_role,'') not in ('owner','admin')
                    and m.seq <= coalesce(v_joined,0))
           and m.seq < coalesce((select min(ms.seq) from msgs ms),
                                0)),
      'read_inbox_seq', coalesce(
        (select greatest(coalesce(cm.last_read_seq,0),
                         coalesce(lm.seq,0))
           from public.chat_members cm
           left join public.messages lm
             on lm.id = cm.last_read_message_id
          where cm.chat_id = p_chat and cm.user_id = v_uid), 0),
      'read_outbox_seq', coalesce(
        (select max(greatest(coalesce(om.last_read_seq,0),
                             coalesce(lm.seq,0)))
           from public.chat_members om
           left join public.messages lm
             on lm.id = om.last_read_message_id
          where om.chat_id = p_chat and om.user_id <> v_uid), 0),
      'pinned_msg_id', coalesce(
        (select max(m.seq) from public.pinned_messages pm
           join public.messages m on m.id = pm.message_id
          where pm.chat_id = p_chat and m.deleted_at is null), 0),
      'pinned_count', coalesce(
        (select count(*) from public.pinned_messages pm
           join public.messages m on m.id = pm.message_id
          where pm.chat_id = p_chat and m.deleted_at is null), 0),
      'reactions', public.flash_reactions_json(
                     p_chat, (select array_agg(ms.id) from msgs ms)),
      'attachments', coalesce((select jsonb_agg(to_jsonb(a))
                                 from public.message_attachments a
                                 join msgs ms on ms.id = a.message_id),
                              '[]'::jsonb),
      'receipts', coalesce((select jsonb_agg(to_jsonb(rc))
                              from public.message_receipts rc
                              join msgs ms on ms.id = rc.message_id),
                           '[]'::jsonb),
      -- Pins/members/profiles are first-page payloads: repeating the
      -- full member list on every older page was pure scroll latency.
      'pins', case when v_first_page then coalesce(
        (select jsonb_agg(to_jsonb(pm))
           from public.pinned_messages pm
           join public.messages m on m.id = pm.message_id
          where pm.chat_id = p_chat
            and m.deleted_at is null), '[]'::jsonb)
        else '[]'::jsonb end,
      'polls', coalesce((select jsonb_agg(to_jsonb(pl)
                           || jsonb_build_object('votes',
                             coalesce((select jsonb_agg(to_jsonb(pv))
                                         from public.poll_votes pv
                                        where pv.poll_id = pl.id),
                                      '[]'::jsonb)))
                           from public.polls pl
                           join msgs ms on ms.id = pl.message_id),
                        '[]'::jsonb),
      'members', case when v_first_page then coalesce(
        (select jsonb_agg(jsonb_build_object(
                              'user_id',cm.user_id,'role',cm.role,
                              'custom_title',cm.custom_title,
                              'admin_rights',
                                coalesce(cm.admin_rights,'{}'::jsonb),
                              'banned_rights',
                                coalesce(cm.banned_rights,'{}'::jsonb),
                              'last_read_message_id',
                                cm.last_read_message_id,
                              'last_read_seq',
                                coalesce(cm.last_read_seq,0),
                              'last_delivered_message_id',
                                cm.last_delivered_message_id))
                             from public.chat_members cm
                            where cm.chat_id = p_chat), '[]'::jsonb)
        else '[]'::jsonb end,
      'profiles', case when v_first_page then coalesce(
        (select jsonb_agg(pf)
           from public.flash_profiles_for(
             (select array_agg(distinct cm.user_id)
                from public.chat_members cm
               where cm.chat_id = p_chat)) pf),
        '[]'::jsonb)
        else '[]'::jsonb end
    )
  );
end $function$;

-- Wrapper: defaults so PostgREST accepts an omitted p_before_seq,
-- STABLE, and no purge write on the read path.
CREATE OR REPLACE FUNCTION public.flash_chat_history(
    p_chat uuid, p_before_seq bigint DEFAULT NULL::bigint,
    p_limit integer DEFAULT 50)
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
 SET plan_cache_mode TO 'force_generic_plan'
AS $function$
  select public.flash_chat_history_ad_impl(p_chat, p_before_seq, p_limit)
$function$;

-- ------------------------------------------------------------------
-- flash_history_page implementation: same access check and visibility
-- filters as flash_chat_history; plain cursor pages avoid numbering
-- the whole chat.
-- ------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.flash_history_page_ad_impl(
    p_chat uuid, p_offset_seq bigint DEFAULT 0,
    p_add_offset integer DEFAULT 0, p_limit integer DEFAULT 50,
    p_min_seq bigint DEFAULT 0, p_max_seq bigint DEFAULT 0)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
 SET plan_cache_mode TO 'force_generic_plan'
AS $function$
declare
  v_uid uuid := auth.uid();
  v_limit int := greatest(1, least(coalesce(p_limit, 50), 100));
  v_hidden boolean; v_role text; v_joined bigint;
  v_read_inbox bigint; v_read_outbox bigint;
  v_count bigint; v_messages jsonb; v_has_more boolean;
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  if not (public.is_chat_member(p_chat) or public.is_owner()
          or exists (select 1 from public.chats c
                      where c.id = p_chat and c.is_public
                        and c.type = 'channel')) then
    raise exception 'CHAT_NOT_ACCESSIBLE';
  end if;
  select c.history_hidden into v_hidden
    from public.chats c where c.id = p_chat;
  select cm.role, cm.joined_seq,
         greatest(coalesce(cm.last_read_seq, 0),
                  coalesce((select lm.seq from public.messages lm
                             where lm.id = cm.last_read_message_id), 0))
    into v_role, v_joined, v_read_inbox
    from public.chat_members cm
   where cm.chat_id = p_chat and cm.user_id = v_uid;
  select coalesce(max(greatest(coalesce(om.last_read_seq, 0),
                               coalesce(lm.seq, 0))), 0)
    into v_read_outbox
    from public.chat_members om
    left join public.messages lm on lm.id = om.last_read_message_id
   where om.chat_id = p_chat and om.user_id <> v_uid;

  -- Visible set, identical predicates in every branch below.
  -- (Kept as repeated predicates instead of a temp table so the
  -- (chat_id, seq desc) index stays usable on plain pages.)
  if coalesce(p_add_offset, 0) = 0
     and coalesce(p_min_seq, 0) <= 0 and coalesce(p_max_seq, 0) <= 0 then
    -- Plain page: first page or strict older-than-cursor page.
    with page as (
      select m.*,
             exists (select 1 from public.pinned_messages pm
                      where pm.chat_id = m.chat_id
                        and pm.message_id = m.id) as is_pinned_msg
        from public.messages m
       where m.chat_id = p_chat and m.deleted_at is null
         and (coalesce(p_offset_seq, 0) <= 0 or m.seq < p_offset_seq)
         and (m.scheduled_at is null or m.scheduled_at <= now())
         and (m.expire_at is null or m.expire_at > now())
         and not exists (select 1 from public.message_deletions md
                          where md.message_id = m.id
                            and md.user_id = v_uid)
         and not (coalesce(v_hidden, false)
                  and coalesce(v_role, '') not in ('owner', 'admin')
                  and m.seq <= coalesce(v_joined, 0))
       order by m.seq desc limit v_limit
    )
    select coalesce((select jsonb_agg(to_jsonb(page)
                                      order by page.seq desc)
                       from page), '[]'::jsonb),
           exists (select 1 from public.messages m
                    where m.chat_id = p_chat and m.deleted_at is null
                      and (m.scheduled_at is null
                           or m.scheduled_at <= now())
                      and (m.expire_at is null or m.expire_at > now())
                      and not exists (
                        select 1 from public.message_deletions md
                         where md.message_id = m.id
                           and md.user_id = v_uid)
                      and not (coalesce(v_hidden, false)
                               and coalesce(v_role, '')
                                   not in ('owner', 'admin')
                               and m.seq <= coalesce(v_joined, 0))
                      and m.seq < coalesce(
                            (select min(page.seq) from page), 0))
      into v_messages, v_has_more;
  else
    -- Jump window (first-unread / pinned / search / channel cursor):
    -- numbering is required to count the window in messages exactly
    -- like the original server.
    with vis as (
      select m.*,
             exists (select 1 from public.pinned_messages pm
                      where pm.chat_id = m.chat_id
                        and pm.message_id = m.id) as is_pinned_msg
        from public.messages m
       where m.chat_id = p_chat and m.deleted_at is null
         and (coalesce(p_min_seq, 0) <= 0 or m.seq > p_min_seq)
         and (coalesce(p_max_seq, 0) <= 0 or m.seq < p_max_seq)
         and (m.scheduled_at is null or m.scheduled_at <= now())
         and (m.expire_at is null or m.expire_at > now())
         and not exists (select 1 from public.message_deletions md
                          where md.message_id = m.id
                            and md.user_id = v_uid)
         and not (coalesce(v_hidden, false)
                  and coalesce(v_role, '') not in ('owner', 'admin')
                  and m.seq <= coalesce(v_joined, 0))
    ),
    numbered as (
      select vis.*, row_number() over (order by seq desc) as rn,
             count(*) over () as total
        from vis
    ),
    anchor as (
      select case
               when p_offset_seq is null or p_offset_seq <= 0 then 1
               else coalesce((select min(rn) from numbered
                               where seq <= p_offset_seq),
                             (select coalesce(max(rn), 0) + 1
                                from numbered))
             end as anchor_rn
    ),
    page as (
      select numbered.*
        from numbered, anchor
       where rn >= greatest(1,
               anchor.anchor_rn + coalesce(p_add_offset, 0)
               + case when coalesce(p_add_offset, 0) = 0
                           and coalesce(p_offset_seq, 0) > 0
                      then 1 else 0 end)
       order by seq desc
       limit v_limit
    )
    select coalesce((select jsonb_agg(to_jsonb(page) - 'rn' - 'total'
                                      order by page.seq desc)
                       from page), '[]'::jsonb),
           coalesce((select max(total) from numbered), 0),
           exists (select 1 from numbered n
                    where n.seq < coalesce(
                            (select min(page.seq) from page), 0))
      into v_messages, v_count, v_has_more;
  end if;

  if v_count is null then
    select count(*) into v_count
      from public.messages m
     where m.chat_id = p_chat and m.deleted_at is null
       and (m.scheduled_at is null or m.scheduled_at <= now())
       and (m.expire_at is null or m.expire_at > now())
       and not exists (select 1 from public.message_deletions md
                        where md.message_id = m.id
                          and md.user_id = v_uid)
       and not (coalesce(v_hidden, false)
                and coalesce(v_role, '') not in ('owner', 'admin')
                and m.seq <= coalesce(v_joined, 0));
  end if;

  return jsonb_build_object(
    'messages', v_messages,
    'count', v_count,
    'has_more', coalesce(v_has_more, false),
    'read_inbox_seq', coalesce(v_read_inbox, 0),
    'read_outbox_seq', coalesce(v_read_outbox, 0),
    'pinned_msg_id', coalesce(
      (select max(m.seq) from public.pinned_messages pm
         join public.messages m on m.id = pm.message_id
        where pm.chat_id = p_chat and m.deleted_at is null), 0),
    'pinned_count', coalesce(
      (select count(*) from public.pinned_messages pm
         join public.messages m on m.id = pm.message_id
        where pm.chat_id = p_chat and m.deleted_at is null), 0));
end $function$;

CREATE OR REPLACE FUNCTION public.flash_history_page(
    p_chat uuid, p_offset_seq bigint DEFAULT 0,
    p_add_offset integer DEFAULT 0, p_limit integer DEFAULT 50,
    p_min_seq bigint DEFAULT 0, p_max_seq bigint DEFAULT 0)
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
 SET plan_cache_mode TO 'force_generic_plan'
AS $function$
  select public.flash_history_page_ad_impl(
    p_chat, p_offset_seq, p_add_offset, p_limit, p_min_seq, p_max_seq)
$function$;

-- ------------------------------------------------------------------
-- Thread history (channel comments / forum topic replies):
-- messages.getReplies on the original screens. Root is identified by
-- its server seq (the TL message id); replies match thread_root_id
-- (comments) or topic_seq (forum topic). Same visibility filters and
-- strict seq cursor as ordinary history; add_offset windows count in
-- messages like flash_history_page.
-- ------------------------------------------------------------------
CREATE OR REPLACE FUNCTION public.flash_thread_history(
    p_chat uuid, p_root_seq bigint, p_offset_seq bigint DEFAULT 0,
    p_add_offset integer DEFAULT 0, p_limit integer DEFAULT 50)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
 SET plan_cache_mode TO 'force_generic_plan'
AS $function$
declare
  v_uid uuid := auth.uid();
  v_limit int := greatest(1, least(coalesce(p_limit, 50), 100));
  v_root uuid;
  v_messages jsonb; v_count bigint; v_has_more boolean;
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  if not (public.is_chat_member(p_chat) or public.is_owner()
          or exists (select 1 from public.chats c
                      where c.id = p_chat and c.is_public
                        and c.type = 'channel')) then
    raise exception 'CHAT_NOT_ACCESSIBLE';
  end if;
  select m.id into v_root
    from public.messages m
   where m.chat_id = p_chat and m.seq = p_root_seq;
  with vis as (
    select m.*,
           exists (select 1 from public.pinned_messages pm
                    where pm.chat_id = m.chat_id
                      and pm.message_id = m.id) as is_pinned_msg
      from public.messages m
     where m.chat_id = p_chat and m.deleted_at is null
       and ((v_root is not null and m.thread_root_id = v_root)
            or m.topic_seq = p_root_seq)
       and (m.scheduled_at is null or m.scheduled_at <= now())
       and (m.expire_at is null or m.expire_at > now())
       and not exists (select 1 from public.message_deletions md
                        where md.message_id = m.id
                          and md.user_id = v_uid)
  ),
  numbered as (
    select vis.*, row_number() over (order by seq desc) as rn,
           count(*) over () as total
      from vis
  ),
  anchor as (
    select case
             when p_offset_seq is null or p_offset_seq <= 0 then 1
             else coalesce((select min(rn) from numbered
                             where seq <= p_offset_seq),
                           (select coalesce(max(rn), 0) + 1
                              from numbered))
           end as anchor_rn
  ),
  page as (
    select numbered.*
      from numbered, anchor
     where rn >= greatest(1,
             anchor.anchor_rn + coalesce(p_add_offset, 0)
             + case when coalesce(p_add_offset, 0) = 0
                         and coalesce(p_offset_seq, 0) > 0
                    then 1 else 0 end)
     order by seq desc
     limit v_limit
  )
  select coalesce((select jsonb_agg(to_jsonb(page) - 'rn' - 'total'
                                    order by page.seq desc)
                     from page), '[]'::jsonb),
         coalesce((select max(total) from numbered), 0),
         exists (select 1 from numbered n
                  where n.seq < coalesce(
                          (select min(page.seq) from page), 0))
    into v_messages, v_count, v_has_more;
  return jsonb_build_object(
    'messages', v_messages,
    'count', v_count,
    'has_more', coalesce(v_has_more, false),
    'read_inbox_seq', 0,
    'read_outbox_seq', 0);
end $function$;

REVOKE ALL ON FUNCTION public.flash_thread_history(
    uuid, bigint, bigint, integer, integer) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.flash_thread_history(
    uuid, bigint, bigint, integer, integer)
  TO authenticated, service_role;

-- The (chat_id, seq desc) visible index already exists
-- (messages_chat_seq_visible_idx); thread pages get their own.
CREATE INDEX IF NOT EXISTS messages_thread_root_seq_visible_idx
  ON public.messages (thread_root_id, seq DESC)
  WHERE deleted_at IS NULL AND thread_root_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS messages_topic_seq_visible_idx
  ON public.messages (chat_id, topic_seq, seq DESC)
  WHERE deleted_at IS NULL AND topic_seq IS NOT NULL;

NOTIFY pgrst, 'reload schema';
