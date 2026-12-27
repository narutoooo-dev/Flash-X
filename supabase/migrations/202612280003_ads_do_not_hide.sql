-- Do Not Hide Ads toggle (2026-12-28)
create or replace function public.flash_ads_serve(p_chat uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $$
declare
  v_me uuid := auth.uid(); v_cfg jsonb := public.flash_ads_cfg();
  c public.flash_ads_campaigns; v_token uuid; v_title text;
begin
  if v_me is null then raise exception 'not_authenticated'; end if;
  if coalesce((v_cfg->>'enabled')::boolean, true) = false then
    return jsonb_build_object('ad', null); end if;
  if public.flash_is_premium(v_me) and not coalesce(
      (select (us.settings->>'sponsored')::boolean
         from public.user_settings us where us.user_id = v_me),
      false) then
    return jsonb_build_object('ad', null); end if;
  if not exists (
    select 1 from public.chats ch
    left join public.flash_ads_channel_settings s on s.chat_id = ch.id
    where ch.id = p_chat and ch.type = 'channel' and ch.is_public
      and not coalesce(ch.is_closed,false)
      and not coalesce(ch.is_scam,false) and not coalesce(ch.is_fake,false)
      and coalesce(s.ads_enabled,true)
      and not coalesce(s.admin_disabled,false)
      and (select count(*) from public.chat_members m where m.chat_id = ch.id)
          >= coalesce((v_cfg->>'min_subscribers')::bigint,100)) then
    return jsonb_build_object('ad', null); end if;
  if (select count(*) from public.flash_ads_impressions
      where viewer_id = v_me and viewed_at is not null
        and view_day = current_date)
     >= coalesce((v_cfg->>'frequency_cap_per_user_day')::int,3) then
    return jsonb_build_object('ad', null); end if;
  select cp.* into c
  from public.flash_ads_campaigns cp
  join public.flash_ads_targets tg
    on tg.campaign_id = cp.id and tg.chat_id = p_chat
  where cp.status = 'approved' and cp.starts_at <= now()
    and cp.ends_at > now() and (cp.advertiser_id <> v_me or public.flash_is_premium(v_me))
    and cp.impressions_count < cp.views_cap
    and cp.held_nano >= greatest(1, cp.cpm_nano / 1000)
    and not exists (select 1 from public.flash_ads_impressions i
      where i.campaign_id = cp.id and i.chat_id = p_chat
        and i.viewer_id = v_me and i.viewed_at is not null
        and i.view_day = current_date)
    and not exists (select 1 from public.flash_ads_reports r
      where r.campaign_id = cp.id and r.reporter_id = v_me)
  order by random() limit 1;
  if not found then return jsonb_build_object('ad', null); end if;
  -- Reuse an unviewed token from today instead of minting spam.
  select id into v_token from public.flash_ads_impressions
    where campaign_id = c.id and chat_id = p_chat and viewer_id = v_me
      and viewed_at is null and served_at::date = current_date
    order by served_at desc limit 1;
  if v_token is null then
    insert into public.flash_ads_impressions(campaign_id, chat_id, viewer_id)
      values (c.id, p_chat, v_me) returning id into v_token;
  end if;
  select coalesce(
    (select display_name from public.profiles where id = c.promote_user_id),
    (select title from public.chats where id = c.promote_chat_id),
    '@' || c.promote_username) into v_title;
  return jsonb_build_object(
    'posts_between', coalesce((v_cfg->>'posts_between')::int,10),
    'ad', jsonb_build_object(
      'token', v_token, 'text', c.ad_text, 'title', v_title,
      'username', c.promote_username,
      'url', 'https://flash.deltadev.me/' || c.promote_username,
      'can_report', true));
end $$;
create or replace function public.flash_ads_view(p_token uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_me uuid := auth.uid(); v_cfg jsonb := public.flash_ads_cfg();
  i public.flash_ads_impressions; c public.flash_ads_campaigns;
  v_cost bigint; v_share bigint; v_owner uuid; v_platform uuid;
begin
  select * into i from public.flash_ads_impressions
    where id = p_token for update;
  if not found or i.viewer_id <> v_me then
    raise exception 'ad_token_invalid'; end if;
  if i.viewed_at is not null then
    return jsonb_build_object('ok', true, 'replayed', true); end if;
  if public.flash_is_premium(v_me) and not coalesce(
      (select (us.settings->>'sponsored')::boolean
         from public.user_settings us where us.user_id = v_me),
      false) then
    return jsonb_build_object('ok', true, 'premium_no_ads', true); end if;
  if exists (select 1 from public.flash_ads_campaigns cp
              where cp.id = i.campaign_id
                and cp.advertiser_id = v_me) then
    update public.flash_ads_impressions
       set viewed_at = now(), view_day = current_date
     where id = i.id;
    return jsonb_build_object('ok', true, 'own_ad', true);
  end if;
  if exists (select 1 from public.flash_ads_channel_settings s
             where s.chat_id = i.chat_id
               and (not s.ads_enabled or s.admin_disabled)) then
    return jsonb_build_object('ok', true, 'channel_ads_off', true);
  end if;
  select * into c from public.flash_ads_campaigns
    where id = i.campaign_id for update;
  if c.status <> 'approved' or c.ends_at <= now()
     or c.impressions_count >= c.views_cap then
    return jsonb_build_object('ok', true, 'not_billable', true); end if;
  if exists (select 1 from public.flash_ads_impressions x
      where x.campaign_id = c.id and x.chat_id = i.chat_id
        and x.viewer_id = v_me and x.viewed_at is not null
        and x.view_day = current_date and x.id <> i.id) then
    return jsonb_build_object('ok', true, 'duplicate', true); end if;
  if (select count(*) from public.flash_ads_impressions
      where viewer_id = v_me and viewed_at is not null
        and view_day = current_date)
     >= coalesce((v_cfg->>'frequency_cap_per_user_day')::int,3) then
    return jsonb_build_object('ok', true, 'frequency_capped', true); end if;
  v_cost := greatest(1, c.cpm_nano / 1000);
  if c.held_nano < v_cost then
    update public.flash_ads_campaigns set status='completed',
      updated_at=now() where id = c.id;
    perform public.flash_ads_refund_hold(c.id);
    return jsonb_build_object('ok', true, 'budget_exhausted', true);
  end if;
  v_share := (v_cost * c.revenue_share_percent) / 100;
  select owner_id into v_owner from public.chats where id = i.chat_id;
  v_platform := public.flash_ads_platform_owner();
  update public.flash_ads_impressions
     set viewed_at = now(), view_day = current_date,
         cost_nano = v_cost, owner_share_nano = v_share
   where id = i.id;
  update public.flash_ads_campaigns
     set held_nano = held_nano - v_cost,
         spent_nano = spent_nano + v_cost,
         impressions_count = impressions_count + 1,
         status = case when impressions_count + 1 >= views_cap
                        or held_nano - v_cost < v_cost
                       then 'completed' else status end,
         updated_at = now()
   where id = c.id;
  if v_owner is not null and v_share > 0 then
    perform public.flash_ads_wallet_move(v_owner, v_share,
      'ads_revenue', c.advertiser_id, 'ads-view-' || i.id::text,
      'Flash Ads: channel revenue share', i.chat_id);
  end if;
  if v_platform is not null and v_cost - v_share > 0 then
    perform public.flash_ads_wallet_move(v_platform, v_cost - v_share,
      'ads_platform_revenue', c.advertiser_id,
      'ads-view-platform-' || i.id::text,
      'Flash Ads: platform share', i.chat_id);
  end if;
  if (select status from public.flash_ads_campaigns where id = c.id)
       = 'completed' then
    perform public.flash_ads_refund_hold(c.id);
  end if;
  return jsonb_build_object('ok', true, 'billed', true,
    'cost_nano', v_cost, 'owner_share_nano', v_share);
end $function$;
