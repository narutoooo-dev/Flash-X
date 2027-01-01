-- Non-contact non-Premium sender must see the original Premium
-- restriction (contact_require_premium), not failed/clock dots.
-- 1) flash_profiles_for exposes _contact_require_premium for a
--    viewer who is not in the recipient's contacts and has no
--    prior direct conversation with them.
do $$
declare v_def text;
begin
  select pg_get_functiondef(oid) into v_def from pg_proc
   where pronamespace = 'public'::regnamespace
     and proname = 'flash_profiles_for';
  if v_def not like '%_contact_require_premium%' then
    v_def := replace(v_def,
      '''_close_friend'',',
      '''_contact_require_premium'', auth.uid() is not null'
      || ' and auth.uid() <> r.id'
      || ' and coalesce((select (us.privacy ->> ''require_premium'')::boolean'
      || ' from public.user_settings us where us.user_id = r.id), false)'
      || ' and not exists (select 1 from public.contacts c'
      || ' where c.owner_id = r.id and c.contact_id = auth.uid())'
      || ' and not exists (select 1 from public.chats ch'
      || ' join public.chat_members a on a.chat_id = ch.id'
      || ' and a.user_id = auth.uid()'
      || ' join public.chat_members b on b.chat_id = ch.id'
      || ' and b.user_id = r.id'
      || ' join public.messages m on m.chat_id = ch.id'
      || ' and m.sender_id = r.id'
      || ' where ch.type = ''direct''),'
      || ' ''_close_friend'',');
    execute v_def;
  end if;
end $$;

-- 2) Server enforcement with a deterministic error the client maps
--    to the original Premium surface (never a retry/clock loop).
create or replace function public.flash_guard_noncontact_premium()
returns trigger language plpgsql security definer
set search_path to 'public' as $function$
declare v_recipient uuid; v_chat_type text;
begin
  if new.sender_id is null or new.chat_id is null then
    return new;
  end if;
  select type into v_chat_type from public.chats where id = new.chat_id;
  if v_chat_type is distinct from 'direct' then return new; end if;
  select user_id into v_recipient from public.chat_members
   where chat_id = new.chat_id and user_id <> new.sender_id limit 1;
  if v_recipient is null then return new; end if;
  if coalesce((select (privacy ->> 'require_premium')::boolean
                 from public.user_settings
                where user_id = v_recipient), false)
     and not public.flash_is_premium(new.sender_id)
     and not exists (select 1 from public.contacts
                      where owner_id = v_recipient
                        and contact_id = new.sender_id)
     and not exists (select 1 from public.messages
                      where chat_id = new.chat_id
                        and sender_id = v_recipient) then
    raise exception 'premium_required_noncontact';
  end if;
  return new;
end $function$;
drop trigger if exists flash_guard_noncontact_premium
  on public.messages;
create trigger flash_guard_noncontact_premium
  before insert on public.messages
  for each row execute function public.flash_guard_noncontact_premium();
