-- Persist the identity provider's email_verified claim on the user row so outbound notification
-- mail can refuse to send to unverified addresses.
--
-- Previously UserService.upsert stored whatever email claim arrived on the token and used
-- email_verified only for realm-migration account relinking. With open self-registration or an IdP
-- that issues tokens before verifying email, an account could carry somebody else's address and
-- cause the server to mail it.
--
-- Existing rows start unverified (false) and become verified at the user's next sign-in once
-- UserService sees a token carrying email_verified=true (findUnchanged compares this column, so the
-- first request with a verified token falls through to upsert once and settles). Deployments whose
-- IdP does not send email_verified can set ichat.mail.require-verified-email=false.
alter table users
    add column email_verified boolean not null default false;
