-- Charge for Messages (original): non-contact sender pays the
-- recipient's Stars price per message; recipient earns 85%.
-- Exceptions: recipient's contacts, paid_message_exceptions with
-- require_payment=false, no_paid_messages privacy exceptions, and
-- an existing conversation where the recipient already replied.
do $$
declare v_def text;
begin
  select pg_get_functiondef(oid) into v_def from pg_proc
   where pronamespace = 'public'::regnamespace
     and proname = 'flash_profiles_for';
  if v_def not like '%_send_paid_messages_stars%' then
    v_def := replace(v_def,
      '''_close_friend'',',
      '''_send_paid_messages_stars'', case'
      || ' when auth.uid() is null or auth.uid() = r.id then 0'
      || ' when exists (select 1 from public.contacts c'
      || ' where c.owner_id = r.id and c.contact_id = auth.uid()) then 0'
      || ' when exists (select 1 from public.paid_message_exceptions e'
      || ' where e.owner_id = r.id and e.user_id = auth.uid()'
      || ' and not e.require_payment) then 0'
      || ' when exists (select 1 from public.chats ch'
      || ' join public.chat_members a on a.chat_id = ch.id'
      || ' and a.user_id = auth.uid()'
      || ' join public.chat_members b on b.chat_id = ch.id'
      || ' and b.user_id = r.id'
      || ' join public.messages m on m.chat_id = ch.id'
      || ' and m.sender_id = r.id where ch.type = ''direct'') then 0'
      || ' else coalesce((select (us.privacy ->> ''paid_stars'')::bigint'
      || ' from public.user_settings us where us.user_id = r.id), 0) end,'
      || ' ''_close_friend'',');
    execute v_def;
  end if;
end $$;

create or replace function public.flash_charge_paid_message()
returns trigger language plpgsql security definer
set search_path to 'public' as $function$
declare
  v_recipient uuid; v_price bigint; v_balance bigint;
  v_earn bigint; v_key text;
begin
  if new.sender_id is null or new.chat_id is null then return new; end if;
  if not exists (select 1 from public.chats
                  where id = new.chat_id and type = 'direct') then
    return new;
  end if;
  select user_id into v_recipient from public.chat_members
   where chat_id = new.chat_id and user_id <> new.sender_id limit 1;
  if v_recipient is null then return new; end if;
  select coalesce((privacy ->> 'paid_stars')::bigint, 0) into v_price
    from public.user_settings where user_id = v_recipient;
  if coalesce(v_price, 0) <= 0 then return new; end if;
  if exists (select 1 from public.contacts
              where owner_id = v_recipient
                and contact_id = new.sender_id)
     or exists (select 1 from public.paid_message_exceptions
                 where owner_id = v_recipient
                   and user_id = new.sender_id
                   and not require_payment)
     or exists (select 1 from public.messages
                 where chat_id = new.chat_id
                   and sender_id = v_recipient) then
    return new;
  end if;
  v_key := 'paid_message:' || coalesce(new.client_msg_id,
                                        new.id::text);
  if exists (select 1 from public.stars_ledger
              where idempotency_key = v_key) then
    return new;
  end if;
  insert into public.stars_balances(user_id, balance)
  values (new.sender_id, 0) on conflict (user_id) do nothing;
  select balance into v_balance from public.stars_balances
   where user_id = new.sender_id for update;
  if coalesce(v_balance, 0) < v_price then
    raise exception 'stars_insufficient_paid_message';
  end if;
  v_earn := floor(v_price * 85 / 100.0)::bigint;
  update public.stars_balances
     set balance = balance - v_price, updated_at = now()
   where user_id = new.sender_id
   returning balance into v_balance;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
      ref_type, ref_id, idempotency_key, actor_id)
  values (new.sender_id, -v_price, v_balance, 'paid_message',
          'message', new.id::text, v_key, v_recipient);
  insert into public.stars_balances(user_id, balance)
  values (v_recipient, 0) on conflict (user_id) do nothing;
  update public.stars_balances
     set balance = balance + v_earn, updated_at = now()
   where user_id = v_recipient
   returning balance into v_balance;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
      ref_type, ref_id, idempotency_key, actor_id)
  values (v_recipient, v_earn, v_balance, 'paid_message',
          'message', new.id::text, v_key || ':earn', new.sender_id);
  return new;
end $function$;
drop trigger if exists flash_charge_paid_message on public.messages;
create trigger flash_charge_paid_message
  before insert on public.messages
  for each row execute function public.flash_charge_paid_message();
