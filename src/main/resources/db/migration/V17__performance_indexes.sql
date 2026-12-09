-- Performance indexes identified across hot read/write/maintenance paths:
--  - Top-level live channel history & thread reply counts (index-only scans)
--  - Covering unread count indexes with INCLUDE (author_id)
--  - Partial conversation thread reply index (excluding NULL top-level rows)
--  - Missing FK cascade index on message_saves(conversation_message_id)
--  - Missing lookup indexes on link_previews(image_key), users(lower(email)),
--    secret_shares(coalesce(opened_at, revoked_at, expires_at))
--  - Live-id reconcile index on messages(id) where deleted_at is null
--  - Covering membership ACL indexes with INCLUDE (channel_id / conversation_id)
--
-- Newly added indexes use IF NOT EXISTS so operators on very large installs can pre-create them
-- CONCURRENTLY before applying V17. Replaced indexes (ix_conv_messages_parent,
-- ix_messages_channel_live, ix_conv_messages_created, ix_message_mentions_user,
-- ix_channel_members_user, ix_conversation_members_user) are dropped and rebuilt in-transaction;
-- plan a brief maintenance window on multi-million-row installs.

create index if not exists ix_messages_channel_toplevel_live
    on messages (channel_id, created_at desc, id desc)
    where parent_id is null and deleted_at is null;

create index if not exists ix_messages_parent_live
    on messages (parent_id, created_at)
    where parent_id is not null and deleted_at is null;

drop index if exists ix_conv_messages_parent;
create index if not exists ix_conv_messages_parent
    on conversation_messages (parent_id, created_at, id)
    where parent_id is not null;

drop index if exists ix_messages_channel_live;
create index if not exists ix_messages_channel_live
    on messages (channel_id, created_at)
    include (author_id)
    where deleted_at is null;

drop index if exists ix_conv_messages_created;
create index if not exists ix_conv_messages_created
    on conversation_messages (conversation_id, created_at)
    include (author_id);

drop index if exists ix_message_mentions_user;
create index if not exists ix_message_mentions_user
    on message_mentions (user_id, message_id);

create unique index if not exists ux_link_previews_image_key
    on link_previews (image_key)
    where image_key is not null;

create index if not exists ix_message_saves_conv_message
    on message_saves (conversation_message_id)
    where conversation_message_id is not null;

create index if not exists ix_secret_shares_ended_at
    on secret_shares (coalesce(opened_at, revoked_at, expires_at));

create index if not exists ix_messages_id_live
    on messages (id)
    where deleted_at is null;

create index if not exists ix_users_email_lower
    on users (lower(email))
    where email is not null;

drop index if exists ix_channel_members_user;
create index if not exists ix_channel_members_user
    on channel_members (user_id)
    include (channel_id);

drop index if exists ix_conversation_members_user;
create index if not exists ix_conversation_members_user
    on conversation_members (user_id)
    include (conversation_id);
