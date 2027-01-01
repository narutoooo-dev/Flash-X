-- Stories read-state root fix (Naruto: "every now and then it shows
-- I have not seen the story").
--
-- Root causes fixed here, server side:
-- 1) Story TL ids were UUID hashes, so the original client's
--    story.id > max_read_id comparison was not chronological: an old
--    story with a large hash stayed "unread" forever and many read
--    marks never reached the server. stories.seq is a monotonic
--    identity (backfilled by created_at, id); the client maps it to
--    1_000_000_000 + seq, clear of message seq and the old hash range,
--    so cached hash max_read values can never outrank a real story.
-- 2) story_read_state RLS refused every write during stealth mode,
--    so the ring never faded. Stealth hides the viewer from the
--    viewers list only; read state always writes for its owner.
-- 3) Read state was keyed (viewer, author) only, mixing a channel's
--    stories with its admin's personal stories. chat_id separates
--    them; max_read_seq stores the exact mark (no device clock, no
--    timestamp string comparison). A trigger makes the mark
--    monotonic: a stale write can never move it backwards.
-- 4) flash_mark_stories_read is the one atomic write path: it
--    validates visibility, records story_views for every story up
--    to the mark (skipping stealth and the author), and advances
--    read state to that story's own created_at/seq.
-- 5) can_view_story / stories_read / flash_story_audience_set now
--    honour blocks and story_blocked_viewers, and a channel story
--    no longer leaks through the personal-privacy branch to
--    non-members. The author never counts as a viewer.
-- 6) Realtime for story_views / story_read_state / story_reactions
--    so viewers, reactions and read marks repaint live.

-- ---------- 1. stories.seq ----------
alter table public.stories add column if not exists seq bigint;

update public.stories s
   set seq = ranked.rn
  from (select id, row_number() over (order by created_at, id) as rn
          from public.stories) ranked
 where ranked.id = s.id
   and s.seq is null;

alter table public.stories alter column seq set not null;

do $$
declare v_next bigint;
begin
  select coalesce(max(seq), 0) + 1 into v_next from public.stories;
  if not exists (
    select 1 from pg_attribute
     where attrelid = 'public.stories'::regclass
       and attname = 'seq' and attidentity <> ''
  ) then
    execute format(
      'alter table public.stories alter column seq '
      'add generated always as identity (start with %s)', v_next);
  end if;
end $$;

create unique index if not exists stories_seq_key
  on public.stories (seq);
create index if not exists stories_author_seq_idx
  on public.stories (author_id, seq desc) where chat_id is null;
create index if not exists stories_chat_seq_idx
  on public.stories (chat_id, seq desc) where chat_id is not null;

-- Identity is server-owned: an UPDATE can never move a story's seq
-- (the edit guard already pins author/chat/created_at the same way).
create or replace function public.flash_guard_story_seq()
returns trigger
language plpgsql
set search_path to 'public'
as $function$
begin
  if old.seq is not null then
    new.seq := old.seq;
  end if;
  return new;
end
$function$;

drop trigger if exists flash_guard_story_seq_trigger on public.stories;
create trigger flash_guard_story_seq_trigger
  before update on public.stories
  for each row execute function public.flash_guard_story_seq();

-- ---------- 2. story_read_state: chat key + exact seq mark ----------
alter table public.story_read_state
  add column if not exists chat_id uuid
    references public.chats(id) on delete cascade;
alter table public.story_read_state
  add column if not exists max_read_seq bigint not null default 0;

-- Backfill the exact mark from the stored timestamp mark.
update public.story_read_state r
   set max_read_seq = coalesce((
     select max(s.seq) from public.stories s
      where s.author_id = r.author_id and s.chat_id is null
        and s.created_at <= r.max_story_created_at), 0)
 where r.max_read_seq = 0;

-- (viewer, author) PK cannot hold a personal row and a channel row
-- for the same admin; replace it with a coalesce unique index.
alter table public.story_read_state
  drop constraint if exists story_read_state_pkey;
