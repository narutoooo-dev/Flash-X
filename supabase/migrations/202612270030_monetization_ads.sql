-- Flash X Monetization/Ads repair (2026-12-27, track B).
-- Telegram Supabase iupoiaczrjmuuiqawziy only. Internal GRAM/Stars
-- only: no Fragment, no TON, no external withdrawal.
-- Additive/replace-function only; no balance is changed by applying.

-- 1) Realtime: Switch Off Ads + balances update live on all devices.
--    RLS already scopes wallet_accounts/stars_balances to owner;
--    flash_ads_channel_settings is publicly readable (ads on/off
--    is not private) and writable only via RPC.
do $$
begin
  if not exists (select 1 from pg_publication_tables
                 where pubname = 'supabase_realtime'
                   and schemaname = 'public'
                   and tablename = 'flash_ads_channel_settings') then
    alter publication supabase_realtime
      add table public.flash_ads_channel_settings;
  end if;
end $$;

-- 2) Earnings status: add the real internal GRAM wallet balance and
--    lifetime Flash Ads earnings so Monetization shows consistent
--    GRAM (wallet) + Stars (stars_balances) figures instead of
--    Stars re-labelled as TON.
create or replace function public.gram_earnings_status()
returns jsonb
language plpgsql
stable security definer
set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); v_bal bigint; v_held bigint;
  v_cfg jsonb := public.wallet_cfg(); v_rate bigint;
  v_overall bigint; v_wallet bigint; v_ads_earned bigint;
begin
  if v_me is null then raise exception 'not authenticated'; end if;
  select coalesce(balance,0), coalesce(held_balance,0)
    into v_bal, v_held
    from public.stars_balances where user_id = v_me;
  v_bal := coalesce(v_bal,0); v_held := coalesce(v_held,0);
  v_rate := coalesce((v_cfg->>'nano_per_star')::bigint, 1000000000);
  select coalesce(sum(delta),0) into v_overall
    from public.stars_ledger where user_id = v_me and delta > 0;
  v_overall := greatest(v_overall, v_bal + v_held);
  select coalesce(balance,0) into v_wallet
    from public.wallet_accounts where user_id = v_me;
  v_wallet := coalesce(v_wallet,0);
  select coalesce(sum(delta),0) into v_ads_earned
    from public.wallet_ledger
   where user_id = v_me and kind = 'ads_revenue' and delta > 0;
  return jsonb_build_object(
    'available_nano', v_bal * v_rate,
    'current_nano', (v_bal + v_held) * v_rate,
    'overall_nano', v_overall * v_rate,
    'available_stars', v_bal,
    'held_stars', v_held,
    'wallet_balance_nano', v_wallet,
    'ads_earned_nano', coalesce(v_ads_earned,0),
    'nano_per_star', v_rate,
    'withdrawal_enabled',
      coalesce((v_cfg->>'enabled')::boolean, true)
      and coalesce((v_cfg->>'earnings_withdraw_enabled')::boolean, true),
    'min_stars', coalesce((v_cfg->>'earnings_min_stars')::bigint, 1),
    'fee_bps', coalesce((v_cfg->>'earnings_fee_bps')::int, 0));
end $function$;

-- 3) Partial internal conversion Stars -> GRAM wallet.
--    p_amount = 0 or null converts the whole available balance.
--    Atomic, idempotent, ledger both sides. The old
--    gram_earnings_withdraw(text) stays for other callers.
create or replace function public.gram_earnings_withdraw_amount(
  p_idempotency text, p_amount bigint default 0)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); v_bal bigint; v_held bigint;
  v_cfg jsonb := public.wallet_cfg(); v_rate bigint;
  v_min bigint; v_fee_bps int; v_stars bigint; v_gross bigint;
  v_fee bigint; v_net bigint; v_wallet public.wallet_accounts;
  v_existing jsonb;
