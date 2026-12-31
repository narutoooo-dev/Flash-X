-- Anonymous (+888) number login (2027-01-01).
--
-- Logging in with an owned +888 collectible number used to fall into
-- the normal phone path: the app opened the verification bot and
-- asked the user to share a phone number that does not exist as a
-- SIM, so no code ever arrived. Like Fragment/Telegram, the code is
-- now delivered inside Flash X itself, as a Flash Messenger service
-- message to the number owner's existing account. The code is never
-- returned to the device requesting sign-in: only the owner, reading
-- their Flash Messenger chat, can type it into the original code
-- screen. verify_anonymous_login_code checks it server-side with an
-- attempt cap, then the existing phone-login exchange (and the 2SV
-- gate, when the account has a password) finishes sign-in as the
-- owner account.

create or replace function public.start_phone_verification(
  p_phone text, p_app_target text)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $$
declare
  v_phone text := public.normalize_phone_digits(p_phone);
  v_target text := case when p_app_target in ('main', 'admin', 'beta')
                        then p_app_target else 'main' end;
  v_bot text;
  v_code text;
  v_id uuid;
  v_hash text;
  v_count int;
  v_oldest timestamptz;
  v_owner uuid;
  v_chat uuid;
  v_bot_id uuid;
  v_locale text;
  v_text text;
begin
  if length(v_phone) < 7 or length(v_phone) > 15 then
    return jsonb_build_object('error', 'phone_invalid');
  end if;
  v_hash := public.hash_secret(v_phone);
  select count(*), min(created_at) into v_count, v_oldest
    from public.phone_verification_sessions
   where phone_hash = v_hash
     and created_at > now() - interval '10 minutes';
  if v_count >= 8 then
    return jsonb_build_object('error', 'flood_wait',
      'retry_after_seconds',
      greatest(1, ceil(extract(epoch from
        (v_oldest + interval '10 minutes' - now())))::int));
  end if;
  select count(*), min(created_at) into v_count, v_oldest
    from public.phone_verification_sessions
   where phone_hash = v_hash
     and created_at > now() - interval '1 hour';
  if v_count >= 20 then
    return jsonb_build_object('error', 'flood_wait',
      'retry_after_seconds',
      greatest(1, ceil(extract(epoch from
        (v_oldest + interval '1 hour' - now())))::int));
  end if;
  update public.phone_verification_sessions set status = 'cancelled'
   where phone_hash = v_hash and status = 'pending'
     and app_target = v_target;
  v_code := lpad((floor(random() * 1000000))::int::text, 6, '0');

  -- Anonymous collectible number: code goes to the owner's Flash
  -- Messenger chat, never back to the requesting device.
  if v_phone ~ '^888[0-9]{8}$' then
    select owner_id into v_owner from public.anonymous_numbers
     where number = v_phone and status = 'owned'
       and owner_id is not null;
    if v_owner is null then
      return jsonb_build_object('error',
        'anonymous_number_unavailable');
    end if;
    v_chat := public.flash_official_chat(v_owner);
    select id into v_bot_id from public.bots
     where username = 'flashmessenger';
    if v_chat is null or v_bot_id is null then
      return jsonb_build_object('error', 'bot_not_configured');
    end if;
    insert into public.phone_verification_sessions
      (phone_hash, code_hash, purpose, channel, app_target,
       user_id, expires_at)
    values (v_hash, public.hash_secret(v_code),
            'login', 'flash_messenger', v_target,
            v_owner, now() + interval '10 minutes')
    returning id into v_id;
    select locale into v_locale from public.user_sessions
     where user_id = v_owner and locale is not null
     order by last_active_at desc nulls last limit 1;
    if coalesce(v_locale, '') like 'ar%' then
      v_text := 'رمز تسجيل الدخول: ' || v_code || chr(10) || chr(10)
        || 'استخدم هذا الرمز لتسجيل الدخول برقمك المجهول +'
        || v_phone || '. لا تعطِ هذا الرمز لأي شخص، حتى لو ادّعى '
        || 'أنه من فريق Flash Team.' || chr(10) || chr(10)
        || 'إذا لم تطلب تسجيل الدخول، فتجاهل هذه الرسالة.';
    else
      v_text := 'Login code: ' || v_code || chr(10) || chr(10)
        || 'Use this code to sign in with your anonymous number +'
        || v_phone || '. Do not give this code to anyone, even if '
        || 'they claim to be from the Flash Team.' || chr(10)
        || chr(10)
        || 'If you did not request sign-in, ignore this message.';
    end if;
    insert into public.messages (chat_id, sender_id, sender_bot_id,
        text, kind, media)
    values (v_chat, null, v_bot_id, v_text, 'text',
        jsonb_build_object('flash_kind', 'anonymous_login_code'));
    return jsonb_build_object('session_id', v_id,
      'channel', 'flash_messenger', 'app_target', v_target,
      'expires_at', now() + interval '10 minutes');
  end if;

  select value #>> '{}' into v_bot from public.app_config
   where key = 'telegram_bot_username';
  if v_bot is null or v_bot = '' then
    return jsonb_build_object('error', 'bot_not_configured');
  end if;
  insert into public.phone_verification_sessions
    (phone_hash, code_hash, purpose, channel, app_target, expires_at)
  values (v_hash, public.hash_secret(v_code),
          'login', 'telegram_bot', v_target,
          now() + interval '10 minutes')
  returning id into v_id;
  return jsonb_build_object('session_id', v_id, 'code', v_code,
    'channel', 'telegram_bot',
    'bot_username', v_bot, 'app_target', v_target,
    'expires_at', now() + interval '10 minutes');