create unique index if not exists story_read_state_key
  on public.story_read_state (
    viewer_id, author_id,
    coalesce(chat_id, '00000000-0000-0000-0000-000000000000'::uuid));
create index if not exists story_read_state_viewer_chat_idx
  on public.story_read_state (viewer_id, chat_id)
  where chat_id is not null;
alter table public.story_read_state replica identity full;

-- Monotonic mark: stale/racing writes never move it backwards.
create or replace function public.flash_story_read_state_monotonic()
returns trigger
language plpgsql
set search_path to 'public'
as $function$
begin
  new.max_story_created_at := greatest(old.max_story_created_at,
                                       new.max_story_created_at);
  new.max_read_seq := greatest(old.max_read_seq, new.max_read_seq);
  new.updated_at := now();
  return new;
end
$function$;

drop trigger if exists trg_story_read_state_monotonic
  on public.story_read_state;
create trigger trg_story_read_state_monotonic
  before update on public.story_read_state
  for each row execute function public.flash_story_read_state_monotonic();

-- Stealth must not block the owner's own read mark.
drop policy if exists story_read_own on public.story_read_state;
create policy story_read_own on public.story_read_state
  for all
  using (viewer_id = auth.uid())
  with check (viewer_id = auth.uid());

-- ---------- 3. Visibility: blocks + story_blocked_viewers ----------
create or replace function public.can_view_story(p_story uuid)
returns boolean
language sql
stable security definer
set search_path to 'public'
as $function$
  select exists (
    select 1 from public.stories s
    where s.id = p_story and (
      s.author_id = auth.uid() or public.is_owner_or_admin()
      or (
        not exists (select 1 from public.blocks b
                     where b.blocker_id = s.author_id
                       and b.blocked_id = auth.uid())
        and not exists (select 1 from public.story_blocked_viewers sb
                         where sb.author_id = s.author_id
                           and sb.viewer_id = auth.uid())
        and not (auth.uid() = any(s.privacy_disallow_users))
        and (s.expires_at > now() or s.is_pinned
             or public.flash_story_in_visible_album(s.id)
             or exists (select 1 from public.story_views v
                         where v.story_id = s.id
                           and v.viewer_id = auth.uid()))
        and (
          (s.chat_id is not null and public.can_read_chat(s.chat_id))
          or (s.chat_id is null and (
            s.privacy = 'everyone'
            or auth.uid() = any(s.privacy_allow_users)
            or (s.privacy = 'contacts'
                and public.story_privacy_contact(s.author_id, false))
            or (s.privacy = 'close_friends'
                and public.story_privacy_contact(s.author_id, true))
            or (s.privacy = 'selected'
                and auth.uid() = any(s.privacy_allow_users))))))))
$function$;

drop policy if exists stories_read on public.stories;
create policy stories_read on public.stories
  for select
  using (
    author_id = auth.uid() or public.is_owner()
    or (
      not exists (select 1 from public.blocks b
                   where b.blocker_id = stories.author_id
                     and b.blocked_id = auth.uid())
      and not exists (select 1 from public.story_blocked_viewers sb
                       where sb.author_id = stories.author_id
                         and sb.viewer_id = auth.uid())
      and not (auth.uid() = any(privacy_disallow_users))
      and (expires_at > now() or is_pinned
           or public.flash_story_in_visible_album(id))
      and (
        (chat_id is not null and public.can_read_chat(chat_id))
        or (chat_id is null and (
          privacy = 'everyone'
          or auth.uid() = any(privacy_allow_users)
          or (privacy = 'contacts'
              and public.story_privacy_contact(author_id, false))
          or (privacy = 'close_friends'
              and public.story_privacy_contact(author_id, true))
          or (privacy = 'selected'
              and auth.uid() = any(privacy_allow_users)))))));

create or replace function public.flash_story_audience_set(
  p_author uuid, p_privacy text, p_allow uuid[], p_disallow uuid[])