begin
  if v_me is null then raise exception 'not authenticated'; end if;
  if p_idempotency is null or p_idempotency = '' then
    raise exception 'idempotency_required';
  end if;
  select jsonb_build_object('ok', true, 'replayed', true,
           'wallet_balance', balance_after)
    into v_existing
    from public.wallet_ledger
   where user_id = v_me and idempotency_key = p_idempotency
     and kind = 'earnings_withdraw'
   limit 1;
  if v_existing is not null then return v_existing; end if;
  if not coalesce((v_cfg->>'enabled')::boolean, true)
     or not coalesce((v_cfg->>'earnings_withdraw_enabled')::boolean, true) then
    raise exception 'earnings_disabled';
  end if;
  v_rate := coalesce((v_cfg->>'nano_per_star')::bigint, 1000000000);
  v_min := coalesce((v_cfg->>'earnings_min_stars')::bigint, 1);
  v_fee_bps := coalesce((v_cfg->>'earnings_fee_bps')::int, 0);
  insert into public.stars_balances(user_id) values (v_me)
    on conflict (user_id) do nothing;
  select balance, held_balance into v_bal, v_held
    from public.stars_balances where user_id = v_me for update;
  v_stars := case when coalesce(p_amount,0) > 0
                  then least(p_amount, coalesce(v_bal,0))
                  else coalesce(v_bal,0) end;
  if v_stars < v_min or v_stars <= 0 then
    raise exception 'available_balance_too_small';
  end if;
  perform public.wallet_ensure(v_me);
  select * into v_wallet from public.wallet_accounts
   where user_id = v_me for update;
  if v_wallet.frozen then raise exception 'wallet_frozen'; end if;
  v_gross := v_stars * v_rate;
  v_fee := (v_gross * v_fee_bps) / 10000;
  v_net := v_gross - v_fee;
  update public.stars_balances
     set balance = balance - v_stars, updated_at = now()
   where user_id = v_me;
  insert into public.stars_ledger
    (user_id, delta, balance_after, kind, ref_type, idempotency_key,
     actor_id, note)
  values (v_me, -v_stars, v_bal - v_stars, 'earnings_withdraw',
          'wallet', p_idempotency, v_me,
          'Stars converted to GRAM wallet');
  update public.wallet_accounts
     set balance = balance + v_net, updated_at = now()
   where user_id = v_me
   returning * into v_wallet;
  insert into public.wallet_ledger
    (user_id, delta, balance_after, kind, fee, idempotency_key, comment)
  values (v_me, v_net, v_wallet.balance, 'earnings_withdraw',
          v_fee, p_idempotency, 'Stars converted to GRAM');
  perform public.admin_audit('earnings_withdraw', 'user', v_me::text,
    jsonb_build_object('stars', v_stars, 'gross_nano', v_gross,
      'fee_nano', v_fee, 'net_nano', v_net));
  return jsonb_build_object('ok', true, 'replayed', false,
    'stars', v_stars, 'gross_nano', v_gross, 'fee_nano', v_fee,
    'net_nano', v_net, 'wallet_balance', v_wallet.balance,
    'available_stars', v_bal - v_stars, 'nano_per_star', v_rate);
end $function$;

-- 4) Channel stats: eligibility truth for the Monetization screen
--    (why views/earnings are 0: below min subscribers, switched
--    off, or Admin-disabled) instead of silent zeros.
create or replace function public.flash_ads_channel_stats(p_chat uuid)
returns jsonb
language plpgsql
stable security definer
set search_path to 'public'
as $function$
declare v_me uuid := auth.uid(); v_cfg jsonb := public.flash_ads_cfg();
  v_subs bigint; v_enabled boolean; v_admin_off boolean;
  v_min bigint := coalesce((v_cfg->>'min_subscribers')::bigint, 100);
