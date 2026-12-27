-- Business greeting/away + quick-reply template media (2026-12-28):
-- personal template media lives at media/<uid>/quick-replies/...;
-- the old quick-replies/<uid> prefix was denied by storage RLS on
-- every voice/photo template. Recipients read it through the
-- existing media_member_read messages-row path once auto-sent.
drop policy if exists media_personal_write on storage.objects;
create policy media_personal_write on storage.objects
  for insert to authenticated
  with check ((bucket_id = 'media'::text)
    and ((storage.foldername(name))[1] = (auth.uid())::text)
    and ((storage.foldername(name))[2] = any
      (array['themes'::text, 'wallpapers'::text, 'quick-replies'::text])));
drop policy if exists media_personal_read on storage.objects;
create policy media_personal_read on storage.objects
  for select to authenticated
  using ((bucket_id = 'media'::text)
    and ((storage.foldername(name))[1] = (auth.uid())::text)
    and ((storage.foldername(name))[2] = any
      (array['themes'::text, 'wallpapers'::text, 'quick-replies'::text])));
drop policy if exists media_personal_delete on storage.objects;
create policy media_personal_delete on storage.objects
  for delete to authenticated
  using ((bucket_id = 'media'::text)
    and ((storage.foldername(name))[1] = (auth.uid())::text)
    and ((storage.foldername(name))[2] = any
      (array['themes'::text, 'wallpapers'::text, 'quick-replies'::text])));
