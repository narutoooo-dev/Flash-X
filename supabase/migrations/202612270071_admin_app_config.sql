create or replace function public.admin_set_app_config(p_key text, p_value jsonb)
returns void language plpgsql security definer set search_path='public' as $$
begin
  if not public.is_owner_or_admin() then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  if p_key not in ('business_links','suggested_posts',
                   'latest_version_name','latest_version_code',
                   'latest_admin_version') then
    raise exception 'config_key_invalid'; end if;
  insert into public.app_config(key,value) values (p_key,p_value)
  on conflict (key) do update set value=excluded.value;
end $$;
