-- New-device login confirmation, original behaviour: a fresh login
-- while another session is active starts UNCONFIRMED; existing
-- devices get the original UnconfirmedAuth banner (Yes/No) via
-- getAuthorizations; Yes confirms, No terminates that session.
-- Auto-confirm after the original authorization_autoconfirm_period
-- (604800s = 7 days). An unconfirmed session younger than 24h
-- cannot terminate other sessions (original restriction).

do $do$
declare v_def text;
begin
  select pg_get_functiondef(p.oid) into v_def
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and proname = 'register_my_session';
  if v_def is not null
     and position('set confirmed = false' in v_def) = 0 then
    v_def := replace(v_def,
      'v_chat := public.flash_official_chat(v_uid);',
      'update public.user_sessions set confirmed = false'
      || ' where id = v_row.id;'
      || chr(10) || '  v_chat := public.flash_official_chat(v_uid);');
    execute v_def;
  end if;
end
$do$;

create or replace function public.confirm_my_session(p_hash bigint)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_uid uuid := auth.uid();
  v_sid uuid := public.flash_current_auth_session();
  v_caller public.user_sessions%rowtype;
begin
  if v_uid is null then raise exception 'not_authenticated'; end if;
  select * into v_caller from public.user_sessions
   where user_id = v_uid and auth_session_id = v_sid
     and revoked_at is null;
  -- Only an already-confirmed (or auto-confirmed by age) device can
  -- confirm a new one; a session cannot confirm itself.
  if not found or (not v_caller.confirmed
      and v_caller.created_at > now() - interval '7 days') then
    return jsonb_build_object('ok', false, 'reason', 'unconfirmed_caller');
  end if;
  update public.user_sessions
     set confirmed = true
   where user_id = v_uid and hash = p_hash
     and auth_session_id <> v_sid and revoked_at is null;
  return jsonb_build_object('ok', found);
end
$function$;

revoke all on function public.confirm_my_session(bigint) from public, anon;
grant execute on function public.confirm_my_session(bigint) to authenticated;

-- Auto-confirm after 7 days, applied on read.
do $do$
declare v_def text;
begin
  select pg_get_functiondef(p.oid) into v_def
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and proname = 'list_my_sessions';
  if v_def is not null
     and position('autoconfirm' in v_def) = 0 then
    v_def := replace(v_def,
      'if v_uid is null then raise exception ''not_authenticated''; end if;',
      'if v_uid is null then raise exception ''not_authenticated''; end if;'
      || chr(10)
      || '  -- autoconfirm after authorization_autoconfirm_period (7d)'
      || chr(10)
      || '  update public.user_sessions set confirmed = true'
      || ' where user_id = v_uid and not confirmed'
      || ' and created_at < now() - interval ''7 days'';');
    execute v_def;
  end if;
end
$do$;
