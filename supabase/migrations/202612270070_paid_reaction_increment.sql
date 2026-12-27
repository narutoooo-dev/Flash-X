-- Star Reaction: original messages.sendPaidReaction count is the
-- INCREMENT sent this time, not the cumulative total. The old RPC
-- treated p_stars as the total, so sending 10000 on a post already
-- at 10000 charged 0 and the chip reverted 20K -> 10K with ghost
-- text after the undo window. Now each send adds, charges the
-- increment, credits 85% revenue, and random_id deduplicates a
-- retried request so it can never double-charge.
drop function if exists public.flash_paid_reaction(uuid, uuid, bigint);

create or replace function public.flash_paid_reaction(
  p_chat uuid, p_message uuid, p_stars bigint,
  p_random_id text default null)
returns jsonb
language plpgsql
security definer
set search_path to 'public'
as $function$
declare
  v_chat public.chats;
  v_existing bigint;
  v_total bigint;
  v_balance bigint;
  v_credit bigint;
  v_key text;
begin
  if auth.uid() is null or not public.is_chat_member(p_chat) then
    raise exception 'not_a_member';
  end if;
  select * into v_chat from public.chats where id = p_chat;
  if not found then raise exception 'CHAT_ID_INVALID'; end if;
  if v_chat.type <> 'channel'
     or not coalesce(v_chat.paid_reactions_enabled, false) then
    raise exception 'paid_reactions_disabled';
  end if;
  if not exists (select 1 from public.messages
                  where id = p_message and chat_id = p_chat) then
    raise exception 'MSG_ID_INVALID';
  end if;
  if coalesce(p_stars, 0) <= 0 then
    raise exception 'STARS_AMOUNT_INVALID';
  end if;
  -- Dedupe a retried request: same random_id already charged.
  v_key := case when coalesce(p_random_id, '') <> ''
                then 'paid_reaction:' || auth.uid()::text || ':'
                     || p_random_id
                else gen_random_uuid()::text end;
  if exists (select 1 from public.stars_ledger
              where idempotency_key = v_key) then
    select coalesce(stars_amount, 0) into v_existing
      from public.message_reactions
     where message_id = p_message and user_id = auth.uid()
       and emoji = 'paid';
    return jsonb_build_object('stars', coalesce(v_existing, 0),
                              'charged', 0, 'duplicate', true);
  end if;
  insert into public.stars_balances(user_id, balance)
  values (auth.uid(), 0) on conflict (user_id) do nothing;
  select balance into v_balance from public.stars_balances
   where user_id = auth.uid() for update;
  if coalesce(v_balance, 0) < p_stars then
    raise exception 'STARS_BALANCE_TOO_LOW';
  end if;
  update public.stars_balances
     set balance = balance - p_stars, updated_at = now()
   where user_id = auth.uid()
   returning balance into v_balance;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
                                  ref_type, ref_id, actor_id,
                                  idempotency_key)
  values (auth.uid(), -p_stars, v_balance, 'paid_reaction',
          'chat', p_chat::text, auth.uid(), v_key);
  v_credit := (p_stars * 850) / 1000;
  if v_chat.owner_id is not null and v_chat.owner_id <> auth.uid()
     and v_credit > 0 then
    insert into public.stars_balances(user_id, balance)
    values (v_chat.owner_id, 0) on conflict (user_id) do nothing;
    update public.stars_balances
       set balance = balance + v_credit, updated_at = now()
     where user_id = v_chat.owner_id
     returning balance into v_balance;
    insert into public.stars_ledger(user_id, delta, balance_after,
                                    kind, ref_type, ref_id, actor_id,
                                    idempotency_key)
    values (v_chat.owner_id, v_credit, v_balance,
            'paid_reaction_revenue', 'chat', p_chat::text,
            auth.uid(), v_key || ':revenue');
  end if;
  insert into public.message_reactions(chat_id, message_id, user_id,
                                       emoji, stars_amount)
  values (p_chat, p_message, auth.uid(), 'paid', p_stars)
  on conflict (message_id, user_id, emoji)
  do update set stars_amount =
    public.message_reactions.stars_amount + excluded.stars_amount
  returning stars_amount into v_total;
  return jsonb_build_object('stars', v_total, 'charged', p_stars,
                            'revenue', v_credit);
end;
$function$;

revoke all on function public.flash_paid_reaction(uuid, uuid, bigint, text)
  from public;
grant execute on function public.flash_paid_reaction(uuid, uuid, bigint, text)
  to authenticated;