end $$;

-- The owner types the code from their Flash Messenger chat into the
-- original code screen; this checks it and marks the session
-- verified for the existing phone-login exchange.
create or replace function public.verify_anonymous_login_code(
  p_session uuid, p_code text)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $$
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
  -- The number must still belong to the same owner at verify time;
  -- a sale/transfer after the code was sent kills the session.
  if not exists (select 1 from public.anonymous_numbers n
                  where public.hash_secret(n.number) = v_s.phone_hash
                    and n.status = 'owned'
                    and n.owner_id = v_s.user_id) then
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
end $$;

revoke all on function public.verify_anonymous_login_code(uuid, text)
  from public;
grant execute on function public.verify_anonymous_login_code(uuid, text)
  to anon, authenticated, service_role;

-- 2SV gate: resolve the login user for an anonymous-number session
-- from the session owner, not from phone_identities (the +888
-- number is a collectible, not the account's real phone identity).
create or replace function public.flash_2sv_login_user(
  p_session uuid, p_code text)
returns uuid
language plpgsql
security definer
set search_path to 'public', 'extensions'
as $$
declare
  v_session public.phone_verification_sessions%rowtype;
  v_user uuid;
begin
  select * into v_session from public.phone_verification_sessions
   where id = p_session;
  if v_session.id is null
     or v_session.status <> 'verified'
     or v_session.expires_at < now()
     or v_session.code_hash <> encode(
          extensions.digest(coalesce(p_code, ''), 'sha256'), 'hex') then
    return null;
  end if;
  if v_session.channel = 'flash_messenger' then
    return v_session.user_id;
  end if;
  select user_id into v_user from public.phone_identities
   where phone_hash = v_session.phone_hash;
  return v_user;
end $$;

-- Signing in with a +888 number must never overwrite the account's
-- real phone number.
create or replace function public.set_my_phone_from_login(p_phone text)
returns boolean
language plpgsql
security definer
set search_path to 'public'
as $$
declare
  v_phone text := public.normalize_phone_digits(p_phone);
  v_old text;
begin
  if auth.uid() is null or length(v_phone) < 7
     or length(v_phone) > 15
     or v_phone ~ '^888[0-9]{8}$' then
    return false;
  end if;
  if not exists (select 1 from public.phone_identities
                  where user_id = auth.uid()
                    and phone_hash = public.hash_secret(v_phone)) then
    return false;
  end if;
  select public.normalize_phone_digits(pp.phone_e164) into v_old
    from public.profile_private pp where pp.user_id = auth.uid();
  insert into public.profile_private(user_id, phone_e164)
  values (auth.uid(), v_phone)
  on conflict (user_id) do update
    set phone_e164 = excluded.phone_e164, updated_at = now();
  if v_old is not null and v_old <> '' and v_old <> v_phone then
    update public.contacts set saved_by_phone = false
     where contact_id = auth.uid() and saved_by_phone;
  end if;
  return true;
end $$;

alter table public.phone_verification_sessions
  drop constraint if exists phone_verification_sessions_channel_check;
alter table public.phone_verification_sessions
  add constraint phone_verification_sessions_channel_check
  check (channel in ('telegram_bot', 'flash_messenger'));
