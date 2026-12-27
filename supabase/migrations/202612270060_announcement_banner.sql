-- Flash X announcement banner (2026-12-27). Telegram Supabase
-- iupoiaczrjmuuiqawziy only. Found dormant: announcements table
-- + Admin إعلان رسمي send (admin_announce) + realtime, but the
-- client never displayed them. This wires that same send into a
-- small banner under Search Chats: target, audience, schedule,
-- expiry, dismiss + daily frequency cap, view/click stats.
alter table public.announcements
  add column if not exists target_kind text not null default 'none',
  add column if not exists target_username text,
  add column if not exists target_url text,
  add column if not exists avatar_url text,
  add column if not exists enabled boolean not null default true,
  add column if not exists audience text not null default 'all',
  add column if not exists starts_at timestamptz,
  add column if not exists ends_at timestamptz,
  add column if not exists dismissible boolean not null default true,
  add column if not exists max_views_per_day int not null default 0,
  add column if not exists views_count bigint not null default 0,
  add column if not exists clicks_count bigint not null default 0,
  add column if not exists updated_at timestamptz not null default now();

create table if not exists public.announcement_events (
  id uuid primary key default gen_random_uuid(),
  announcement_id uuid not null references public.announcements(id)
    on delete cascade,
  user_id uuid not null,
  kind text not null check (kind in ('view','click','dismiss')),
  day date not null default current_date,
  created_at timestamptz not null default now()
);
create index if not exists announcement_events_user_idx
  on public.announcement_events(user_id, announcement_id, kind, day);
alter table public.announcement_events enable row level security;
drop policy if exists announcement_events_own on public.announcement_events;
create policy announcement_events_own on public.announcement_events
  for select to authenticated using (user_id = auth.uid());

create or replace function public.admin_announcement_save(
  p_id uuid, p_title text, p_body text, p_target_kind text,
  p_target_username text, p_target_url text, p_audience text,
  p_enabled boolean, p_dismissible boolean,
  p_starts_in_hours int, p_ends_in_hours int,
  p_max_views_per_day int)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare v_id uuid; v_kind text := coalesce(p_target_kind, 'none');
  v_user text := lower(trim(both ' @' from coalesce(p_target_username, '')));
begin
  perform public.admin_assert();
  if char_length(trim(coalesce(p_title, ''))) < 1
     or char_length(trim(coalesce(p_body, ''))) < 1 then
    raise exception 'empty_announcement';
  end if;
  if v_kind not in ('none','channel','user','bot','group','url') then
    raise exception 'bad_announcement_target';
  end if;
  if v_kind in ('channel','user','bot','group') then
    if v_user !~ '^[a-z][a-z0-9_]{2,31}$'
       or not exists (select 1 from public.profiles
                       where lower(username) = v_user)
          and not exists (select 1 from public.chats
                           where lower(username) = v_user)
          and not exists (select 1 from public.bots
                           where lower(username) = v_user) then
      raise exception 'announcement_target_not_found';
    end if;
  end if;
  if v_kind = 'url' and coalesce(p_target_url, '') !~ '^https://' then
    raise exception 'bad_announcement_url';
  end if;
  if coalesce(p_audience, 'all') not in ('all','free','premium') then
    raise exception 'bad_announcement_audience';
  end if;
  if p_id is null then
    insert into public.announcements(title, body, created_by,
      target_kind, target_username, target_url, audience, enabled,
      dismissible, starts_at, ends_at, max_views_per_day)
    values (trim(p_title), trim(p_body), auth.uid(), v_kind,
      nullif(v_user, ''), nullif(trim(coalesce(p_target_url,'')), ''),
      coalesce(p_audience, 'all'), coalesce(p_enabled, true),
      coalesce(p_dismissible, true),
      case when coalesce(p_starts_in_hours,0) > 0
           then now() + make_interval(hours => p_starts_in_hours) end,
      case when coalesce(p_ends_in_hours,0) > 0
           then now() + make_interval(hours => p_ends_in_hours) end,
      greatest(coalesce(p_max_views_per_day, 0), 0))
    returning id into v_id;
  else
    update public.announcements set
      title = trim(p_title), body = trim(p_body),
      target_kind = v_kind, target_username = nullif(v_user, ''),
      target_url = nullif(trim(coalesce(p_target_url,'')), ''),
      audience = coalesce(p_audience, 'all'),
      enabled = coalesce(p_enabled, true),
      dismissible = coalesce(p_dismissible, true),
      starts_at = case when coalesce(p_starts_in_hours,0) > 0
           then now() + make_interval(hours => p_starts_in_hours)
           else starts_at end,
      ends_at = case when coalesce(p_ends_in_hours,0) > 0
           then now() + make_interval(hours => p_ends_in_hours)
           else ends_at end,
      max_views_per_day = greatest(coalesce(p_max_views_per_day, 0), 0),
      updated_at = now()
     where id = p_id returning id into v_id;
    if v_id is null then raise exception 'announcement_not_found'; end if;
  end if;
  perform public.admin_audit('announcement_save', 'announcement',
    v_id::text, jsonb_build_object('title', p_title));
  return jsonb_build_object('id', v_id);
