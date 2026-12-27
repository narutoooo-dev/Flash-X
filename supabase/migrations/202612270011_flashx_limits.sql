-- 202612270011_flashx_limits
-- Flash X remaining limits (track C, 2026-12-27):
--  (1) Channel reactor privacy server-side: subscribers can no
--      longer read message_reactions rows via REST/Realtime/history;
--      they get aggregate counts + own chosen + paid top reactors
--      (original). Channel owner/admin and platform owner/admin
--      keep the who-reacted list (original). DM/group unchanged.
--  (2) Zero/1x1 photo dimensions: backfill from after_photo where
--      present + flash_heal_media_dims RPC for client-reported
--      real bounds (first heal wins, bogus rows only, no deletion).
--  (3) Dialogs payload slimming: member profiles deduplicated
--      (24 copies / 5 users measured) + recursive null stripping
--      (client already strips nulls after parse; wire-only saving).
-- Apply BEFORE/WITH the client build: the client subscribes to
-- flash_reaction_signals for live counts. Old clients keep working
-- except channel reaction chips show only their own reaction until
-- they update (the privacy fix itself).

-- ---------- (1) reactor privacy ----------
create or replace function public.flash_can_see_reactors(p_chat uuid)
returns boolean
language sql stable security definer
set search_path to 'public'
as $function$
  select case when c.type = 'channel'
              then public.is_chat_admin(p_chat)
                   or public.is_owner_or_admin()
              else public.can_read_chat(p_chat) end
    from public.chats c where c.id = p_chat;
$function$;

-- Privacy-safe reaction rows for a set of messages in one chat.
-- can-see-list chats (DM/group/channel-admin): raw rows + mine flag.
-- Channel subscribers: one aggregate row per (message, emoji) with
-- count/chosen/chosen_at and NO user_id; paid reactions stay
-- per-user aggregated (original top-reactors list is public).
create or replace function public.flash_reactions_json(
    p_chat uuid, p_messages uuid[])
returns jsonb
language plpgsql stable security definer
set search_path to 'public'
as $function$
declare
  v_uid uuid := auth.uid();
  v_can boolean;
begin
  if v_uid is null or p_chat is null or p_messages is null
     or cardinality(p_messages) = 0 then
    return '[]'::jsonb;
  end if;
  if not (public.can_read_chat(p_chat)
          or exists (select 1 from public.chats c
                      where c.id = p_chat and c.is_public
                        and c.type = 'channel')) then
    return '[]'::jsonb;
  end if;
  v_can := coalesce(public.flash_can_see_reactors(p_chat), false);
  if v_can then
    return coalesce((
      select jsonb_agg(jsonb_build_object(
               'message_id', r.message_id, 'emoji', r.emoji,
               'user_id', r.user_id, 'is_big', r.is_big,
               'stars_amount', r.stars_amount,
               'created_at', r.created_at,
               'mine', r.user_id = v_uid)
             order by r.created_at)
        from public.message_reactions r
       where r.chat_id = p_chat and r.message_id = any(p_messages)),
      '[]'::jsonb);
  end if;
  return coalesce((
    select jsonb_agg(x order by ord) from (
      select jsonb_build_object(
               'message_id', r.message_id, 'emoji', r.emoji,
               'count', count(*),
               'chosen', bool_or(r.user_id = v_uid),
               'chosen_at', min(r.created_at)
                              filter (where r.user_id = v_uid),
               'created_at', min(r.created_at),
               'is_big', false, 'stars_amount', 0) as x,
             min(r.created_at) as ord
        from public.message_reactions r
       where r.chat_id = p_chat and r.message_id = any(p_messages)
         and r.emoji <> 'paid'
       group by r.message_id, r.emoji
      union all
      select jsonb_build_object(
               'message_id', r.message_id, 'emoji', 'paid',
               'user_id', r.user_id,
               'stars_amount', sum(r.stars_amount),
               'created_at', min(r.created_at),
               'mine', r.user_id = v_uid),
             min(r.created_at)
        from public.message_reactions r
       where r.chat_id = p_chat and r.message_id = any(p_messages)
         and r.emoji = 'paid'
       group by r.message_id, r.user_id
    ) s), '[]'::jsonb);
end $function$;

create or replace function public.flash_reactions_for_messages(
    p_chat uuid, p_messages uuid[])
returns jsonb
language sql stable security definer
set search_path to 'public'
as $function$
  select public.flash_reactions_json(p_chat, p_messages);
$function$;

-- Who-reacted list (original getMessageReactionsList): server-side
-- gate + pagination. Channel subscribers get an empty list.
create or replace function public.flash_message_reactors(
    p_chat uuid, p_message uuid, p_limit integer default 100,
    p_offset integer default 0, p_emoji text default null)
