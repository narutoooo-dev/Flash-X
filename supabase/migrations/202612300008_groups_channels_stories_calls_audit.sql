-- 202612300008_groups_channels_stories_calls_audit
-- Flash X full-audit integration 2026-12-30, base flash-server
-- f945ea6 (13.4.34/Admin 1.24; security 000006 + perf 000007
-- already applied by the overnight round). Project
-- iupoiaczrjmuuiqawziy ONLY. No data deletion: banned-view read
-- gate, owner-only chat delete policy, saved-dialog pins,
-- story stealth, chat admin log (starts empty, no backfill),
-- audited-path indexes.

begin;

-- 1) Banned (view_messages) members kept full read access: the member
--    row stays, is_chat_member() ignores banned_rights, so a banned
--    user still read private group/channel history + realtime.
--    Original: banned = cannot view. Public channels keep the public
--    preview branch (original behaviour for public peers).
create or replace function public.flash_member_banned_view(p_chat uuid, p_user uuid)
returns boolean language sql stable security definer set search_path = public as $$
  select exists (
    select 1 from public.chat_members m
    where m.chat_id = p_chat and m.user_id = p_user
      and coalesce((m.banned_rights ->> 'view_messages')::boolean, false)
      and (coalesce((m.banned_rights ->> 'until_date')::bigint, 0) = 0
           or (m.banned_rights ->> 'until_date')::bigint
              > extract(epoch from now())::bigint));
$$;

create or replace function public.can_read_chat(p_chat uuid)
returns boolean language sql stable security definer set search_path = public as $$
  select public.is_owner_or_admin()
      or exists (select 1 from public.chats c
                 where c.id = p_chat and c.is_public)
      or (public.is_chat_member(p_chat)
          and not public.flash_member_banned_view(p_chat, auth.uid()));
$$;

-- messages_read: same ban gate on the member branch only.
drop policy if exists messages_read on public.messages;
create policy messages_read on public.messages for select to authenticated
using (
  ((expire_at is null) or (expire_at > now()))
  and ((scheduled_at is null) or (scheduled_at <= now())
       or (sender_id = auth.uid()) or public.is_owner())
  and ((sender_id = auth.uid())
       or (public.is_chat_member(chat_id)
           and not public.flash_member_banned_view(chat_id, auth.uid()))
       or public.is_owner()
       or exists (select 1 from public.chats c
                  where c.id = messages.chat_id and c.is_public
                    and c.type = 'channel')
       or (public.is_owner_or_admin() and exists (
             select 1 from public.reports r
             where r.target_message_id = messages.id)))
  and not exists (select 1 from public.message_deletions md
                  where md.message_id = messages.id
                    and md.user_id = auth.uid())
);

-- 2) channels.deleteChannel / messages.deleteChat were fake-success:
--    no DELETE policy on chats, PostgREST matched 0 rows and still
--    answered success. Owner-only delete (original: creator only).
drop policy if exists chats_delete_owner on public.chats;
create policy chats_delete_owner on public.chats for delete to authenticated
using (owner_id = auth.uid() or public.is_owner());

-- 3) Saved Messages sub-dialog pins (original toggleSavedDialogPin /
--    reorderPinnedSavedDialogs had no handler and no storage).
create table if not exists public.saved_dialog_pins (
  owner_id uuid not null references public.profiles(id) on delete cascade,
  peer_kind text not null check (peer_kind in ('self','user','chat','channel')),
  peer_id uuid not null,
  position int not null default 0,
  created_at timestamptz not null default now(),
  primary key (owner_id, peer_kind, peer_id)
);
alter table public.saved_dialog_pins enable row level security;
drop policy if exists saved_dialog_pins_own on public.saved_dialog_pins;
create policy saved_dialog_pins_own on public.saved_dialog_pins
  for all to authenticated
  using (owner_id = auth.uid()) with check (owner_id = auth.uid());

-- 4) Story stealth mode (original Premium): while active, story views
--    by this user are not recorded (past: last 5 min removed by RPC,
--    future: next 25 min not recorded).
alter table public.profiles
  add column if not exists story_stealth_until timestamptz;

create or replace function public.flash_story_stealth(p_past boolean, p_future boolean)
returns timestamptz language plpgsql security definer set search_path = public as $$
declare v_until timestamptz;
begin
  if auth.uid() is null then raise exception 'AUTH_KEY_UNREGISTERED'; end if;
  if p_past then
    delete from public.story_views
     where viewer_id = auth.uid()
       and viewed_at > now() - interval '5 minutes';
  end if;
  v_until := case when p_future then now() + interval '25 minutes' end;
  update public.profiles set story_stealth_until = v_until
   where id = auth.uid();
  return v_until;
end $$;
revoke all on function public.flash_story_stealth(boolean, boolean) from public, anon;
grant execute on function public.flash_story_stealth(boolean, boolean) to authenticated;

-- story_views insert: stealth viewers record nothing (policy denies,
-- client treats the refusal as success -- see FlashStories patch).
drop policy if exists story_views_insert on public.story_views;
create policy story_views_insert on public.story_views for insert to authenticated
with check (
  viewer_id = auth.uid() and public.can_view_story(story_id)
  and not exists (select 1 from public.profiles p
                  where p.id = auth.uid()
                    and p.story_stealth_until > now())
);

