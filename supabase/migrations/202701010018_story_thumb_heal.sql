-- Video stories uploaded before first-frame thumbnails existed
-- have no media.thumb_path, so every original thumb surface
-- (Posts/Archived grid, viewers sheet preview) renders a blank
-- tile. The author's client now extracts and uploads the frame on
-- load and merges it here: author-only, only while no thumb is
-- stored, and never as an "edit" (edited_at does not move).

create or replace function public.flash_heal_story_thumb(
  p_story uuid, p_thumb jsonb)
returns boolean
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_updated int;
begin
  if auth.uid() is null then
    raise exception 'AUTH_KEY_UNREGISTERED';
  end if;
  if p_thumb is null
     or coalesce(p_thumb->>'thumb_path', '') = '' then
    return false;
  end if;
  perform set_config('flash.story_edit_rpc', '1', true);
  update public.stories
     set media = media || jsonb_build_object(
           'thumb_bucket', coalesce(p_thumb->>'thumb_bucket', 'stories'),
           'thumb_path', p_thumb->>'thumb_path',
           'thumb_mime', coalesce(p_thumb->>'thumb_mime', 'image/jpeg'),
           'thumb_size_bytes',
             coalesce((p_thumb->>'thumb_size_bytes')::bigint, 0),
           'thumb_width',
             coalesce((p_thumb->>'thumb_width')::int, 320),
           'thumb_height',
             coalesce((p_thumb->>'thumb_height')::int, 320))
   where id = p_story
     and author_id = auth.uid()
     and coalesce(media->>'thumb_path', '') = '';
  get diagnostics v_updated = row_count;
  return v_updated > 0;
end
$function$;

revoke all on function public.flash_heal_story_thumb(uuid, jsonb)
  from public, anon;
grant execute on function public.flash_heal_story_thumb(uuid, jsonb)
  to authenticated;