returns jsonb
language plpgsql stable security definer
set search_path to 'public'
as $function$
declare
  v_limit int := least(greatest(coalesce(p_limit, 100), 1), 200);
  v_offset int := greatest(coalesce(p_offset, 0), 0);
begin
  if auth.uid() is null
     or not coalesce(public.flash_can_see_reactors(p_chat), false) then
    return jsonb_build_object('count', 0, 'reactions', '[]'::jsonb);
  end if;
  return (
    with rows as (
      select r.* from public.message_reactions r
       where r.chat_id = p_chat and r.message_id = p_message
         and (p_emoji is null or p_emoji = ''
              or replace(r.emoji, U&'\FE0F', '')
                 = replace(p_emoji, U&'\FE0F', ''))
    )
    select jsonb_build_object(
      'count', (select count(*) from rows),
      'reactions', coalesce((
        select jsonb_agg(jsonb_build_object(
                 'user_id', r.user_id, 'emoji', r.emoji,
                 'is_big', r.is_big, 'created_at', r.created_at)
               order by r.created_at)
          from (select * from rows order by created_at
                 limit v_limit offset v_offset) r), '[]'::jsonb)));
end $function$;

revoke all on function public.flash_can_see_reactors(uuid) from public, anon;
revoke all on function public.flash_reactions_json(uuid, uuid[]) from public, anon;
revoke all on function public.flash_reactions_for_messages(uuid, uuid[]) from public, anon;
revoke all on function public.flash_message_reactors(uuid, uuid, integer, integer, text) from public, anon;
grant execute on function public.flash_can_see_reactors(uuid) to authenticated;
grant execute on function public.flash_reactions_json(uuid, uuid[]) to authenticated;
grant execute on function public.flash_reactions_for_messages(uuid, uuid[]) to authenticated;
grant execute on function public.flash_message_reactors(uuid, uuid, integer, integer, text) to authenticated;

-- Direct row reads: own rows always (saved-tags, own chip state),
-- DM/group rows for readers, channel rows only owner/admin.
-- This also scopes Realtime postgres_changes on message_reactions.
drop policy if exists reactions_read on public.message_reactions;
create policy reactions_read on public.message_reactions
  for select to authenticated
  using (user_id = auth.uid()
         or public.is_owner_or_admin()
         or (public.can_read_chat(chat_id)
             and (exists (select 1 from public.chats c
                           where c.id = chat_id
                             and c.type <> 'channel')
                  or public.is_chat_admin(chat_id))));
revoke truncate, references, trigger on public.message_reactions from anon, authenticated;

-- Live counts without identity: a signal row carries only
-- chat/message, so channel subscribers still see counts move live
-- (original) while reactor identity never leaves the server.
create table if not exists public.flash_reaction_signals (
  id bigint generated always as identity primary key,
  chat_id uuid not null,
  message_id uuid not null,
  created_at timestamptz not null default now()
);
create index if not exists flash_reaction_signals_created_idx
  on public.flash_reaction_signals (created_at);
alter table public.flash_reaction_signals enable row level security;
drop policy if exists reaction_signals_read on public.flash_reaction_signals;
create policy reaction_signals_read on public.flash_reaction_signals
  for select to authenticated
  using (public.can_read_chat(chat_id)
         or exists (select 1 from public.chats c
                     where c.id = chat_id and c.is_public
                       and c.type = 'channel'));
revoke all on public.flash_reaction_signals from anon;
revoke insert, update, delete, truncate, references, trigger
  on public.flash_reaction_signals from authenticated;
grant select on public.flash_reaction_signals to authenticated;

create or replace function public.flash_reaction_signal()
returns trigger
language plpgsql security definer
set search_path to 'public'
as $function$
begin
  insert into public.flash_reaction_signals (chat_id, message_id)
  values (coalesce(new.chat_id, old.chat_id),
          coalesce(new.message_id, old.message_id));
  -- Signals are ephemeral; prune with the indexed created_at.
  delete from public.flash_reaction_signals
   where created_at < now() - interval '1 day';
  return coalesce(new, old);
end $function$;
drop trigger if exists trg_flash_reaction_signal on public.message_reactions;
create trigger trg_flash_reaction_signal
  after insert or update or delete on public.message_reactions
  for each row execute function public.flash_reaction_signal();

do $do$
begin
  if not exists (select 1 from pg_publication_tables
                  where pubname = 'supabase_realtime'
                    and schemaname = 'public'
                    and tablename = 'flash_reaction_signals') then
    alter publication supabase_realtime
      add table public.flash_reaction_signals;
  end if;
