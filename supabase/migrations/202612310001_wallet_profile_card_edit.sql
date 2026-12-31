-- Editable profile wallet card (Balance chip + ProfileWalletCardDialog,
-- original components) on the internal server GRAM ledger.
-- The owner picks up to 3 owned unique gifts to put on the card
-- (stickers + first one is the card backdrop, original semantics) and
-- who may see the balance chip/card. Empty card_gift_ids keeps the
-- previous automatic top-gifts behaviour. Nothing is deleted.

alter table public.wallet_accounts
  add column if not exists card_gift_ids uuid[] not null default '{}';

-- Save card gifts and/or balance visibility for the caller only.
-- Null argument = leave unchanged. Gifts must be the caller's own
-- unique (serial-numbered) gifts still in 'owned' status; putting a
-- gift on the public card also marks it displayed so other accounts
-- can read it through the existing gift_ownership RLS.
create or replace function public.wallet_card_set(
  p_gift_ids uuid[] default null, p_visibility text default null)
returns jsonb
language plpgsql security definer set search_path = public as $$
declare me uuid := auth.uid(); ids uuid[];
begin
  if me is null then raise exception 'not_authenticated'; end if;
  perform public.wallet_ensure(me);
  if p_visibility is not null then
    if p_visibility not in ('everyone','contacts','nobody') then
      raise exception 'bad_visibility';
    end if;
    update public.wallet_accounts
       set balance_visibility = p_visibility, updated_at = now()
     where user_id = me;
  end if;
  if p_gift_ids is not null then
    select coalesce(array_agg(distinct x), '{}') into ids
      from unnest(p_gift_ids) as x;
    -- preserve the owner's chosen order (first = card backdrop)
    select coalesce(array_agg(x order by ord), '{}') into ids
      from (select x, min(ord) as ord
              from unnest(p_gift_ids) with ordinality as t(x, ord)
             group by x) s;
    if coalesce(array_length(ids, 1), 0) > 3 then
      raise exception 'too_many_card_gifts';
    end if;
    if exists (
      select 1 from unnest(ids) as x
       where not exists (
         select 1 from public.gift_ownership g
          where g.id = x and g.owner_id = me
            and g.status = 'owned' and g.serial_number is not null)
    ) then
      raise exception 'card_gift_not_owned';
    end if;
    update public.gift_ownership
       set is_displayed = true
     where id = any(ids) and owner_id = me and not is_displayed;
    update public.wallet_accounts
       set card_gift_ids = ids, updated_at = now()
     where user_id = me;
  end if;
  return public.wallet_me();
end $$;

-- wallet_me now also returns the editable card state.
create or replace function public.wallet_me() returns jsonb
language plpgsql security definer set search_path = public as $$
declare me uuid := auth.uid(); a public.wallet_accounts;
begin
  if me is null then raise exception 'not_authenticated'; end if;
  a := public.wallet_ensure(me);
  return jsonb_build_object('balance', a.balance, 'frozen', a.frozen,
    'freeze_reason', a.freeze_reason, 'visibility', a.balance_visibility,
    'card_gift_ids', to_jsonb(a.card_gift_ids),
    'address', 'flash:' || me::text, 'config', public.wallet_cfg(),
    'internal', true);
end $$;

-- wallet_peer: same privacy gate as 202612280005, plus the chosen
-- card gifts (only when the balance itself is visible to the caller)
-- and, for the owner/admin, the current visibility for the editor.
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
    'card_gift_ids', case when allowed then to_jsonb(a.card_gift_ids) else '[]'::jsonb end,
    'visibility', case when me = p_user or public.is_owner_or_admin()
                       then a.balance_visibility else null end,
    'config', jsonb_build_object(
      'fiat_currency', coalesce(cfg->>'fiat_currency',''),
      'fiat_rate_per_gram', coalesce((cfg->>'fiat_rate_per_gram')::numeric,0)));
end $$;

revoke all on function public.wallet_card_set(uuid[], text) from public, anon;
grant execute on function public.wallet_card_set(uuid[], text) to authenticated;
revoke all on function public.wallet_me() from public, anon;
grant execute on function public.wallet_me() to authenticated;
revoke all on function public.wallet_peer(uuid) from public, anon;
grant execute on function public.wallet_peer(uuid) to authenticated;