begin
  if not (public.is_owner_or_admin()
      or exists (select 1 from public.chats
                 where id = p_chat and owner_id = v_me)
      or public.is_chat_admin(p_chat)) then
    raise exception 'channel_admin_only'; end if;
  select count(*) into v_subs from public.chat_members
   where chat_id = p_chat;
  select coalesce(ads_enabled, true), coalesce(admin_disabled, false)
    into v_enabled, v_admin_off
    from public.flash_ads_channel_settings where chat_id = p_chat;
  v_enabled := coalesce(v_enabled, true);
  v_admin_off := coalesce(v_admin_off, false);
  return jsonb_build_object(
    'chat_id', p_chat,
    'ads_enabled', v_enabled,
    'admin_disabled', v_admin_off,
    'subscribers', v_subs,
    'min_subscribers', v_min,
    'eligible', v_enabled and not v_admin_off and v_subs >= v_min
      and coalesce((v_cfg->>'enabled')::boolean, true),
    'impressions', (select count(*) from public.flash_ads_impressions
      where chat_id = p_chat and viewed_at is not null),
    'clicks', (select count(*) from public.flash_ads_impressions
      where chat_id = p_chat and clicked_at is not null),
    'earned_nano', (select coalesce(sum(owner_share_nano),0)
      from public.flash_ads_impressions
      where chat_id = p_chat and viewed_at is not null),
    'config', v_cfg);
end $function$;

-- 5) Refund hold: lock the campaign row (concurrent stop/view
--    completion could double-refund) and use a stable idempotency
--    key (epoch-second keys defeated replay protection).
create or replace function public.flash_ads_refund_hold(p_campaign uuid)
returns bigint
language plpgsql
security definer
set search_path to 'public'
as $function$
declare c public.flash_ads_campaigns; v_amount bigint;
begin
  select * into c from public.flash_ads_campaigns
   where id = p_campaign for update;
  if not found then return 0; end if;
  v_amount := coalesce(c.held_nano, 0);
  if v_amount <= 0 then return 0; end if;
  update public.flash_ads_campaigns
     set held_nano = 0, refunded_nano = refunded_nano + v_amount,
         updated_at = now()
   where id = p_campaign;
  perform public.flash_ads_wallet_move(c.advertiser_id, v_amount,
    'ads_budget_refund', public.flash_ads_platform_owner(),
    'ads-refund-' || p_campaign::text || '-' ||
      c.refunded_nano::text,
    'Flash Ads: refund of unspent budget', null);
  return v_amount;
end $function$;

-- 6) Advertiser stop + refund (was Admin-only; advertiser could
--    only pause forever with the budget held).
create or replace function public.flash_ads_stop(p_campaign uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare c public.flash_ads_campaigns; v_refund bigint := 0;
begin
  select * into c from public.flash_ads_campaigns
   where id = p_campaign for update;
  if not found or c.advertiser_id <> auth.uid() then
    raise exception 'campaign_not_found'; end if;
  if c.status = 'pending' then
    update public.flash_ads_campaigns
       set status = 'stopped', updated_at = now() where id = p_campaign;
  elsif c.status in ('approved', 'paused') then
    update public.flash_ads_campaigns
       set status = 'stopped', updated_at = now() where id = p_campaign;
    v_refund := public.flash_ads_refund_hold(p_campaign);
  else
    raise exception 'campaign_state_invalid';
  end if;
  return jsonb_build_object('ok', true, 'status', 'stopped',
    'refunded_nano', v_refund);
end $function$;

-- 7) View billing must re-check the channel switch at bill time:
--    a token served before Switch Off / Admin-disable must not
--    bill afterwards. Clicks count only on a viewed, still-live ad.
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
  if public.flash_is_premium(v_me) then
    return jsonb_build_object('ok', true, 'premium_no_ads', true); end if;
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

create or replace function public.flash_ads_click(p_token uuid)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare i public.flash_ads_impressions; c_status text;
begin
  select * into i from public.flash_ads_impressions
    where id = p_token for update;
  if not found or i.viewer_id <> auth.uid() then
    raise exception 'ad_token_invalid'; end if;
  if i.clicked_at is not null then
    return jsonb_build_object('ok', true, 'replayed', true); end if;
  -- A click without a counted view, or after the campaign stopped,
  -- must not inflate advertiser/channel stats.
  select status into c_status from public.flash_ads_campaigns
   where id = i.campaign_id;
  if i.viewed_at is null or c_status <> 'approved' then
    return jsonb_build_object('ok', true, 'not_counted', true);
  end if;
  update public.flash_ads_impressions set clicked_at = now() where id = i.id;
  update public.flash_ads_campaigns
     set clicks_count = clicks_count + 1, updated_at = now()
   where id = i.campaign_id;
  return jsonb_build_object('ok', true);
end $function$;
