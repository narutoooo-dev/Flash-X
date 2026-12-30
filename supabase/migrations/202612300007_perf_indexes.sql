-- 202612300007_perf_indexes
-- Flash X final overnight round 2026-12-30, from full-audit server
-- 202612300102_fullaudit_perf. Additive indexes only, no drops:
-- hot FK columns that had no leading index (cascade deletes and
-- dialog/member lookups seq-scanned). Tables are tiny today, so
-- plain CREATE INDEX locks are sub-second; adding them now is
-- exactly when it is cheap. Duplicate-index drops from the audit
-- are deliberately NOT included (separate approval).

create index if not exists idx_bot_chat_members_chat
  on public.bot_chat_members(chat_id);
create index if not exists idx_call_signals_chat
  on public.call_signals(chat_id);
create index if not exists idx_business_auto_reply_log_chat
  on public.business_auto_reply_log(chat_id);
create index if not exists idx_announcement_events_announcement
  on public.announcement_events(announcement_id);
create index if not exists idx_chat_join_requests_invite
  on public.chat_join_requests(invite_id);
create index if not exists idx_channel_giveaways_message
  on public.channel_giveaways(message_id);
create index if not exists idx_chat_members_user_role_chat
  on public.chat_members(user_id, role, chat_id);
