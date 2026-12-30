# Roadmap

Short, honest list of what may come next. Nothing here is promised or
scheduled; the current focus is backup/restore correctness.

## Near term

- Fresh screenshots for the README and store listing (current ones predate
  the redesign, AMOLED/colour styles and Multi-Device settings).
- Pre-flight diagnostics: one tap checks bot validity, forum mode and the
  admin rights the app needs (Post Messages, Manage Topics, Delete
  Messages, Pin Messages).
- Failed-items inbox: per-file retry / exclude with the error reason shown.
- Charging-only sync option and a per-sync mobile-data cap.

## Later / maybe

- Keep the last few cloud history snapshots with a restore picker, instead
  of relying on the single pinned message Telegram exposes to bots.
- "No backup for N days" reminder notification.
- Notification actions (Pause/Stop) during sync.
- Per-file restore and History search.

## Not planned

- WebDAV / two-way sync / SQLCipher, a premium tier, or MTProto/TDLib
  downloads. The app stays a free, Bot-API-based personal backup tool.
