-- 202612300004_miniapp_can_send_ambiguity_fix
begin;
create or replace function public.flash_miniapp_can_send(
  p_bot uuid default null)
returns table(allowed boolean)
language plpgsql stable security definer
set search_path to 'public'
as $$
declare v_me uuid := auth.uid();
begin
  if v_me is null then raise exception 'auth_required'; end if;
  allowed := exists (select 1 from public.bot_write_access w
                      where w.user_id = v_me and w.bot_id = p_bot
                        and w.allowed)
    or exists (select 1 from public.chats
                where bot_id = p_bot and type = 'direct'
                  and owner_id = v_me);
  return next;
end $$;

commit;