-- 5) Channel/group admin log (original channels.getAdminLog had no
--    handler, no storage). Trigger-fed from member/chat changes;
--    readable by chat admins only.
create table if not exists public.chat_admin_log (
  id bigint generated always as identity primary key,
  chat_id uuid not null references public.chats(id) on delete cascade,
  actor_id uuid,
  target_id uuid,
  action text not null,
  detail jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now()
);
create index if not exists chat_admin_log_chat_id_idx
  on public.chat_admin_log (chat_id, id desc);
alter table public.chat_admin_log enable row level security;
drop policy if exists chat_admin_log_read on public.chat_admin_log;
create policy chat_admin_log_read on public.chat_admin_log
  for select to authenticated
  using (public.is_chat_admin(chat_id) or public.is_owner_or_admin());

create or replace function public.flash_admin_log_member()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  if tg_op = 'INSERT' then
    insert into public.chat_admin_log(chat_id, actor_id, target_id, action, detail)
    values (new.chat_id, auth.uid(), new.user_id, 'participant_join',
            jsonb_build_object('role', new.role));
    return new;
  elsif tg_op = 'DELETE' then
    insert into public.chat_admin_log(chat_id, actor_id, target_id, action, detail)
    values (old.chat_id, auth.uid(), old.user_id,
            case when auth.uid() = old.user_id then 'participant_leave'
                 else 'participant_kick' end, '{}'::jsonb);
    return old;
  end if;
  if new.role is distinct from old.role
     or new.admin_rights is distinct from old.admin_rights then
    insert into public.chat_admin_log(chat_id, actor_id, target_id, action, detail)
    values (new.chat_id, auth.uid(), new.user_id, 'participant_toggle_admin',
            jsonb_build_object('prev_role', old.role, 'new_role', new.role,
                               'prev_rights', coalesce(old.admin_rights,'{}'::jsonb),
                               'new_rights', coalesce(new.admin_rights,'{}'::jsonb)));
  end if;
  if new.banned_rights is distinct from old.banned_rights then
    insert into public.chat_admin_log(chat_id, actor_id, target_id, action, detail)
    values (new.chat_id, auth.uid(), new.user_id, 'participant_toggle_ban',
            jsonb_build_object('prev_rights', coalesce(old.banned_rights,'{}'::jsonb),
                               'new_rights', coalesce(new.banned_rights,'{}'::jsonb)));
  end if;
  if new.custom_title is distinct from old.custom_title then
    insert into public.chat_admin_log(chat_id, actor_id, target_id, action, detail)
    values (new.chat_id, auth.uid(), new.user_id, 'participant_edit_rank',
            jsonb_build_object('prev_title', old.custom_title,
                               'new_title', new.custom_title));
  end if;
  return new;
end $$;

drop trigger if exists chat_members_admin_log on public.chat_members;
create trigger chat_members_admin_log
  after insert or update or delete on public.chat_members
  for each row execute function public.flash_admin_log_member();

create or replace function public.flash_admin_log_chat()
returns trigger language plpgsql security definer set search_path = public as $$
declare v_action text;
begin
  v_action := case
    when new.title is distinct from old.title then 'change_title'
    when new.description is distinct from old.description then 'change_about'
    when new.username is distinct from old.username then 'change_username'
    when new.avatar_url is distinct from old.avatar_url then 'change_photo'
    when new.slow_mode_seconds is distinct from old.slow_mode_seconds then 'toggle_slow_mode'
    when new.signatures is distinct from old.signatures then 'toggle_signatures'
    when new.linked_discussion_chat_id is distinct from old.linked_discussion_chat_id then 'change_linked_chat'
    when new.available_reactions is distinct from old.available_reactions then 'change_available_reactions'
    when new.type is distinct from old.type then 'toggle_forum'
    when new.translations_disabled is distinct from old.translations_disabled then 'toggle_autotranslation'
    else null end;
  if v_action is not null then
    insert into public.chat_admin_log(chat_id, actor_id, action, detail)
    values (new.id, auth.uid(), v_action,
            jsonb_build_object('prev_title', old.title, 'new_title', new.title,
                               'prev_about', old.description, 'new_about', new.description,
                               'prev_username', old.username, 'new_username', new.username,
                               'slow_mode', new.slow_mode_seconds,
                               'signatures', new.signatures));
  end if;
  return new;
end $$;

drop trigger if exists chats_admin_log on public.chats;
create trigger chats_admin_log after update on public.chats
  for each row execute function public.flash_admin_log_chat();

-- 6) Perf indexes for audited hot paths (join-request list, member
--    role scans, story expiry sweep, invite lookup by chat+revoked).
create index if not exists chat_join_requests_chat_status_idx
  on public.chat_join_requests (chat_id, status, created_at desc);
create index if not exists chat_members_chat_role_idx
  on public.chat_members (chat_id, role);
create index if not exists stories_expires_idx
  on public.stories (expires_at) where not is_pinned;
create index if not exists chat_invites_chat_active_idx
  on public.chat_invites (chat_id) where not revoked;

-- saved_dialog_pins is deliberately NOT added to realtime: the
-- client does not subscribe to it (FlashRealtimeTransport.TABLES),
-- so publishing it would only add WAL decode load. Pins sync on
-- dialogs reload, like folder order.

commit;
