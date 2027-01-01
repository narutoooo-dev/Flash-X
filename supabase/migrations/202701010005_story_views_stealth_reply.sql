-- Story views: upsert needs UPDATE on own row (was insert-only, so
-- repeat views errored and stealth could not be enforced on update).
drop policy if exists story_views_update_own on public.story_views;
create policy story_views_update_own on public.story_views
  for update using (viewer_id = auth.uid())
  with check (viewer_id = auth.uid()
    and public.can_view_story(story_id)
    and not exists (select 1 from public.profiles p
                     where p.id = auth.uid()
                       and p.story_stealth_until > now()));

-- Stealth must not mark stories read either.
drop policy if exists story_read_own on public.story_read_state;
create policy story_read_own on public.story_read_state
  for all using (viewer_id = auth.uid())
  with check (viewer_id = auth.uid()
    and not exists (select 1 from public.profiles p
                     where p.id = auth.uid()
                       and p.story_stealth_until > now()));

-- Reply/react to a story you actually viewed must not fail just
-- because it expired meanwhile (original behaviour), while a
-- privacy disallow still wins.
create or replace function public.can_view_story(p_story uuid)
returns boolean language sql stable security definer
set search_path to 'public' as $function$
  select exists (
    select 1 from public.stories s
    where s.id = p_story and (
      s.author_id = auth.uid() or public.is_owner_or_admin()
      or (s.chat_id is not null and public.can_read_chat(s.chat_id)
          and (s.expires_at > now() or s.is_pinned
               or public.flash_story_in_visible_album(s.id)
               or exists (select 1 from public.story_views v
                           where v.story_id = s.id
                             and v.viewer_id = auth.uid())))
      or (not (auth.uid() = any(s.privacy_disallow_users))
          and (s.privacy = 'everyone'
            or auth.uid() = any(s.privacy_allow_users)
            or (s.privacy = 'contacts'
                and public.story_privacy_contact(s.author_id, false))
            or (s.privacy = 'close_friends'
                and public.story_privacy_contact(s.author_id, true))
            or (s.privacy = 'selected'
                and auth.uid() = any(s.privacy_allow_users)))
          and (s.expires_at > now() or s.is_pinned
               or public.flash_story_in_visible_album(s.id)
               or exists (select 1 from public.story_views v
                           where v.story_id = s.id
                             and v.viewer_id = auth.uid())))))
$function$;
