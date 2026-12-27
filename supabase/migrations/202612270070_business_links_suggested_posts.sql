-- Business chat links Admin control + suggested posts counter-offer.
insert into public.app_config(key, value) values
  ('business_links', '{"enabled":true,"max_links":20}'::jsonb),
  ('suggested_posts', '{"enabled":true,"paid_enabled":true,"share_percent":85}'::jsonb),
  ('latest_version_name', '"13.4.17"'::jsonb),
  ('latest_version_code', '7431'::jsonb),
  ('latest_admin_version', '"1.7"'::jsonb)
on conflict (key) do update set value = excluded.value;

create or replace function public.flash_business_links_config()
returns jsonb language sql stable security definer set search_path='public' as $$
  select coalesce((select value from public.app_config where key='business_links'),
                  '{"enabled":true,"max_links":20}'::jsonb);
$$;

-- Resolve respects Admin enable + per-link stopped flag; counts clicks.
create or replace function public.resolve_business_chat_link(p_slug text)
returns table(owner_id uuid, message text)
language plpgsql security definer set search_path='public' as $$
declare v_owner uuid; v_message text; v_cfg jsonb;
begin
  v_cfg := public.flash_business_links_config();
  if not coalesce((v_cfg->>'enabled')::boolean, true) then
    raise exception 'link_invalid';
  end if;
  if p_slug is null or length(p_slug) < 8 then raise exception 'link_invalid'; end if;
  select us.user_id, link->>'message' into v_owner, v_message
    from public.user_settings us,
         jsonb_array_elements(coalesce(us.business->'chat_links','[]'::jsonb)) link
   where link->>'slug' = p_slug
     and not coalesce((link->>'stopped')::boolean, false)
   limit 1;
  if v_owner is null then raise exception 'link_invalid'; end if;
  update public.user_settings us
     set business = jsonb_set(us.business, '{chat_links}',
           (select jsonb_agg(case when l->>'slug'=p_slug
              then jsonb_set(l,'{views}',to_jsonb(coalesce((l->>'views')::int,0)+1))
              else l end)
            from jsonb_array_elements(us.business->'chat_links') l))
   where us.user_id = v_owner;
  return query select v_owner, coalesce(v_message,'');
end $$;

create table if not exists public.suggested_posts (
  id uuid primary key default gen_random_uuid(),
  channel_id uuid not null references public.chats(id) on delete cascade,
  proposer_id uuid not null,
  text text not null default '',
  price_stars bigint not null default 0,
  schedule_at timestamptz,
  status text not null default 'pending'
    check (status in ('pending','countered','accepted','rejected','published','closed')),
  proposer_approved boolean not null default true,
  owner_approved boolean not null default false,
  published_message_id uuid,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
alter table public.suggested_posts enable row level security;
drop policy if exists suggested_posts_read on public.suggested_posts;
create policy suggested_posts_read on public.suggested_posts for select
  using (proposer_id = auth.uid()
         or exists (select 1 from public.chats c
                     where c.id = channel_id and c.owner_id = auth.uid()));

create or replace function public.flash_suggested_post_create(
  p_channel uuid, p_text text, p_price bigint, p_schedule timestamptz)
returns uuid language plpgsql security definer set search_path='public' as $$
declare v_cfg jsonb; v_id uuid; v_owner uuid;
begin
  select value into v_cfg from public.app_config where key='suggested_posts';
  if not coalesce((v_cfg->>'enabled')::boolean, true) then
    raise exception 'suggested_posts_disabled'; end if;
  if coalesce(p_price,0) > 0
     and not coalesce((v_cfg->>'paid_enabled')::boolean, true) then
    raise exception 'suggested_posts_paid_disabled'; end if;
  select owner_id into v_owner from public.chats
   where id=p_channel and type='channel';
  if v_owner is null then raise exception 'CHAT_ID_INVALID'; end if;
  insert into public.suggested_posts(channel_id, proposer_id, text,
      price_stars, schedule_at)
  values (p_channel, auth.uid(), coalesce(p_text,''),
          greatest(coalesce(p_price,0),0), p_schedule)
  returning id into v_id;
  return v_id;
end $$;

-- Owner counter-offer: edits terms, proposer must re-approve.
create or replace function public.flash_suggested_post_counter(
  p_id uuid, p_text text, p_price bigint, p_schedule timestamptz)
returns void language plpgsql security definer set search_path='public' as $$
begin
  update public.suggested_posts sp set
    text = coalesce(p_text, sp.text),
    price_stars = greatest(coalesce(p_price, sp.price_stars),0),
    schedule_at = coalesce(p_schedule, sp.schedule_at),
    status='countered', owner_approved=true, proposer_approved=false,
    updated_at=now()
  from public.chats c
  where sp.id=p_id and c.id=sp.channel_id and c.owner_id=auth.uid()
    and sp.status in ('pending','countered');
  if not found then raise exception 'suggested_post_invalid'; end if;
end $$;

create or replace function public.flash_suggested_post_decide(
  p_id uuid, p_accept boolean)
returns text language plpgsql security definer set search_path='public' as $$
declare v public.suggested_posts; v_owner uuid;
begin
  select * into v from public.suggested_posts where id=p_id for update;
  if not found or v.status in ('published','rejected','closed') then
    raise exception 'suggested_post_invalid'; end if;
  select owner_id into v_owner from public.chats where id=v.channel_id;
  if auth.uid() = v_owner then
    if not p_accept then
      update public.suggested_posts set status='rejected', updated_at=now() where id=p_id;
      return 'rejected'; end if;
    update public.suggested_posts set owner_approved=true, updated_at=now() where id=p_id;
  elsif auth.uid() = v.proposer_id then
    if not p_accept then
      update public.suggested_posts set status='rejected', updated_at=now() where id=p_id;
      return 'rejected'; end if;
    update public.suggested_posts set proposer_approved=true, updated_at=now() where id=p_id;
  else raise exception 'suggested_post_invalid'; end if;
  select * into v from public.suggested_posts where id=p_id;
  if v.owner_approved and v.proposer_approved then
    update public.suggested_posts set status='accepted', updated_at=now() where id=p_id;
    return 'accepted';
  end if;
  return v.status;
end $$;

-- Publish gate: only final both-approved, owner executes.
create or replace function public.flash_suggested_post_publish(p_id uuid)
returns uuid language plpgsql security definer set search_path='public' as $$
declare v public.suggested_posts; v_msg uuid; v_seq int;
begin
  select * into v from public.suggested_posts where id=p_id for update;
  if not found or v.status <> 'accepted'
     or not (v.owner_approved and v.proposer_approved) then
    raise exception 'suggested_post_not_approved'; end if;
  if not exists (select 1 from public.chats c
                  where c.id=v.channel_id and c.owner_id=auth.uid()) then
    raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  select coalesce(max(seq),0)+1 into v_seq from public.messages
   where chat_id=v.channel_id;
  insert into public.messages(chat_id, sender_id, text, seq)
  values (v.channel_id, auth.uid(), v.text, v_seq) returning id into v_msg;
  update public.suggested_posts
     set status='published', published_message_id=v_msg, updated_at=now()
   where id=p_id;
  return v_msg;
end $$;
