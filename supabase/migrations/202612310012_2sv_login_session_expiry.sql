-- 2SV login FLASH_ERROR root fix (2026-12-31).
--
-- A bot-verified phone session lives 10 minutes from creation.
-- For a Two-Step Verification account the user still has to read
-- the hint, type the password (SRP PBKDF2 on a low-end phone) or
-- go through recovery-email screens inside that same window; when
-- it lapsed, phone-login answered not_verified, the client retried
-- the identical exchange and finally showed raw FLASH_ERROR on the
-- original password screen although the password was correct.
--
-- The session id + code are already the credential for these RPCs
-- (flash_2sv_login_user re-checks status, expiry and code hash),
-- so issuing the SRP challenge and passing the proof each extend
-- the session by 10 minutes from now. Nothing is extended for an
-- unverified, expired or wrong-code session, and no other login
-- behaviour changes.

create or replace function public.flash_2sv_get_password_login(
  p_session uuid, p_code text)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'extensions'
as $function$
declare v_user uuid := public.flash_2sv_login_user(p_session, p_code);
begin
  if v_user is null then
    return jsonb_build_object('status', 'session_invalid');
  end if;
  -- The original password screen is about to open: give the user
  -- a full window to type the password / use recovery.
  update public.phone_verification_sessions
     set expires_at = greatest(expires_at, now() + interval '10 minutes')
   where id = p_session;
  return jsonb_build_object('status', 'ok')
    || public.flash_2sv_password_payload(v_user);
end $function$;

create or replace function public.flash_2sv_check_login(
  p_session uuid, p_code text, p_srp_id bigint, p_a text, p_m1 text)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'extensions'
as $function$
declare
  v_user uuid := public.flash_2sv_login_user(p_session, p_code);
  v_status text;
begin
  if v_user is null then
    return jsonb_build_object('status', 'session_invalid');
  end if;
  if not exists (select 1 from public.two_step_passwords
                  where user_id = v_user) then
    -- No password set (raced with a disable): nothing to prove.
    update public.phone_verification_sessions
       set two_step_passed_at = now(),
           expires_at = greatest(expires_at,
                                 now() + interval '10 minutes')
     where id = p_session;
    return jsonb_build_object('status', 'ok');
  end if;
  v_status := public.flash_2sv_verify(v_user, p_srp_id,
    decode(coalesce(p_a, ''), 'hex'), decode(coalesce(p_m1, ''), 'hex'));
  if v_status = 'ok' then
    -- Proof passed: the phone-login exchange that follows must
    -- not die of session expiry between proof and exchange.
    update public.phone_verification_sessions
       set two_step_passed_at = now(),
           expires_at = greatest(expires_at,
                                 now() + interval '10 minutes')
     where id = p_session;
  end if;
  return jsonb_build_object('status', v_status);
end $function$;

create or replace function public.flash_2sv_recover_password(
  p_session uuid, p_code text, p_flags integer, p_new_salt1 text,
  p_new_salt2 text, p_new_g integer, p_new_p text,
  p_new_verifier text, p_hint text)
returns jsonb
language plpgsql
security definer
set search_path to 'public', 'extensions'
as $function$
declare
  v_user uuid := public.flash_2sv_login_user(p_session, p_code);
  v_recovery_at timestamptz;
begin
  if v_user is null then
    return jsonb_build_object('status', 'session_invalid');
  end if;
  select two_step_recovery_at into v_recovery_at
    from public.phone_verification_sessions where id = p_session;
  if v_recovery_at is null
     or v_recovery_at < now() - interval '10 minutes' then
    return jsonb_build_object('status', 'recovery_expired');
  end if;
  if coalesce(p_new_verifier, '') = '' then
    -- Reset only (original "reset password" choice): remove 2SV.
    delete from public.two_step_challenges where user_id = v_user;
    delete from public.two_step_passwords where user_id = v_user;
    update public.phone_verification_sessions
       set two_step_passed_at = now(), two_step_recovery_at = null,
           expires_at = greatest(expires_at,
                                 now() + interval '10 minutes')
     where id = p_session;
    return jsonb_build_object('status', 'ok');
  end if;
  if coalesce(p_new_g, 0) <> 3
     or decode(coalesce(p_new_p, ''), 'hex') <> public.flash_2sv_prime()
     or octet_length(decode(coalesce(p_new_salt1, ''), 'hex')) < 32
     or octet_length(decode(coalesce(p_new_salt2, ''), 'hex')) < 16
     or octet_length(decode(coalesce(p_new_verifier, ''), 'hex')) <> 256 then
    return jsonb_build_object('status', 'algo_invalid');
  end if;
  insert into public.two_step_passwords(
    user_id, salt1, salt2, g, p, verifier, hint, pending_email)
  values (v_user, decode(p_new_salt1, 'hex'), decode(p_new_salt2, 'hex'),
          3, public.flash_2sv_prime(), decode(p_new_verifier, 'hex'),
          coalesce(p_hint, ''), null)
  on conflict (user_id) do update set
    salt1 = excluded.salt1, salt2 = excluded.salt2, g = excluded.g,
    p = excluded.p, verifier = excluded.verifier, hint = excluded.hint,
    pending_email = null, failed_attempts = 0, locked_until = null,
    updated_at = now();
  delete from public.two_step_challenges where user_id = v_user;
  update public.phone_verification_sessions
     set two_step_passed_at = now(), two_step_recovery_at = null,
         expires_at = greatest(expires_at,
                               now() + interval '10 minutes')
   where id = p_session;
  return jsonb_build_object('status', 'ok');
end $function$;