end $do$;

-- History embeds the privacy-safe projection instead of raw rows.
CREATE OR REPLACE FUNCTION public.flash_chat_history_ad_impl(p_chat uuid, p_before_seq bigint DEFAULT NULL::bigint, p_limit integer DEFAULT 50)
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
         and ((m.scheduled_at is null or m.scheduled_at <= now())
              or m.sender_id = v_uid or public.is_owner())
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
                   and ((m.scheduled_at is null
                         or m.scheduled_at <= now())
                        or m.sender_id = v_uid or public.is_owner())
                   and not exists (select 1
                                     from public.message_deletions md
                                    where md.message_id = m.id
                                      and md.user_id = v_uid)
                   and not (coalesce(v_hidden,false)
                            and coalesce(v_role,'')
                                not in ('owner','admin')
                            and m.seq <= coalesce(v_joined,0))),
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
      -- Privacy-safe projection (202612270011): channel
      -- subscribers get aggregate counts only, never reactor rows.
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
      'pins', coalesce((select jsonb_agg(to_jsonb(pm))
                          from public.pinned_messages pm
                          join public.messages m on m.id = pm.message_id
                         where pm.chat_id = p_chat
                           and m.deleted_at is null), '[]'::jsonb),
      'polls', coalesce((select jsonb_agg(to_jsonb(pl)
                           || jsonb_build_object('votes',
                             coalesce((select jsonb_agg(to_jsonb(pv))
                                         from public.poll_votes pv
                                        where pv.poll_id = pl.id),
                                      '[]'::jsonb)))
                           from public.polls pl
                           join msgs ms on ms.id = pl.message_id),
                        '[]'::jsonb),
      'members', coalesce((select jsonb_agg(jsonb_build_object(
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
                            where cm.chat_id = p_chat), '[]'::jsonb),
      'profiles', coalesce((select jsonb_agg(pf)
                              from public.flash_profiles_for(
                                (select array_agg(distinct cm.user_id)
                                   from public.chat_members cm
                                  where cm.chat_id = p_chat)) pf),
                           '[]'::jsonb)
    )
  );
end $function$;

-- ---------- (2) photo dimensions heal ----------
-- Before/After rows: after_photo always carried real dims and the
-- pair shares framing, so backfill the bogus main dims from it.
update public.messages
   set media = media || jsonb_build_object(
         'width', (media->'after_photo'->>'width')::int,
         'height', (media->'after_photo'->>'height')::int,
         'dims_healed', true)
 where kind = 'photo'
   and coalesce(case when media->>'width' ~ '^[0-9]+$'
                     then (media->>'width')::int end, 0) <= 1
   and coalesce(case when media->'after_photo'->>'width' ~ '^[0-9]+$'
                     then (media->'after_photo'->>'width')::int end, 0) > 1
   and coalesce(case when media->'after_photo'->>'height' ~ '^[0-9]+$'
                     then (media->'after_photo'->>'height')::int end, 0) > 1;

-- Client decoded the real bounds from the image header; store them
-- once. Bogus rows only (first heal wins), members/sender/platform
-- only, sane range. No row or file is deleted.
create or replace function public.flash_heal_media_dims(
    p_bucket text, p_path text, p_width integer, p_height integer)
returns integer
language plpgsql security definer
set search_path to 'public'
as $function$
declare
  v_uid uuid := auth.uid();
  v_n int := 0;
  v_k int;
