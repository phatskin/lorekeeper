---
layout: default
title: Lorekeeper Privacy Policy
---

# Lorekeeper Privacy Policy

Lorekeeper is an independent Android audiobook player for a user's Plex
library. Normal library browsing, playback, downloads, bookmarks, progress, and
appearance settings are stored on the device and communicate directly with the
user's Plex server.

The optional feedback flow requires explicit consent. A user-selected bug
report, feedback item, or feature request may include a description, optional
contact email, screenshots, and sanitized diagnostic data. Technical metadata
such as app version, device model, Android version, network state, playback
state, and Plex connection state may be collected with the report.

When configured, reports are queued locally and sent to the Lorekeeper Google
Apps Script endpoint. Report fields are stored in a private Google Sheet and
screenshots or diagnostic ZIP archives are stored in private Google Drive
storage. A stable report ID links the records. The app waits for a valid backend
acknowledgement before showing a report as sent.

The diagnostic journal retains up to ten hours of sanitized history. A user may
select a two-hour or ten-hour archive. User-initiated email export creates a
sanitized ZIP and opens an email composer; Lorekeeper does not send email or
verify delivery. Local email-export files are bounded by the app's seven-day
cleanup policy, separately from pending report attachments and the rolling
journal.

Users may delete local reports and request backend deletion using the supported
report capability. Provider backups, email copies, external downloads, and
other copies cannot be guaranteed to disappear immediately.

See the repository privacy policy for the detailed implementation description.
