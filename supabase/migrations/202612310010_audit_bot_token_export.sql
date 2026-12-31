-- Audit fix (2026-12-31): bots.exportBotToken in the client called
-- public.bot_mint_token directly, but that function is service-role
-- only (no authenticated EXECUTE) and has no owner check inside, so
-- token export/revoke from the original bot settings screen always
-- failed. This owner-checked wrapper is the only client path; the
-- internal minter stays locked down.
create or replace function public.flash_export_bot_token(p_bot uuid)
returns text
language plpgsql
security definer
set search_path to 'public'
as $$
declare
  v_owner uuid;
begin
  if auth.uid() is null then
    raise exception 'auth_required';
  end if;
  select owner_id into v_owner
    from public.bots
   where id = p_bot and deleted_at is null;
  if v_owner is null then
    raise exception 'bot_not_found';
  end if;
  if v_owner <> auth.uid() then
    raise exception 'bot_not_owned';
  end if;
  return public.bot_mint_token(p_bot);
end $$;

revoke all on function public.flash_export_bot_token(uuid) from public, anon;
grant execute on function public.flash_export_bot_token(uuid) to authenticated;
