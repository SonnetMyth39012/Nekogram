# Nekogram Privacy — patches on top of Nekogram v13.2.2 (main, 2026-11-28)

Patch script: `patch_all.py` (re-runnable on a fresh clone). New file: `new-files/AccountsBackup.java`.

## Removed (privacy)
- `TMessagesProj/build.gradle`: dropped `com.google.firebase:firebase-analytics` and `io.sentry:sentry-android` dependencies; `SENTRY_DSN` build config forced to empty string.
- Root `build.gradle` + `TMessagesProj_App/build.gradle`: removed the Sentry Gradle plugin and its `sentry {}` config block (no symbol/source uploads).
- `AnalyticsHelper.java` replaced with a no-op stub keeping the original public API (call sites in ApplicationLoader / ActionBarLayout / NekoConfig / SettingsHelper compile unchanged). Nothing is collected or sent; `start()` now deletes the `nekoanalytics` prefs file, wiping the persistent random user id stored by older versions. `isSettingsAvailable()` returns false, so the anonymous-data section disappears from Experimental settings.
- Kept on purpose: Firebase Messaging (push notifications, same as official Telegram) — not an analytics channel.

## Added (feature): one-file multi-account backup
New `tw.nekomimi.nekogram.session.AccountsBackup`:
- Export: collects every activated account's Pyrogram session (reuses `SessionQr.exportSessionData`, made public), packs them into one container (`NKBK` magic, version, count, per-account userId + 271-byte session), encrypts the whole file with AES-GCM + PBKDF2 via the existing `QrEncryption` (password ≥ 8 chars, same scheme as session QR codes), saves via the system file picker as `nekogram-accounts.nkbak`.
- Import: pick file → password → decrypt → accounts already logged in are skipped; the rest are imported with `SessionQr.importAuthKey` (made public) into free account slots and activated with the same steps `LoginActivity.onAuthSuccess` performs.
- Entry points:
  - Neko Settings → “Export all accounts to file” / “Import accounts from file”.
  - Login screen ⋮ menu → “Import accounts from file”: the first account goes through the normal login completion (including the SESSION_PASSWORD_NEEDED two-factor flow, mirroring QR login); the remaining accounts are added to free slots.
- The existing per-account encrypted session QR export/import is untouched.

## Known limits (v1)
- An imported account that has two-factor authentication, when it is not the first/login account, counts as failed (its getUsers call returns SESSION_PASSWORD_NEEDED); import it via the login screen or QR instead.
- Strings are English only (strings_neko.xml), matching several existing Neko strings.
- Not yet compiled: build runs on GitHub Actions (official CI uses a 32-core runner; this machine cannot build Telegram's native stack). Expect a possible fix-up round from the first Actions log.
