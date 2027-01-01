-- Block privacy follow-up: presence RPC and user link preview must not
-- bypass the blocked-profile scrub.
do $$
declare
  v_def text;
  v_new text;
begin
  select pg_get_functiondef(p.oid) into v_def
    from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public' and p.proname = 'flash_visible_presence';
  v_new := replace(
    v_def,
    '    ) and not (' || chr(10) ||
    '      pr.id<>auth.uid()',
    '    ) and not exists (select 1 from public.blocks b' || chr(10) ||
    '                      where b.blocker_id = pr.id' || chr(10) ||
    '                        and b.blocked_id = auth.uid())' || chr(10) ||
    '    and not (' || chr(10) ||
    '      pr.id<>auth.uid()');
  if v_new = v_def then
    raise exception 'flash_visible_presence patch target not found';
  end if;
  execute v_new;

  select pg_get_functiondef(p.oid) into v_def
    from pg_proc p join pg_namespace n on n.oid = p.pronamespace
   where n.nspname = 'public' and p.proname = 'flash_link_preview';
  v_new := replace(
    v_def,
    '      ''description'', case' || chr(10) ||
    '        when public.flash_privacy_allows(v_user.id, ''about'')' || chr(10) ||
    '        then v_user.bio else '''' end,' || chr(10) ||
    '      ''avatar_url'', case' || chr(10) ||
    '        when public.flash_privacy_allows(v_user.id, ''photo'')' || chr(10) ||
    '        then v_user.avatar_url else null end,' || chr(10) ||
    '      ''username'', v_user.username, ''matched'', v_name,' || chr(10) ||
    '      ''usernames'', public.flash_usernames_json(v_user.id, null, false),' || chr(10) ||
    '      ''is_verified'', v_user.is_verified,' || chr(10) ||
    '      ''is_premium'', public.flash_is_premium(v_user.id));',
    '      ''description'', case' || chr(10) ||
    '        when not exists (select 1 from public.blocks b where b.blocker_id = v_user.id and b.blocked_id = auth.uid())' || chr(10) ||
    '         and public.flash_privacy_allows(v_user.id, ''about'')' || chr(10) ||
    '        then v_user.bio else '''' end,' || chr(10) ||
    '      ''avatar_url'', case' || chr(10) ||
    '        when not exists (select 1 from public.blocks b where b.blocker_id = v_user.id and b.blocked_id = auth.uid())' || chr(10) ||
    '         and public.flash_privacy_allows(v_user.id, ''photo'')' || chr(10) ||
    '        then v_user.avatar_url else null end,' || chr(10) ||
    '      ''username'', v_user.username, ''matched'', v_name,' || chr(10) ||
    '      ''usernames'', case when exists (select 1 from public.blocks b where b.blocker_id = v_user.id and b.blocked_id = auth.uid()) then ''[]''::jsonb else public.flash_usernames_json(v_user.id, null, false) end,' || chr(10) ||
    '      ''is_verified'', v_user.is_verified and not exists (select 1 from public.blocks b where b.blocker_id = v_user.id and b.blocked_id = auth.uid()),' || chr(10) ||
    '      ''is_premium'', public.flash_is_premium(v_user.id) and not exists (select 1 from public.blocks b where b.blocker_id = v_user.id and b.blocked_id = auth.uid()));');
  if v_new = v_def then
    raise exception 'flash_link_preview patch target not found';
  end if;
  execute v_new;
end;
$$;