returns uuid[]
language sql
stable security definer
set search_path to 'public'
as $function$
  select coalesce(array_agg(distinct u), '{}'::uuid[]) from (
    select p.id as u from public.profiles p
     where p_privacy = 'everyone'
    union
    select c.contact_id from public.contacts c
     where c.owner_id = p_author
       and (p_privacy = 'contacts'
            or (p_privacy = 'close_friends' and c.is_close_friend))
    union
    select unnest(coalesce(p_allow, '{}'::uuid[]))
  ) s
  where u is not null and u <> p_author
    and not (u = any(coalesce(p_disallow, '{}'::uuid[])))
    and not exists (select 1 from public.blocks b
                     where b.blocker_id = p_author and b.blocked_id = u)
    and not exists (select 1 from public.story_blocked_viewers sb
                     where sb.author_id = p_author and sb.viewer_id = u)
    and exists (select 1 from public.profiles p where p.id = u)
$function$;

-- The author never records a view of their own story (direct writes
-- included; the RPC and reaction trigger already skip the author).
drop policy if exists story_views_insert on public.story_views;
create policy story_views_insert on public.story_views
  for insert
  with check (
    viewer_id = auth.uid()
    and public.can_view_story(story_id)
    and not exists (select 1 from public.stories s
                     where s.id = story_views.story_id
                       and s.author_id = auth.uid())
    and not exists (select 1 from public.profiles p
                     where p.id = auth.uid()
                       and p.story_stealth_until > now()));
drop policy if exists story_views_update_own on public.story_views;
create policy story_views_update_own on public.story_views
  for update
  using (viewer_id = auth.uid())
  with check (
    viewer_id = auth.uid()
    and public.can_view_story(story_id)
    and not exists (select 1 from public.stories s
                     where s.id = story_views.story_id
                       and s.author_id = auth.uid())
    and not exists (select 1 from public.profiles p
                     where p.id = auth.uid()
                       and p.story_stealth_until > now()));

-- A pre-existing self-view row is left in place (no data deletion);
-- the client excludes the author from counts and the viewers list.

-- ---------- 4. Atomic mark-read RPC ----------
-- Modes:
--  * p_story_ids: exactly those stories (album/pinned/single view).
--  * otherwise: every viewable story of the peer up to the mark
--    (p_max_story, or p_author/p_chat + p_max_seq).
-- Records views (not in stealth, never for the author), advances
-- read state monotonically, returns the final state as jsonb.
create or replace function public.flash_mark_stories_read(
  p_max_story uuid default null,
  p_author uuid default null,
  p_chat uuid default null,
  p_max_seq bigint default null,
  p_story_ids uuid[] default null)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_me uuid := auth.uid();
  v_stealth boolean;
  v_author uuid := p_author;
  v_chat uuid := p_chat;
  v_max_seq bigint := p_max_seq;
  v_mark record;
  v_state record;
