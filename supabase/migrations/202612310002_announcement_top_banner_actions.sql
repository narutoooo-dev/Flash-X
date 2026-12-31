-- Announcement top-banner actions (2026-12-31): the official
-- announcement renders in the exact original top banner
-- (DialogsHintCell) and Admin picks the tap destination from a
-- ready list, including original in-app sections (profile, edit
-- profile, saved, contacts, calls, settings sections, gifts
-- exactly like the original gift banner). No typed keys.
create or replace function public.admin_announcement_save(
  p_id uuid default null, p_title text default '',
  p_body text default '', p_target_kind text default 'none',
  p_target_username text default '', p_target_url text default '',
  p_audience text default 'all',
  p_enabled boolean default true, p_dismissible boolean default true,
  p_starts_in_hours int default 0, p_ends_in_hours int default 0,
  p_max_views_per_day int default 0)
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
  if v_kind not in ('none','channel','user','bot','group','url',
      'auction','reserved','premium_username','premium','stars',
      'gifts','marketplace','wallet','ads','settings','profile',
      'edit_profile','saved','contacts','calls','notifications',
      'privacy','data_storage','appearance','folders','devices',
      'language','stickers') then
    raise exception 'bad_announcement_target';
  end if;
  if v_kind in ('channel','user','bot','group','auction',
                'reserved','premium_username') then
    if v_user !~ '^[a-z][a-z0-9_]{2,31}$'
       or not exists (select 1 from public.profiles
                       where lower(username) = v_user)
          and not exists (select 1 from public.chats
                           where lower(username) = v_user)
          and not exists (select 1 from public.bots
                           where lower(username) = v_user)
          and not exists (select 1 from public.premium_usernames
                           where username = v_user) then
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
      case when v_kind in ('channel','user','bot','group','auction',
                'reserved','premium_username')
           then nullif(v_user, '') end,
      case when v_kind = 'url'
           then nullif(trim(coalesce(p_target_url,'')), '') end,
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
      target_kind = v_kind,
      target_username = case when v_kind in ('channel','user','bot',
                'group','auction','reserved','premium_username')
           then nullif(v_user, '') end,
      target_url = case when v_kind = 'url'
           then nullif(trim(coalesce(p_target_url,'')), '') end,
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
