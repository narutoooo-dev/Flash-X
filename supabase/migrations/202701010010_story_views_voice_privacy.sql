-- Story views consistency + Voice Messages privacy (original behavior).
-- 1) Reacting to a story implies viewing it: the viewers sheet listed
--    reactors while views_count stayed 0 ("No views yet" under a sheet
--    showing a viewer). Record the view server-side on reaction,
--    respecting stealth, and backfill existing reactions.
-- 2) Voice Messages privacy Nobody/contacts+Premium: original
--    UserFull.voice_messages_forbidden + server send guard.

create or replace function public.flash_story_reaction_records_view()
returns trigger
language plpgsql
security definer
set search_path to 'public'
as $function$
begin
  if new.user_id is not null and new.story_id is not null
     and not exists (select 1 from public.profiles p
                      where p.id = new.user_id
                        and p.story_stealth_until > now())
     and not exists (select 1 from public.stories s
                      where s.id = new.story_id
                        and s.author_id = new.user_id) then
    insert into public.story_views (story_id, viewer_id, viewed_at)
    values (new.story_id, new.user_id, coalesce(new.created_at, now()))
    on conflict (story_id, viewer_id) do nothing;
  end if;
  return new;
end
$function$;

drop trigger if exists trg_story_reaction_records_view on public.story_reactions;
create trigger trg_story_reaction_records_view
  after insert on public.story_reactions
  for each row execute function public.flash_story_reaction_records_view();

-- Backfill: reactors who demonstrably opened the story.
insert into public.story_views (story_id, viewer_id, viewed_at)
select r.story_id, r.user_id, r.created_at
from public.story_reactions r
join public.stories s on s.id = r.story_id
where s.author_id <> r.user_id
on conflict (story_id, viewer_id) do nothing;

-- Voice messages allowed? Original semantics, no admin bypass:
-- self always; disallow exception wins; allow/close-friends/premium
-- exceptions; everyone; nobody; contacts = owner saved the sender.
create or replace function public.flash_voice_allowed(p_owner uuid, p_sender uuid)
returns boolean
language plpgsql
stable
security definer
set search_path to 'public'
as $function$
declare
  v_priv jsonb; v_val text; v_exc jsonb;
begin
  if p_owner is null or p_sender is null then return true; end if;
  if p_owner = p_sender then return true; end if;
  select privacy into v_priv from public.user_settings where user_id = p_owner;
  v_priv := coalesce(v_priv, '{}'::jsonb);
  v_val := coalesce(nullif(v_priv ->> 'voice_messages', ''), 'everyone');
  v_exc := coalesce(v_priv -> 'voice_messages_exceptions', '{}'::jsonb);
  if coalesce(v_exc -> 'disallow', '[]'::jsonb) ? p_sender::text then
    return false;
  end if;
  if coalesce(v_exc -> 'allow', '[]'::jsonb) ? p_sender::text then
    return true;
  end if;
  if coalesce((v_exc ->> 'close_friends')::boolean, false)
     and exists (select 1 from public.contacts c
                  where c.owner_id = p_owner and c.contact_id = p_sender
                    and c.is_close_friend) then
    return true;
  end if;
  if coalesce((v_exc ->> 'premium')::boolean, false)
     and public.flash_is_premium(p_sender) then
    return true;
  end if;
  if v_val = 'everyone' then return true; end if;
  if v_val = 'nobody' then return false; end if;
  return exists (select 1 from public.contacts c
                  where c.owner_id = p_owner and c.contact_id = p_sender);
end
$function$;

revoke all on function public.flash_voice_allowed(uuid, uuid) from public, anon;
grant execute on function public.flash_voice_allowed(uuid, uuid) to authenticated;

-- Server send guard: direct voice / round-video to a user who forbids it.
create or replace function public.flash_guard_voice_privacy()
returns trigger
language plpgsql
security definer
set search_path to 'public'
as $function$
declare v_recipient uuid; v_chat_type text;
begin
  if new.sender_id is null or new.chat_id is null then return new; end if;
  if coalesce(new.kind, '') not in ('voice', 'video_note', 'round_video') then
    return new;
  end if;
  select type into v_chat_type from public.chats where id = new.chat_id;
  if v_chat_type is distinct from 'direct' then return new; end if;
  select user_id into v_recipient from public.chat_members
   where chat_id = new.chat_id and user_id <> new.sender_id limit 1;
  if v_recipient is null then return new; end if;
  -- Bots/service accounts have no voice privacy setting row meaning
  -- nobody; flash_voice_allowed defaults to everyone without a row.
  if not public.flash_voice_allowed(v_recipient, new.sender_id) then
    raise exception 'voice_messages_forbidden';
  end if;
  return new;
end
$function$;

drop trigger if exists flash_guard_voice_privacy_trg on public.messages;
create trigger flash_guard_voice_privacy_trg
  before insert on public.messages
  for each row execute function public.flash_guard_voice_privacy();

-- Surface the original flag in the scrubbed profile read.
do $do$
declare v_def text;
begin
  select pg_get_functiondef(p.oid) into v_def
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and proname = 'flash_profiles_for';
  if v_def is not null and position('_voice_messages_forbidden' in v_def) = 0 then
    v_def := replace(v_def,
      '''_display_gifts_button''',
      '''_voice_messages_forbidden'', not public.flash_voice_allowed(r.id, auth.uid()),'
      || E'\n      ''_display_gifts_button''');
    execute v_def;
  end if;
end
$do$;