end $function$;

create or replace function public.admin_announcement_set_enabled(
  p_id uuid, p_enabled boolean)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
begin
  perform public.admin_assert();
  update public.announcements
     set enabled = coalesce(p_enabled, true), updated_at = now()
   where id = p_id;
  if not found then raise exception 'announcement_not_found'; end if;
  return jsonb_build_object('ok', true);
end $function$;

-- Banner for me: newest active announcement matching audience,
-- schedule, not dismissed, under the daily view cap. Target
-- avatar/title resolved from the real channel/user/bot/group.
create or replace function public.flash_announcement_banner()
returns jsonb
language plpgsql
stable security definer
set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); a public.announcements%rowtype;
  v_premium boolean; v_avatar text; v_target_title text;
begin
  if v_me is null then return null; end if;
  select coalesce(is_premium, false)
         and (premium_until is null or premium_until > now())
         or role = 'owner'
    into v_premium from public.profiles where id = v_me;
  select * into a from public.announcements an
   where an.enabled
     and (an.starts_at is null or an.starts_at <= now())
     and (an.ends_at is null or an.ends_at > now())
     and (an.audience = 'all'
          or (an.audience = 'premium' and coalesce(v_premium,false))
          or (an.audience = 'free' and not coalesce(v_premium,false)))
     and not exists (select 1 from public.announcement_events e
                      where e.announcement_id = an.id
                        and e.user_id = v_me and e.kind = 'dismiss')
     and (an.max_views_per_day <= 0
          or (select count(*) from public.announcement_events e
               where e.announcement_id = an.id and e.user_id = v_me
                 and e.kind = 'view' and e.day = current_date)
             < an.max_views_per_day)
   order by an.created_at desc limit 1;
  if not found then return null; end if;
  if a.target_username is not null then
    select avatar_url, title into v_avatar, v_target_title
      from public.chats where lower(username) = a.target_username
      limit 1;
    if v_target_title is null then
      select avatar_url, coalesce(nullif(display_name,''), username)
        into v_avatar, v_target_title
        from public.profiles where lower(username) = a.target_username
        limit 1;
    end if;
    if v_target_title is null then
      select photo_url, coalesce(nullif(display_name,''), username)
        into v_avatar, v_target_title
        from public.bots where lower(username) = a.target_username
        limit 1;
    end if;
  end if;
  return jsonb_build_object(
    'id', a.id, 'title', a.title, 'body', a.body,
    'target_kind', a.target_kind,
    'target_username', a.target_username,
    'target_url', a.target_url,
    'target_title', v_target_title,
    'avatar_url', coalesce(a.avatar_url, v_avatar),
    'dismissible', a.dismissible);
end $function$;

create or replace function public.flash_announcement_event(
  p_id uuid, p_kind text)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare v_me uuid := auth.uid();
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  if p_kind not in ('view','click','dismiss') then
    raise exception 'bad_announcement_event';
  end if;
  if not exists (select 1 from public.announcements where id = p_id) then
    raise exception 'announcement_not_found';
  end if;
  -- One view row per user per day keeps stats + cap honest.
  if p_kind = 'view' and exists (
      select 1 from public.announcement_events
       where announcement_id = p_id and user_id = v_me
         and kind = 'view' and day = current_date) then
    return jsonb_build_object('ok', true, 'duplicate', true);
  end if;
  insert into public.announcement_events(announcement_id, user_id, kind)
  values (p_id, v_me, p_kind);
  if p_kind = 'view' then
    update public.announcements
       set views_count = views_count + 1 where id = p_id;
  elsif p_kind = 'click' then
    update public.announcements
       set clicks_count = clicks_count + 1 where id = p_id;
  end if;
  return jsonb_build_object('ok', true, 'duplicate', false);
end $function$;
