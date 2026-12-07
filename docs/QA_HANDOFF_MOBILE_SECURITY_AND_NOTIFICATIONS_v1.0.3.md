# QA Handoff — DayFlow Mobile Security Hardening & Notification Reliability (`v1.0.3` Candidate)

**Document ID:** `QA_HANDOFF_MOBILE_SECURITY_AND_NOTIFICATIONS_v1.0.3`  
**Date:** 2026-12-07  
**From:** DayFlow Mobile Engineering  
**To:** DayFlow QA Team  
**Source Branch:** `main`  
**Current App Version (Pre-Signoff):** `versionName = "1.0.2"`, `versionCode = 3` *(will bump to `1.0.3` / `versionCode = 4` for Play Store after QA sign-off)*  
**Backend Prerequisite:** Backend running `origin/main` commit `b6471ca` or newer (includes rate limits, `POST /api/auth/logout`, refreshed JWT on `change-password`, HTTP `403` suspension, `#RRGGBB` category validation, and HTTP `413` 50k-char note cap).

---

## 1. Scope of Changes Ready for QA

This release candidate addresses two streams:
1. **All 9 items** from [`docs/MOBILE_SECURITY_HANDOFF.md`](MOBILE_SECURITY_HANDOFF.md) (security hardening & backend alignment).
2. **Production Notification Delivery Fixes** (resolving missed background slot reminders on Android 12–16 devices).

---

## 2. How to Build & Point at Your QA Environment

`mobile/app/build.gradle.kts` supports overriding the API endpoint via `-PapiBaseUrl=...` without editing source files.

### Option A — Android Emulator against Local QA Backend (Debug)
```powershell
cd mobile
# Default debug URL is https://10.0.2.2/api/ (debug manifest permits cleartext HTTP & self-signed certs)
.\gradlew.bat assembleDebug -PapiBaseUrl=http://10.0.2.2:5000/api/
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### Option B — Physical Device against QA / Staging HTTPS Backend (Release)
> **Recommended for full coverage:** Items **SEC-5, SEC-6, SEC-7** (`allowBackup="false"`, `SlotAlertReceiver` lock-down, `TokenManager` `EncryptedSharedPreferences` release behavior) and **NOTIF-1..4** (Doze/background exact alarms) should be verified on a **release APK** installed on a physical Android 13–16 device.
```powershell
cd mobile
.\gradlew.bat assembleRelease -PapiBaseUrl=https://<your-qa-host>/api/
adb install -r app\build\outputs\apk\release\app-release.apk
```

> **Google Sign-In Note:** Email/password auth works on any build/device immediately. For Google Sign-In on a locally built APK, ensure the build's signing keystore SHA-1 is registered in Google Cloud OAuth.

---

## 3. QA Test Matrix — Security Hardening (9 Items)

| Test ID | Audit Ref | Feature | Steps to Verify | Expected Result | Pass |
|---|---|---|---|---|:---:|
| **SEC-1** | `C1` | **Forgot Password 60s Cooldown & 429 UI** | 1. Open Auth → **Forgot password?** → submit a valid email.<br>2. Re-open **Forgot password?** immediately.<br>3. Trigger IP rate limit (6+ requests in 15m from QA env). | • Link shows `Forgot password? (Resend in Xs)`.<br>• Dialog button is disabled showing `Resend in Xs` counting down from 60s to 0s.<br>• HTTP `429` displays the clean backend error banner and honors `Retry-After` / `retryAfterSeconds`. | `[ ]` |
| **SEC-2** | `M6-a` | **JWT Refresh on Change Password** | 1. Sign in with email/password.<br>2. Open **Settings → Account Password → Change** and update password.<br>3. Immediately create/update a schedule slot or refresh data. | • Password updates cleanly.<br>• Subsequent API calls continue working with **no `401` forced logout** (fresh JWT persisted from `POST /api/auth/change-password`). | `[ ]` |
| **SEC-3** | `M6-b` | **HTTP `403` Account Suspension (Preserve Offline Queue)** | 1. While signed in, enable Airplane Mode and edit a schedule slot (creates pending offline mutation in Room).<br>2. On QA DB, set `users.is_disabled = true` for this user.<br>3. Re-enable network and trigger sync / API call.<br>4. Re-enable account (`is_disabled = false`) and sign back in. | • App immediately clears JWT and navigates to Auth screen displaying the suspension error message (no silent retry loop).<br>• Local Room `mutation_queue` is **not wiped** on `403`. | `[ ]` |
| **SEC-4** | `M2` | **Server-Side Logout & Sign Out All Devices** | 1. Sign in on Mobile + Web (or capture JWT).<br>2. Tap top-bar **Logout** → verify `POST /api/auth/logout` (`allDevices: false`) fires and old JWT returns `401`.<br>3. Sign in on two sessions; open **Settings → Sign Out All Devices** → confirm. | • Single-device logout revokes the mobile JWT server-side (and still logs out locally if offline).<br>• **Sign Out All Devices** sends `{"allDevices": true}`, invalidates all sessions (including Web), and returns to Auth screen. | `[ ]` |
| **SEC-5** | `M6-c` | **Cloud / ADB Backup Disabled** | Inspect built manifest / APK via `aapt2 dump badging` or `adb shell dumpsys package com.dayflowapp.mobile \| findstr ALLOW_BACKUP`. | `android:allowBackup="false"` is active; `backup_rules.xml` & `data_extraction_rules.xml` exclude `root`, `database`, `sharedpref`, and `file`. | `[ ]` |
| **SEC-6** | `M6-d` | **`SlotAlertReceiver` Locked Down** | Run from ADB shell on a non-rooted device/emulator:<br>`adb shell am broadcast -a com.dayflowapp.mobile.ACTION_SLOT_REMINDER -n com.dayflowapp.mobile/.notification.SlotAlertReceiver` | Broadcast is **rejected** (`SecurityException` / not exported) because `SlotAlertReceiver` has `android:exported="false"`. Only `BootCompletedReceiver` is exported for `android.intent.action.BOOT_COMPLETED`. | `[ ]` |
| **SEC-7** | `M6-e` | **`TokenManager` Release Keystore Hardening** | Install **release APK** on a physical device, sign in, and inspect app `shared_prefs` (or verify via code audit/logs). | Only `encrypted_dayflow_prefs.xml` is created; no plaintext `dayflow_dev_prefs.xml` file is written on release physical devices. Corrupted Keystore triggers alias reset + retry, falling back to volatile in-memory prefs (never plaintext disk). | `[ ]` |
| **SEC-8** | `H1 / H3` | **`429` MutationDrainer Backoff & `#RRGGBB` Category Hex** | 1. Queue offline mutations and return HTTP `429` with `Retry-After: 45` from QA server.<br>2. Open **Settings → Custom Categories → + Add Category** and create categories using various preset colors. | • Queued mutations are **preserved** (never dropped as poison pills) and rescheduled via WorkManager backoff.<br>• Category payloads always submit strict 6-digit `#RRGGBB` hex colors. | `[ ]` |
| **SEC-9** | `H1 UX` | **Notes 50k Counter, Compact Payload, & `413` Handling** | 1. Open **Todos → Notes**.<br>2. Paste ~46,000 chars → check counter.<br>3. Paste >50,000 chars → check banner & save.<br>4. Capture `POST /api/todos/notes` JSON payload for a valid multi-sheet save.<br>5. Trigger a server `413` (e.g., >150 KB across sheets). | • Footer shows `X / 50,000 chars` (blue < 45k, **amber** ≥ 45k, **red** > 50k).<br>• Red warning banner appears with `+ New Sheet` shortcut above 50k.<br>• `POST /api/todos/notes` sends `noteSheets` with `notes: null` (no duplicate payload).<br>• HTTP `413` displays server error message and does **not** retry infinitely. | `[ ]` |

