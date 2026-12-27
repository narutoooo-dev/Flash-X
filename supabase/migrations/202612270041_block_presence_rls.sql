-- Flash X block presence (2026-12-27): a blocked user must not
-- read the blocker's presence rows (realtime or select), matching
-- the original "last seen a long time ago". Own presence and
-- everyone else's are unchanged.
drop policy if exists presence_read on public.user_presence;
create policy presence_read on public.user_presence
  for select to authenticated
  using (user_id = auth.uid()
         or not exists (select 1 from public.blocks b
                         where b.blocker_id = user_id
                           and b.blocked_id = auth.uid()));
