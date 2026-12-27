-- Flash X: GRAM transactions pagination. wallet_history gains p_offset
-- so the Monetization GRAM tab pages through the ledger instead of
-- re-returning page 1 forever (infinite repeat while scrolling).
drop function if exists public.wallet_history(integer);
create or replace function public.wallet_history(
  p_limit integer default 50, p_offset integer default 0)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
set plan_cache_mode to 'force_generic_plan'
as $function$
declare me uuid := auth.uid();
begin
  if me is null then raise exception 'not_authenticated'; end if;
  return coalesce((select jsonb_agg(row_to_json(t) order by t.created_at desc) from (
    select id, delta, balance_after, kind, counterparty_id, fee, comment, chat_id, created_at
    from public.wallet_ledger where user_id = me
    order by created_at desc
    limit least(greatest(coalesce(p_limit,50),1),200)
    offset greatest(coalesce(p_offset,0),0)) t), '[]'::jsonb);
end $function$;
revoke all on function public.wallet_history(integer, integer) from public;
grant execute on function public.wallet_history(integer, integer) to authenticated;