begin
  if v_me is null then
    raise exception 'AUTH_KEY_UNREGISTERED';
  end if;
  select coalesce(p.story_stealth_until > now(), false)
    into v_stealth
    from public.profiles p where p.id = v_me;
  v_stealth := coalesce(v_stealth, false);

  if p_story_ids is not null and cardinality(p_story_ids) > 0 then
    -- Exact set: only stories the caller may actually view.
    if not v_stealth then
      insert into public.story_views (story_id, viewer_id, viewed_at)
      select s.id, v_me, now()
        from public.stories s
       where s.id = any(p_story_ids)
         and s.author_id <> v_me
         and public.can_view_story(s.id)
      on conflict (story_id, viewer_id) do nothing;
    end if;
    -- Advance each touched peer's mark to its newest viewed story.
    for v_mark in
      select s.author_id, s.chat_id,
             max(s.created_at) as max_created, max(s.seq) as max_seq
        from public.stories s
       where s.id = any(p_story_ids)
         and public.can_view_story(s.id)
       group by s.author_id, s.chat_id
    loop
      insert into public.story_read_state as r
        (viewer_id, author_id, chat_id, max_story_created_at,
         max_read_seq, updated_at)
      values (v_me,
              coalesce((select c.owner_id from public.chats c
                         where c.id = v_mark.chat_id),
                       v_mark.author_id),
              v_mark.chat_id, v_mark.max_created, v_mark.max_seq, now())
      on conflict (viewer_id, author_id,
                   coalesce(chat_id,
                     '00000000-0000-0000-0000-000000000000'::uuid))
      do update set max_story_created_at =
                      greatest(r.max_story_created_at,
                               excluded.max_story_created_at),
                    max_read_seq =
                      greatest(r.max_read_seq, excluded.max_read_seq),
                    updated_at = now();
    end loop;
    select r.author_id, r.chat_id, r.max_story_created_at,
           r.max_read_seq
      into v_state
      from public.story_read_state r
     where r.viewer_id = v_me
     order by r.updated_at desc
     limit 1;
    return jsonb_build_object(
      'author_id', v_state.author_id, 'chat_id', v_state.chat_id,
      'max_story_created_at', v_state.max_story_created_at,
      'max_read_seq', coalesce(v_state.max_read_seq, 0),
      'stealth', v_stealth);
  end if;

  if p_max_story is not null then
    select s.author_id, s.chat_id, s.seq
      into v_author, v_chat, v_max_seq
      from public.stories s where s.id = p_max_story;
    if not found then
      raise exception 'STORY_ID_INVALID';
    end if;
  end if;
  if v_max_seq is null or (v_author is null and v_chat is null) then
    raise exception 'STORY_ID_INVALID';
  end if;

  -- The mark itself must be viewable (or my own peer): a blocked or
  -- privacy-removed viewer records nothing and learns nothing.
  select max(s.created_at) as max_created, max(s.seq) as max_seq
    into v_mark
    from public.stories s
   where s.seq <= v_max_seq
     and ((v_chat is not null and s.chat_id = v_chat)
          or (v_chat is null and s.chat_id is null
              and s.author_id = v_author))
     and public.can_view_story(s.id);
  if v_mark.max_seq is null then
    raise exception 'STORY_NOT_VIEWABLE';
  end if;

  if not v_stealth then
    insert into public.story_views (story_id, viewer_id, viewed_at)
    select s.id, v_me, now()
      from public.stories s
     where s.seq <= v_max_seq
       and ((v_chat is not null and s.chat_id = v_chat)
            or (v_chat is null and s.chat_id is null
                and s.author_id = v_author))
       and s.author_id <> v_me
       and public.can_view_story(s.id)
    on conflict (story_id, viewer_id) do nothing;
  end if;

  insert into public.story_read_state as r
    (viewer_id, author_id, chat_id, max_story_created_at,
     max_read_seq, updated_at)
  values (v_me,
          coalesce((select c.owner_id from public.chats c
                     where c.id = v_chat), v_author),
          v_chat, v_mark.max_created, v_mark.max_seq, now())
  on conflict (viewer_id, author_id,
               coalesce(chat_id,
                 '00000000-0000-0000-0000-000000000000'::uuid))
  do update set max_story_created_at =
                  greatest(r.max_story_created_at,
                           excluded.max_story_created_at),
                max_read_seq =
                  greatest(r.max_read_seq, excluded.max_read_seq),
                updated_at = now()
  returning r.author_id, r.chat_id, r.max_story_created_at,
            r.max_read_seq into v_state;

  return jsonb_build_object(
    'author_id', v_state.author_id, 'chat_id', v_state.chat_id,
    'max_story_created_at', v_state.max_story_created_at,
    'max_read_seq', coalesce(v_state.max_read_seq, 0),
    'stealth', v_stealth);
end
$function$;

revoke all on function public.flash_mark_stories_read(
  uuid, uuid, uuid, bigint, uuid[]) from public, anon;
grant execute on function public.flash_mark_stories_read(
  uuid, uuid, uuid, bigint, uuid[]) to authenticated;

-- ---------- 5. Realtime ----------
do $$
declare t text;
begin
  foreach t in array array['story_views', 'story_read_state',
                           'story_reactions'] loop
    if not exists (
      select 1 from pg_publication_tables
       where pubname = 'supabase_realtime'
         and schemaname = 'public' and tablename = t
    ) then
      execute format(
        'alter publication supabase_realtime add table public.%I', t);
    end if;
  end loop;
end $$;
