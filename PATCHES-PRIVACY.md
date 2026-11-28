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

## 本地构建说明（源码包内）
- 原生子模块（td、ffmpeg、tgcalls、boringssl 等 20 个）在源码包里是空目录，首次构建前先拉齐：
  `git submodule update --init --recursive`（需要本目录是 git 仓库，本包已含 .git）
  或直接用 GitHub Actions：仓库里的 .github/workflows/build.yml 已配好（普通 ubuntu runner，只编 assembleRelease）。
- 构建需要：JDK 25、Android SDK（platform android-37.0、build-tools 37.0.0）、NDK 27.3.13750724、cmake 3.22.1。
- 签名与 API 参数走环境变量/仓库 secrets：KEYSTORE_JKS、KEYSTORE_PASSWORD、KEY_ALIAS、KEY_PASSWORD、API_ID、API_HASH、GOOGLE_SERVICES_JSON（见 workflow 文件）。本地构建把 keystore 放好后在 TMessagesProj_App 里按同样变量名提供即可。
- 命令：`./gradlew assembleRelease`，产物在 TMessagesProj_App/build/outputs/apk/release/。

## v1.1 修订（2026-11-28 晚）：导入支持两步验证
- 原 v1 限制「非首个导入账号开了 Telegram 两步验证会算失败」已修：importNext 遇 SESSION_PASSWORD_NEEDED 时走 handleTwoStep 流程——对该槽位取 account.getPassword 参数（含密码提示 hint），逐个账号弹窗让用户输入该账号的云密码，用 SRPHelper.getX/startCheck 算 SRP 后调 auth.checkPassword，成功即激活该账号；输错可重输（PASSWORD_HASH_INVALID 回到弹窗），SRP_ID_INVALID 自动刷新参数重试一次，取消则该账号计失败、继续下一个。
- 第一个账号（登录页导入）仍走 LoginActivity 原生的密码页流程，不变。

## 共存版（2026-11-29）：改包名与官方版并存
- 用户不想卸载官方 Nekogram，故改 applicationId：gradle.properties 的 APP_PACKAGE 改为 tw.nekomimi.nekogram.privacy；ContactsController 里 5 处硬编码的系统账号类型、res/xml/auth.xml 与 sync_contacts.xml 的 accountType、auth_menu.xml 的 targetPackage 同步改新包名；各 Provider 的 authorities 本来就是 ${applicationId} 占位符，自动跟随。
- 应用显示名改为「Nekogram Privacy」（strings_neko.xml 的 Nekogram 字符串，仅用作桌面标签）方便区分两个图标。
- 构建用的占位 google-services.json 已同步换成新包名（GOOGLE_SERVICES_JSON secret 已更新）；FCM 推送原本就可能不可用，不受影响。
- 注意：包名不同 = 全新独立安装，数据与官方版互不相通；官方版导出的 .nkbak 备份文件可以在本版导入（格式与包名无关）。
