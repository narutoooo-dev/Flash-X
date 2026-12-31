-- Gift Market listings visibility (2026-12-31):
-- gift_ownership_read only allowed own/displayed/admin rows, so a
-- gift listed for resale (resale_stars set) was invisible to every
-- buyer in the original Gift Market and its filters. Listed lots
-- are public market rows, exactly like active marketplace_listings.
drop policy if exists gift_ownership_read on public.gift_ownership;
create policy gift_ownership_read on public.gift_ownership
  for select to authenticated
  using (
    owner_id = auth.uid()
    or is_displayed
    or resale_stars is not null
    or public.is_owner_or_admin()
    or (owner_chat_id is not null
        and public.is_chat_member(owner_chat_id))
  );
