# Lorekeeper privacy policy

Last reviewed: 2026-12-10

This policy describes the current Lorekeeper implementation. Lorekeeper is an
independent Android audiobook player for a user's Plex library. Normal playback
and library use are separate from the optional feedback and diagnostic features.

## Data used by normal audiobook features

Lorekeeper communicates directly with Plex to authenticate through Plex's PIN
flow, discover libraries and media, stream audio, download audio for offline
playback, and synchronize listening progress. Plex credentials are not stored by
Lorekeeper as a password. Access tokens and server metadata are stored locally
using the app's Android storage mechanisms.

The app stores audiobook metadata, chapter metadata, playback positions,
bookmarks, story-completion preferences, appearance settings, download records,
and downloaded audio on the device. These records are not sent to Lorekeeper's
feedback service as part of ordinary playback.

## Optional feedback and diagnostics

Users may submit a bug report, general feedback, or feature request. Submission
is explicit and requires user consent. A report may contain:

- The user's selected description, category, and bug-specific fields.
- An optional contact email supplied by the user.
- Optional screenshots selected by the user.
- Optional sanitized diagnostics selected by the user.
- Automatically collected technical metadata such as app version, build,
  device model, Android version, network state, playback state, and Plex
  connection state.

Feedback and diagnostics are queued locally for offline delivery. When
configured, the existing Google Apps Script endpoint receives the report and
stores report fields in a private Google Sheet. Screenshot files and diagnostic
ZIP archives are stored in private Google Drive storage associated with the
report ID. The service returns a backend acknowledgement and a deletion
capability; the app does not classify a report as sent merely because an HTTP
request succeeded.

Diagnostic archives contain structured, sanitized events from the rolling
diagnostic journal. The journal retains up to ten hours of history. Users can
select a two-hour or ten-hour diagnostic period. The app also retains generated
email-export archives locally for up to seven days, subject to cleanup and
available storage. Pending report attachments and the diagnostic journal are
managed separately from those email-export files.

The sanitization layer is intended to remove credentials, tokens, private server
URLs, contact details, audiobook titles, and unnecessary personal information.
Users should review the report and attachments before consenting to submission.

## Email export

Export diagnostics via email is user initiated. Lorekeeper creates a sanitized
ZIP, opens the device email composer with the archive attached through a secure
content URI, and does not send the message automatically. Lorekeeper cannot
verify email delivery. The email address, subject, body, report ID, and archive
are visible to the receiving email application and any recipients selected by
the user.

## Deletion and retention

Users can delete local reports through My Reports. A submitted report can use
the backend deletion capability to scrub its spreadsheet row and move associated
Drive files to the provider's trash. Repeated deletion is intended to be
idempotent. Provider backups, caches, exports, email copies, and items already
downloaded by another party may persist beyond that operation.

Local queued reports, screenshots, diagnostic archives, and export files remain
on the device until their workflow deletes or expires them. The application does
not guarantee deletion from all Android backups or external copies.

## Third-party services

- Plex provides authentication and the audiobook server.
- Google Apps Script, Google Sheets, and Google Drive provide the optional
  feedback storage and attachment path when enabled by the distribution build.
- The user's email provider and email application handle any user-initiated
  diagnostic email.

Lorekeeper does not claim that these third-party services provide a particular
retention period, encryption guarantee, access-control configuration, or
deletion guarantee beyond the behavior documented by their operators and the
current integration.

## Contact and policy decisions

The public support contact, backend operator access policy, and final deletion
contact must be confirmed before publication. Until then, users should use the
approved Lorekeeper repository or the in-app feedback flow for support requests.