---

## 4. QA Test Matrix — Notification Reliability Fixes

| Test ID | Area | Steps to Verify | Expected Result | Pass |
|---|---|---|---|---|:---:|
| **NOTIF-1** | **Instant Delivery & Monochrome Icon** | Open **Settings → Notification Intelligence → Test Alert**. | Notification banner appears immediately with sound/vibration, crisp white monochrome DayFlow clock icon in status bar (`ic_stat_dayflow`), and tapping opens DayFlow. | `[ ]` |
| **NOTIF-2** | **OS Permission & Exact Alarm Diagnostics (Android 14+)** | 1. Fresh install on Android 14/15/16 (where **Alarms & reminders** defaults OFF).<br>2. Open **Settings → Notification Intelligence**. | • Amber prompt shows: *"Exact alarms are OFF — Android may delay reminders in background."* with an **Allow** button.<br>• Tapping **Allow** opens Android's **Alarms & reminders** screen.<br>• Returning to DayFlow clears the warning and immediately reschedules an exact alarm. | `[ ]` |
| **NOTIF-3** | **Blocked Notification Recovery** | Disable DayFlow notifications in Android Settings → return to **Settings → Notification Intelligence**. | Amber banner shows *"Notifications are blocked in Android Settings."* with an **Enable** button that opens App Notification Settings. | `[ ]` |
| **NOTIF-4** | **Background / Screen-Off Slot Boundary Alert (`goAsync`)** | Enable **Slot Boundary Reminders** + **Exact Alarms**, verify current time is inside **Active Hours** (or set **24/7**), lock screen, and wait across the next `:25` or `:55` mark. | Notification fires reliably on time while app is backgrounded/locked (protected by `goAsync()` wakelock), and reschedules the next boundary alarm automatically. | `[ ]` |

---

## 5. Automated Engineering Verification (Pre-Handoff)

- **Unit Test Suite (`.\gradlew.bat testDebugUnitTest --no-daemon`):** **81/81 passed** (0 failures, 0 errors), including:
  - `SecurityHardeningTest` (11 tests covering `changePassword` JWT persistence, `logout` single/all-device/offline, `429` Forgot Password parsing, `AuthInterceptor` `403` suspension, `InMemorySharedPreferences`, `CategoryColorValidator`, `SaveNotesRequest` compact payload & `413` handling, and `SlotNotificationScheduler` `:25`/`:55` boundary calculation).
  - `MutationDrainerTest` (9 tests covering `429` queue preservation, `403` offline queue preservation, `413` non-retryable discard + event emission, and `#RRGGBB` color normalization).
- **Release Packaging (`.\gradlew.bat assembleRelease bundleRelease --no-daemon`):** **BUILD SUCCESSFUL** (`lintVitalRelease` clean, release APK & AAB signed).

---

## 6. QA Sign-Off

Once all cases above pass:
- Reply with QA sign-off (or file any findings).
- Mobile Engineering will bump `versionCode = 4`, `versionName = "1.0.3"` and cut the final signed Play Store `.aab`.
