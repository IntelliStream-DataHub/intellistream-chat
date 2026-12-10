-- Unread self-DM email notification watermarks on conversation_members.
--
-- Lets the unread-email sweep notify users when an automated agent (via MCP / API key) or
-- /remind me posts to their self-DM ("You") while they are away from the app, using the user's
-- account email preferences (enabled, delay, repeat cooldown).
--
-- Seed existing rows with last_email_message_at = now() so upgrading never emails historical
-- unread self-DM backlogs.

alter table conversation_members
    add column last_email_notified_at timestamptz,
    add column last_email_message_at timestamptz;

update conversation_members
   set last_email_message_at = now()
 where last_email_message_at is null;

-- Index-only lookback range scan for recent conversation messages during the unread-email sweep.
create index if not exists ix_conv_messages_created_conv
    on conversation_messages (created_at, conversation_id);
