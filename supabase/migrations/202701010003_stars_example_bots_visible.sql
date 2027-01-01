-- Stars example bots existed and were active, but had no chat with
-- the owner, so they never showed in his chat list. Seed the direct
-- chats (idempotent) with the bot welcome, exactly like opening
-- each bot and pressing Start.
do $$
declare
  v_owner uuid;
  v_bot public.bots%rowtype;
  v_chat uuid;
  v_keyboard jsonb;
begin
  select id into v_owner from public.profiles
   where username = 'naruto' and role = 'owner' limit 1;
  if v_owner is null then return; end if;
  for v_bot in
    select * from public.bots
     where username in ('flashxstarsbot', 'flashxshopbot',
                        'flashxdonatebot')
       and is_active and deleted_at is null
  loop
    select c.id into v_chat from public.chats c
      join public.chat_members m
        on m.chat_id = c.id and m.user_id = v_owner
     where c.bot_id = v_bot.id and c.type = 'direct'
     limit 1;
    if v_chat is null then
      insert into public.chats(type, title, username, owner_id, bot_id)
      values ('direct', v_bot.display_name, null, v_owner, v_bot.id)
      returning id into v_chat;
      insert into public.chat_members(chat_id, user_id, role)
      values (v_chat, v_owner, 'member')
      on conflict do nothing;
    end if;
    if not exists (select 1 from public.messages
                    where chat_id = v_chat) then
      v_keyboard := case v_bot.username
        when 'flashxshopbot' then
          '[["/catalog","/buy"],["/balance","/help"]]'::jsonb
        when 'flashxdonatebot' then
          '[["/donate","/test"],["/balance","/help"]]'::jsonb
        else '[["/test","/balance"],["/invoice","/help"]]'::jsonb
      end;
      -- stars_example_send expects button objects; build them.
      select jsonb_agg(row_buttons) into v_keyboard from (
        select jsonb_agg(jsonb_build_object('text', btn)) row_buttons
          from jsonb_array_elements(v_keyboard) r(row_arr),
               lateral jsonb_array_elements_text(r.row_arr) b(btn)
         group by r.row_arr
      ) rows;
      perform public.stars_example_send(v_chat, v_bot.id,
        coalesce(nullif(v_bot.welcome_message, ''),
                 v_bot.description, v_bot.display_name),
        v_keyboard);
    end if;
  end loop;
end $$;
