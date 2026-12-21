-- Inbox: keep each email's formatted (HTML) version, cleaned of scripts and other unsafe parts, so it shows
-- like it does in Gmail or Outlook. NULL = not read yet (filled the first time the email is opened);
-- an empty string = the email has no HTML version (plain text only).
ALTER TABLE mail_messages ADD COLUMN body_html TEXT;
