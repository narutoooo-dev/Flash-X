-- Premium-required restriction surface: expose the original
-- contact_require_premium flag in the scrubbed profile read so the
-- original bottom overlay ("Only Premium users can message X") and
-- greetings surface show instead of red failed messages.
create or replace function public.flash_contact_require_premium(
  p_owner uuid, p_sender uuid)
returns boolean
language plpgsql
stable
security definer
set search_path to 'public'
as $function$
begin
  if p_owner is null or p_sender is null or p_owner = p_sender then
    return false;
  end if;
  if public.flash_is_premium(p_sender) then return false; end if;
  if not coalesce((select (privacy ->> 'require_premium')::boolean
                     from public.user_settings
                    where user_id = p_owner), false) then
    return false;
  end if;
  if exists (select 1 from public.contacts
              where owner_id = p_owner and contact_id = p_sender) then
    return false;
  end if;
  -- Already in conversation: owner messaged the sender before.
  if exists (select 1 from public.messages m
              join public.chats c on c.id = m.chat_id
              join public.chat_members cm on cm.chat_id = c.id
             where c.type = 'direct' and m.sender_id = p_owner
               and cm.user_id = p_sender) then
    return false;
  end if;
  return true;
end
$function$;

revoke all on function public.flash_contact_require_premium(uuid, uuid)
  from public, anon;
grant execute on function public.flash_contact_require_premium(uuid, uuid)
  to authenticated;

do $do$
declare v_def text;
begin
  select pg_get_functiondef(p.oid) into v_def
  from pg_proc p join pg_namespace n on n.oid = p.pronamespace
  where n.nspname = 'public' and proname = 'flash_profiles_for';
  if v_def is not null
     and position('_contact_require_premium' in v_def) = 0 then
    v_def := replace(v_def,
      '''_display_gifts_button''',
      '''_contact_require_premium'', public.flash_contact_require_premium(r.id, auth.uid()),'
      || E'\n      ''_display_gifts_button''');
    execute v_def;
  end if;
end
$do$;
