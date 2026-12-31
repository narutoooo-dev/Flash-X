-- Username check + profile photo link (2026-12-31):
-- The original Username screen showed every name as taken and a
-- profile photo uploaded to storage never linked to the profile.
-- Both now go through single server RPCs keyed by auth.uid():
-- no client-side multi-query guessing, no client-supplied user id
-- that can mismatch the session account.

create or replace function public.check_username_available(
  p_username text)
returns text
language plpgsql
stable
security definer
set search_path to 'public'
as $function$
declare
  v_user text := lower(trim(both ' @' from coalesce(p_username, '')));
  v_me uuid := auth.uid();
begin
  if v_user !~ '^[a-z][a-z0-9_]{2,31}$' then
    return 'invalid';
  end if;
  -- My own primary/additional usernames are mine, not taken:
  -- the original screen checks the current name on open.
  if v_me is not null and (
       exists (select 1 from public.profiles
                where id = v_me and lower(username) = v_user)
       or exists (select 1 from public.premium_usernames
                   where username = v_user and owner_id = v_me
                     and status = 'owned')) then
    return 'available';
  end if;
  if v_user in ('botfather', 'stickers') then
    return 'occupied';
  end if;
  if exists (select 1 from public.profiles
              where lower(username) = v_user
                and deleted_at is null)
     or exists (select 1 from public.chats
                 where lower(username) = v_user)
     or exists (select 1 from public.bots
                 where lower(username) = v_user) then
    return 'occupied';
  end if;
  if exists (select 1 from public.premium_usernames
              where username = v_user
                and (status = 'auction'
                     or (status = 'available'
                         and coalesce(price_stars, 0) > 0))) then
    return 'purchase_available';
  end if;
  if exists (select 1 from public.premium_usernames
              where username = v_user) then
    return 'occupied';
  end if;
  if char_length(v_user) < 5 then
    return 'invalid';
  end if;
  return 'available';
end $function$;

revoke all on function public.check_username_available(text)
  from public, anon;
grant execute on function public.check_username_available(text)
  to authenticated;

create or replace function public.set_my_profile_photo(
  p_path text default null,
  p_fallback boolean default false,
  p_video_path text default null,
  p_video_start_ts double precision default null)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_me uuid := auth.uid();
  v_path text := nullif(trim(coalesce(p_path, '')), '');
  v_video text := nullif(trim(coalesce(p_video_path, '')), '');
  v_profile public.profiles;
begin
  if v_me is null then
    raise exception 'not_authenticated';
  end if;
  -- The object must live under the caller's own avatars folder
  -- (same rule storage RLS enforces on upload).
  if v_path is not null
     and split_part(v_path, '/', 1) <> v_me::text then
    raise exception 'photo_path_forbidden';
  end if;
  if v_video is not null
     and split_part(v_video, '/', 1) <> v_me::text then
    raise exception 'photo_path_forbidden';
  end if;
  if coalesce(p_fallback, false) then
    update public.profiles
       set fallback_avatar_url = v_path
     where id = v_me
     returning * into v_profile;
  elsif v_video is not null then
    update public.profiles
       set avatar_url = coalesce(v_path, avatar_url),
           avatar_video_url = v_video,
           avatar_video_start_ts = p_video_start_ts
     where id = v_me
     returning * into v_profile;
  else
    update public.profiles
       set avatar_url = v_path,
           avatar_video_url = case when v_path is null
                                   then null else avatar_video_url end
     where id = v_me
     returning * into v_profile;
  end if;
  if v_profile.id is null then
    raise exception 'profile_not_found';
  end if;
  return to_jsonb(v_profile) - 'phone_hash' - 'recovery_email'
         - 'recovery_email_verified_at' - 'restriction_reason';
end $function$;

revoke all on function public.set_my_profile_photo(
  text, boolean, text, double precision) from public, anon;
grant execute on function public.set_my_profile_photo(
  text, boolean, text, double precision) to authenticated;
