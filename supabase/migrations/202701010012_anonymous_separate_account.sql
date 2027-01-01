-- Anonymous (+888) login must enter a SEPARATE account keyed by the
-- number, never the ordinary account that owns the collectible.
-- The code still goes to the asset owner's Flash Messenger chat.
-- ensure_anonymous_account creates (once) the number's own auth user
-- + profile + phone identity; start_phone_verification then puts
-- THAT user in the session, so the existing phone-login exchange
-- signs into the separate account. Add Account isolation: the new
-- slot gets its own session/user, no data mixing with the owner.

create or replace function public.ensure_anonymous_account(p_number text)
returns uuid
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_hash text := public.hash_secret(p_number);
  v_user uuid;
  v_email text := 'phone-' || substr(v_hash, 1, 32)
                  || '@phone.flashmessenger.app';
begin
  select user_id into v_user from public.phone_identities
   where phone_hash = v_hash;
  if v_user is not null then
    return v_user;
  end if;
  select id into v_user from auth.users where email = v_email;
  if v_user is null then
    v_user := gen_random_uuid();
    insert into auth.users (
      instance_id, id, aud, role, email, encrypted_password,
      email_confirmed_at, raw_app_meta_data, raw_user_meta_data,
      created_at, updated_at, confirmation_token, recovery_token,
      email_change_token_new, email_change, phone_change,
      phone_change_token, email_change_token_current,
      reauthentication_token)
    values (
      '00000000-0000-0000-0000-000000000000', v_user,
      'authenticated', 'authenticated', v_email,
      crypt(gen_random_uuid()::text, gen_salt('bf')),
      now(), '{"provider":"phone","providers":["phone"]}'::jsonb,
      '{}'::jsonb, now(), now(), '', '', '', '', '', '', '', '');
    insert into auth.identities (
      id, user_id, identity_data, provider, provider_id,
      last_sign_in_at, created_at, updated_at)
    values (
      gen_random_uuid(), v_user,
      jsonb_build_object('sub', v_user::text, 'email', v_email),
      'email', v_user::text, now(), now(), now())
    on conflict do nothing;
  end if;
  insert into public.profiles (id, display_name)
  values (v_user, '')
  on conflict (id) do nothing;
  insert into public.phone_identities (user_id, phone_hash)
  values (v_user, v_hash)
  on conflict (phone_hash) do nothing;
  select user_id into v_user from public.phone_identities
   where phone_hash = v_hash;
  return v_user;
end
$function$;

revoke all on function public.ensure_anonymous_account(text)
  from public, anon, authenticated;

-- Patch start_phone_verification: session user = separate account,
-- code message still to the asset owner.
do $do$
declare v_def text;
begin
  select pg_get_functiondef(p.oid) into v_def
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public'
    and proname = 'start_phone_verification'
    and pg_get_function_identity_arguments(p.oid) = 'p_phone text, p_app_target text';
  if v_def is not null
     and position('ensure_anonymous_account' in v_def) = 0 then
    v_def := replace(v_def,
      'v_target, v_owner, now() + interval ''10 minutes'')',
      'v_target, public.ensure_anonymous_account(v_phone),'
      || ' now() + interval ''10 minutes'')');
    -- The insert above is split across lines in the stored def;
    -- fall back to the exact stored fragment if needed.
    if position('ensure_anonymous_account' in v_def) = 0 then
      v_def := replace(v_def,
        'v_owner, now() + interval ''10 minutes'')',
        'public.ensure_anonymous_account(v_phone),'
        || ' now() + interval ''10 minutes'')');
    end if;
    execute v_def;
  end if;
end
$do$;

-- Verify: number must still be owned (by anyone) and the session
-- user must be the number's separate account, not the owner check
-- that forced the ordinary account.
create or replace function public.verify_anonymous_login_code(
  p_session uuid, p_code text)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_s public.phone_verification_sessions%rowtype;
  v_code text := regexp_replace(coalesce(p_code, ''), '[^0-9]', '', 'g');
begin
  select * into v_s from public.phone_verification_sessions
   where id = p_session for update;
  if not found or v_s.channel <> 'flash_messenger'
     or v_s.status <> 'pending' or v_s.expires_at < now() then
    return jsonb_build_object('status', 'expired');
  end if;
  if not exists (select 1 from public.anonymous_numbers n
                  where public.hash_secret(n.number) = v_s.phone_hash
                    and n.status = 'owned'
                    and n.owner_id is not null) then
    update public.phone_verification_sessions
       set status = 'cancelled' where id = p_session;
    return jsonb_build_object('status', 'expired');
  end if;
  if v_s.code_hash <> public.hash_secret(v_code) then
    update public.phone_verification_sessions
       set attempts = attempts + 1,
           status = case when attempts + 1 >= max_attempts
                         then 'cancelled' else status end
     where id = p_session;
    return jsonb_build_object('status', 'invalid',
      'attempts_left',
      greatest(0, v_s.max_attempts - v_s.attempts - 1));
  end if;
  update public.phone_verification_sessions
     set status = 'verified', verified_at = now(),
         attempts = attempts + 1
   where id = p_session;
  return jsonb_build_object('status', 'verified');
end
$function$;
