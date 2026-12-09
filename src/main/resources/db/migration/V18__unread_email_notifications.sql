-- Unread channel email notifications.
--
-- Two independent timing controls, expressed in a three-tier inheritance chain
-- (channel override -> user account default -> server config default):
--   1. email_notify_delay_minutes   how long unread messages must wait before an email goes out
--                                   (1..1440 minutes; server default 15 minutes)
--   2. email_notify_repeat_minutes  minimum cooldown before emailing again if newer unread
--                                   messages arrive while the user still has not read the channel
--                                   (1..1440 minutes; server default 120 minutes / 2 hours)
--
-- NULL in any override column means "inherit from the next tier up", so changing the server or
-- account default moves every un-overridden channel automatically.
--
-- Seed existing memberships with last_email_message_at = now() so rolling out this migration on
-- an existing workspace never sends a storm of emails for historical unread backlogs. New
-- messages arriving after the migration have created_at > last_email_message_at and notify
-- normally.

alter table users
    add column email_notify_enabled boolean not null default true,
    add column email_notify_delay_minutes integer,
    add column email_notify_repeat_minutes integer;

alter table users
    add constraint ck_users_email_delay
        check (email_notify_delay_minutes is null or (email_notify_delay_minutes >= 1 and email_notify_delay_minutes <= 1440)),
    add constraint ck_users_email_repeat
        check (email_notify_repeat_minutes is null or (email_notify_repeat_minutes >= 1 and email_notify_repeat_minutes <= 1440));

alter table channel_members
    add column email_notify_enabled boolean,
    add column email_notify_delay_minutes integer,
    add column email_notify_repeat_minutes integer,
    add column last_email_notified_at timestamptz,
    add column last_email_message_at timestamptz;

alter table channel_members
    add constraint ck_channel_members_email_delay
        check (email_notify_delay_minutes is null or (email_notify_delay_minutes >= 1 and email_notify_delay_minutes <= 1440)),
    add constraint ck_channel_members_email_repeat
        check (email_notify_repeat_minutes is null or (email_notify_repeat_minutes >= 1 and email_notify_repeat_minutes <= 1440));

update channel_members
   set last_email_message_at = now()
 where last_email_message_at is null;

-- Lets the periodic unread-email sweep find channels with live messages inside the lookback window
-- via an index-only range scan instead of scanning every quiet channel's memberships on every poll.
create index if not exists ix_messages_live_created_channel
    on messages (created_at, channel_id)
    where deleted_at is null;

-- Lets the periodic unread-email sweep find channels with recent live messages via an index-only
-- range scan on the hot tail instead of scanning all channel_members for quiet channels.
create index if not exists ix_messages_live_created_channel
    on messages (created_at, channel_id)
    where deleted_at is null;