begin
  if v_uid is null or p_bucket not in ('media', 'stories')
     or p_path is null or length(p_path) < 8 or length(p_path) > 512
     or p_width is null or p_height is null
     or p_width < 16 or p_height < 16
     or p_width > 30000 or p_height > 30000
     or p_width::numeric / p_height > 20
     or p_height::numeric / p_width > 20 then
    return 0;
  end if;
  update public.messages m
     set media = m.media || jsonb_build_object(
           'width', p_width, 'height', p_height, 'dims_healed', true)
   where m.media->>'bucket' = p_bucket
     and m.media->>'path' = p_path
     and (coalesce(case when m.media->>'width' ~ '^[0-9]+$'
                        then (m.media->>'width')::int end, 0) <= 1
          or coalesce(case when m.media->>'height' ~ '^[0-9]+$'
                           then (m.media->>'height')::int end, 0) <= 1)
     and (m.sender_id = v_uid
          or public.is_chat_member(m.chat_id)
          or public.is_owner_or_admin());
  get diagnostics v_k = row_count; v_n := v_n + v_k;
  update public.messages m
     set media = jsonb_set(m.media, '{after_photo}',
           (m.media->'after_photo') || jsonb_build_object(
             'width', p_width, 'height', p_height, 'dims_healed', true))
   where m.media->'after_photo'->>'bucket' = p_bucket
     and m.media->'after_photo'->>'path' = p_path
     and (coalesce(case when m.media->'after_photo'->>'width' ~ '^[0-9]+$'
                        then (m.media->'after_photo'->>'width')::int end, 0) <= 1
          or coalesce(case when m.media->'after_photo'->>'height' ~ '^[0-9]+$'
                           then (m.media->'after_photo'->>'height')::int end, 0) <= 1)
     and (m.sender_id = v_uid
          or public.is_chat_member(m.chat_id)
          or public.is_owner_or_admin());
  get diagnostics v_k = row_count; v_n := v_n + v_k;
  update public.stories s
     set media = s.media || jsonb_build_object(
           'width', p_width, 'height', p_height, 'dims_healed', true)
   where s.media->>'bucket' = p_bucket
     and s.media->>'path' = p_path
     and (coalesce(case when s.media->>'width' ~ '^[0-9]+$'
                        then (s.media->>'width')::int end, 0) <= 1
          or coalesce(case when s.media->>'height' ~ '^[0-9]+$'
                           then (s.media->>'height')::int end, 0) <= 1)
     and (s.author_id = v_uid
          or (s.chat_id is not null and public.is_chat_member(s.chat_id))
          or public.is_owner_or_admin());
  get diagnostics v_k = row_count; v_n := v_n + v_k;
  return v_n;
end $function$;
revoke all on function public.flash_heal_media_dims(text, text, integer, integer) from public, anon;
grant execute on function public.flash_heal_media_dims(text, text, integer, integer) to authenticated;

-- ---------- (3) dialogs payload slimming ----------
-- Same shape, less wire: each member profile is sent once per
-- payload (later copies dropped; the client users map already
-- dedupes by id and tolerates a missing profile), and null fields
-- are stripped recursively (the client stripNulls() already removes
-- them after parse, so semantics are identical). custom_title is
-- re-added when stripped: the client uses its presence as the
-- members-complete marker.
create or replace function public.flash_slim_dialogs(p jsonb)
returns jsonb
language plpgsql stable security definer
set search_path to 'public'
as $function$
declare
  v_out jsonb := '[]'::jsonb;
  v_seen text[] := '{}';
  v_dialog jsonb;
  v_members jsonb;
  v_member jsonb;
  v_uid text;
  i int;
  j int;
begin
  if p is null or jsonb_typeof(p) <> 'array' then
    return coalesce(p, '[]'::jsonb);
  end if;
  for i in 0 .. jsonb_array_length(p) - 1 loop
    v_dialog := p -> i;
    v_members := v_dialog -> 'members';
    if v_members is not null and jsonb_typeof(v_members) = 'array' then
      for j in 0 .. jsonb_array_length(v_members) - 1 loop
        v_member := v_members -> j;
        v_uid := v_member ->> 'user_id';
        if v_uid is not null and v_member ? 'profile'
           and jsonb_typeof(v_member -> 'profile') = 'object' then
          if v_uid = any(v_seen) then
            v_member := v_member - 'profile';
          else
            v_seen := v_seen || v_uid;
          end if;
          v_members := jsonb_set(v_members, array[j::text], v_member);
        end if;
      end loop;
      v_dialog := jsonb_set(v_dialog, '{members}', v_members);
    end if;
    v_dialog := jsonb_strip_nulls(v_dialog);
    v_members := v_dialog -> 'members';
    if v_members is not null and jsonb_typeof(v_members) = 'array' then
      for j in 0 .. jsonb_array_length(v_members) - 1 loop
        v_member := v_members -> j;
        if not (v_member ? 'custom_title') then
          v_members := jsonb_set(v_members, array[j::text],
                         v_member || '{"custom_title": null}'::jsonb);
        end if;
      end loop;
      v_dialog := jsonb_set(v_dialog, '{members}', v_members);
    end if;
    v_out := v_out || jsonb_build_array(v_dialog);
  end loop;
  return v_out;
end $function$;
revoke all on function public.flash_slim_dialogs(jsonb) from public, anon;
grant execute on function public.flash_slim_dialogs(jsonb) to authenticated;

create or replace function public.get_dialogs_full()
returns jsonb
language plpgsql security definer
set search_path to 'public'
set plan_cache_mode to 'force_generic_plan'
as $function$ begin
  if exists (select 1 from public.messages
              where expire_at is not null and expire_at <= now()) then
    perform public.flash_purge_expired_messages(null, 500);
  end if;
  return public.flash_slim_dialogs(public.get_dialogs_full_ad_impl());
end $function$;
