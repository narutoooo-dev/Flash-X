-- Profile GRAM card: Admin-controlled fiat estimate only (no fake rate),
-- wallet_peer returns fiat config needed by original card, and profile
-- Posts tab is data-driven from real pinned stories when available.
-- Internal wallet remains server ledger only: not TON/blockchain.

create or replace function public.wallet_peer(p_user uuid) returns jsonb
language plpgsql security definer set search_path = public as $$
declare me uuid := auth.uid(); a public.wallet_accounts; allowed boolean := false; cfg jsonb := public.wallet_cfg();
begin
  if me is null then raise exception 'not_authenticated'; end if;
  a := public.wallet_ensure(p_user);
  if me = p_user or public.is_owner_or_admin() then allowed := true;
  elsif a.balance_visibility = 'everyone' then allowed := true;
  elsif a.balance_visibility = 'contacts' and exists (
    select 1 from public.contacts where owner_id = p_user and contact_id = me) then allowed := true;
  end if;
  return jsonb_build_object(
    'user_id', p_user,
    'address', case when allowed then 'flash:' || p_user::text else null end,
    'visible', allowed,
    'balance', case when allowed then a.balance else null end,
    'config', jsonb_build_object(
      'fiat_currency', coalesce(cfg->>'fiat_currency',''),
      'fiat_rate_per_gram', coalesce((cfg->>'fiat_rate_per_gram')::numeric,0)));
end $$;

-- Replace admin config with defaulted fiat params. Null preserves existing
-- fiat values so old Admin 6-arg named calls keep working and do not erase rate.
-- Empty currency / zero rate explicitly hides estimate.
create or replace function public.admin_wallet_config(
  p_enabled boolean, p_premium_only boolean, p_fee_bps int,
  p_fee_min_nano bigint, p_daily_limit_nano bigint, p_min_transfer_nano bigint,
  p_fiat_currency text default null, p_fiat_rate_per_gram numeric default null) returns jsonb
language plpgsql security definer set search_path = public as $$
declare old jsonb := public.wallet_cfg(); v jsonb; cur text; rate numeric;
begin
  perform public.admin_assert();
  if p_fee_bps < 0 or p_fee_bps > 5000 or p_fee_min_nano < 0
     or p_daily_limit_nano < 0 or p_min_transfer_nano < 0 then raise exception 'bad_config'; end if;
  cur := case when p_fiat_currency is null then coalesce(old->>'fiat_currency','')
              else upper(trim(p_fiat_currency)) end;
  rate := case when p_fiat_rate_per_gram is null
               then coalesce((old->>'fiat_rate_per_gram')::numeric,0)
               else p_fiat_rate_per_gram end;
  if cur <> '' and cur !~ '^[A-Z]{3}$' then raise exception 'bad_fiat_currency'; end if;
  if rate < 0 or rate > 1000000000 then raise exception 'bad_fiat_rate'; end if;
  if cur = '' then rate := 0; end if;
  if rate = 0 then cur := ''; end if;
  v := jsonb_build_object('enabled', p_enabled, 'premium_only', p_premium_only,
    'fee_bps', p_fee_bps, 'fee_min_nano', p_fee_min_nano,
    'daily_limit_nano', p_daily_limit_nano, 'min_transfer_nano', p_min_transfer_nano,
    'fiat_currency', cur, 'fiat_rate_per_gram', rate);
  insert into public.app_config(key, value) values ('wallet_config', v)
    on conflict (key) do update set value = excluded.value, updated_at = now();
  perform public.admin_audit('wallet_config', 'wallet', 'config', v);
  return v;
end $$;

revoke all on function public.wallet_peer(uuid) from public, anon;
grant execute on function public.wallet_peer(uuid) to authenticated;
revoke all on function public.admin_wallet_config(boolean,boolean,int,bigint,bigint,bigint,text,numeric) from public, anon;
grant execute on function public.admin_wallet_config(boolean,boolean,int,bigint,bigint,bigint,text,numeric) to authenticated;
