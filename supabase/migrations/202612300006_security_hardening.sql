-- 202612300006_security_hardening
-- Flash X final overnight round 2026-12-30, base flash-server c42d80d.
-- Merged from full-audit core 202612300001_core_audit_hardening +
-- server 202612300101_fullaudit_security, integrator-reviewed:
--  * profiles_public was an owner-rights view (no security_invoker)
--    with anon INSERT/UPDATE/DELETE/TRUNCATE: anyone holding the
--    publishable key could write profiles as the view owner,
--    bypassing RLS. No client/Admin code reads this view
--    (verified in head sources). Now invoker-rights, read-only,
--    authenticated-only.
--  * authenticated could SELECT phone_hash / recovery_email /
--    restriction_reason for EVERY profile (profiles_read = true).
--    Client PROFILE_SAFE_SELECT and Admin profile selects never
--    name these columns; RPCs that need them are SECURITY DEFINER.
--    share_theme is deliberately NOT revoked: FlashThemes reads it
--    directly (select=share_theme on profiles/chats) and it is the
--    intended shared-theme payload, not a secret.
--  * anon could EXECUTE 298 functions (incl. every admin_* RPC,
--    relying only on internal checks) and held TRUNCATE /
--    REFERENCES / TRIGGER (never RLS-gated) plus INSERT/UPDATE/
--    DELETE grants on nearly every table. Authenticated holds
--    explicit EXECUTE on every function it can call today
--    (verified: 0 via PUBLIC only), so revoking PUBLIC/anon
--    changes nothing for signed-in users or Admin. Pre-auth
--    allowlist keeps phone verification, 2SV login, public link
--    preview, username resolution, public config, business-link
--    resolution and the RLS policy helpers anon policies call.
--    anon INSERT on crash_reports stays (pre-login crash path).
--  * Pinned-dialog order + dialog unread marks server half
--    (core audit): additive column/RPCs, own rows only,
--    authenticated-only. Client wiring is a later round; these
--    RPCs are unused until then and cannot regress anything.
-- No data deletion, no balance change, no screen change.

begin;

-- 1) Pinned-dialog order persistence (original chat-list surface).
alter table public.chat_members
  add column if not exists pinned_order integer;

create index if not exists chat_members_pinned_order_idx
  on public.chat_members (user_id, folder_id, is_pinned, pinned_order);

create or replace function public.flash_reorder_pinned(
  p_chat_ids uuid[], p_folder_id integer default 0)
returns void
language plpgsql
security definer
set search_path to 'public'
as $$
declare
  v_uid uuid := auth.uid();
begin
  if v_uid is null then
    raise exception 'not authenticated' using errcode = '42501';
  end if;
  update public.chat_members cm
     set pinned_order = ord.pos,
         is_pinned = true
    from unnest(coalesce(p_chat_ids, '{}'::uuid[]))
           with ordinality as ord(chat_id, pos)
   where cm.chat_id = ord.chat_id
     and cm.user_id = v_uid;
end;
$$;

create or replace function public.flash_dialog_unread_marks()
returns table (chat_id uuid, chat_type text, other_user_id uuid)
language sql
stable
security definer
set search_path to 'public'
as $$
  select cm.chat_id,
         c.type,
         case when c.type = 'direct' then (
           select m.user_id from public.chat_members m
            where m.chat_id = cm.chat_id
              and m.user_id <> auth.uid()
            limit 1)
         end
    from public.chat_members cm
    join public.chats c on c.id = cm.chat_id
   where cm.user_id = auth.uid()
     and coalesce(cm.is_unread_marked, false);
$$;

revoke execute on function public.flash_reorder_pinned(uuid[], integer)
  from public, anon;
revoke execute on function public.flash_dialog_unread_marks()
  from public, anon;
grant execute on function public.flash_reorder_pinned(uuid[], integer)
  to authenticated;
grant execute on function public.flash_dialog_unread_marks()
  to authenticated;

-- 2) profiles_public: invoker-rights, read-only, authenticated-only.
alter view public.profiles_public set (security_invoker = true);
revoke all on table public.profiles_public from anon, authenticated;
grant select on table public.profiles_public to authenticated;

-- 3) Sensitive profile columns: no direct SELECT for anon or
-- authenticated (own recovery email / restriction reason reach the
-- client through SECURITY DEFINER bootstrap RPCs, as today).
revoke select (phone_hash, recovery_email,
               recovery_email_verified_at, restriction_reason)
  on public.profiles from anon, authenticated;
-- Privacy-gated in RPCs; direct anon table read bypassed it.
-- Authenticated keeps birthday/business (PROFILE_SAFE_SELECT
-- names them) until the client moves them behind an RPC.
revoke select (birthday, business, role, is_banned,
               last_seen_at, premium_until)
  on public.profiles from anon;

-- 4) Table privileges: TRUNCATE/REFERENCES/TRIGGER are never
-- RLS-gated; anon writes were gated only by policy. Remove both.
-- anon SELECT stays (RLS-gated; app_config/lang packs are public
-- reads by design) and anon INSERT on crash_reports stays.
do $$
declare r record;
begin
  for r in
    select tablename from pg_tables where schemaname = 'public'
  loop
    execute format(
      'revoke truncate, references, trigger on table public.%I '
      'from anon, authenticated', r.tablename);
    execute format(
      'revoke insert, update, delete on table public.%I from anon',
      r.tablename);
  end loop;
end $$;

grant insert on table public.crash_reports to anon;

-- 5) Function execution: authenticated-only except pre-auth
-- allowlist. Allowlist entries keep exactly the anon access they
-- have today; nothing is widened.
do $$
declare
  r record;
  v_allow text[] := array[
    -- phone verification + 2SV login (session/code checked inside)
    'start_phone_verification','check_phone_verification',
    'flash_2sv_get_password_login','flash_2sv_check_login',
    'flash_2sv_recover_password',
    -- public web preview / username resolution / public config
    'flash_link_preview','resolve_username',
    'collectible_username_info','flash_announcement_banner',
    'miniapp_config','miniapp_enabled','resolve_business_chat_link',
    -- RLS policy helpers (must run for anon/public-role policies)
    'is_chat_member','is_chat_admin','is_owner_or_admin',
    'can_read_chat','can_read_message','community_can_view',
    'community_is_participant','community_manage_right',
    'can_view_story','story_privacy_contact',
    'flash_story_album_visible','flash_story_in_visible_album'
  ];
begin
  for r in
    select p.oid::regprocedure as sig, p.proname
      from pg_proc p
     where p.pronamespace = 'public'::regnamespace
  loop
    if r.proname = any (v_allow) then
      execute format('revoke execute on function %s from public', r.sig);
      execute format('grant execute on function %s to anon, authenticated',
                     r.sig);
    else
      execute format(
        'revoke execute on function %s from public, anon', r.sig);
    end if;
  end loop;
end $$;

-- 6) Future objects must not silently reopen the above.
-- (Authenticated default EXECUTE/table grants stay, so future
-- migrations keep working for signed-in users and Admin.)
alter default privileges in schema public
  revoke execute on functions from public, anon;
alter default privileges in schema public
  revoke truncate, references, trigger on tables
  from anon, authenticated;
alter default privileges in schema public
  revoke insert, update, delete on tables from anon;

commit;
