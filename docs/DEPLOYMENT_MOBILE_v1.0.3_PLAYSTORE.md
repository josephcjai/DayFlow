# DayFlow Mobile — Google Play Store Upload Runbook (`v1.0.3` / `versionCode = 4`)

> **Release:** `v1.0.3` (`versionCode = 4`)  
> **Prepared:** December 17, 2026  
> **QA Sign-Off:** Passed full regression + security + notification + widget suites (2026-12-09, 2026-12-15, & 2026-12-16 QA reports); QA Finding 1, Finding 1b (flat native `Button("↻")`), and cold-bind widget optimization (debounced `WidgetRefresher`, pinned-widget guard, today-only Room query) resolved (`84/84` unit tests passing)  
> **Application ID / Package Name:** `com.dayflowapp.mobile`  
> **SDK Levels:** `compileSdk = 36` / `targetSdk = 36` (Android 16) / `minSdk = 26` (Android 8.0)  
> **Production API Base URL:** `https://dayflowlive.com/api/`  
> **Master Reference Guide:** [`docs/MOBILE_PLAY_STORE_RELEASE_GUIDE.md`](MOBILE_PLAY_STORE_RELEASE_GUIDE.md)

---

## 1. Release Summary — What's Included in `v1.0.3 (4)`

This release completes all **9 mobile security & backend-alignment items** from [`docs/MOBILE_SECURITY_HANDOFF.md`](MOBILE_SECURITY_HANDOFF.md) plus **background slot notification reliability fixes**:

1. **Authentication & Account Security Hardening:**
   - **Forgot Password 60s Cooldown (`C1`):** 60-second resend timer on Reset Password with clean HTTP `429` rate-limit messaging (`AuthViewModel.kt`, `AuthScreen.kt`).
   - **Refreshed JWT Persistence (`M6-a`):** `changePassword()` now saves the refreshed JWT returned by `POST /api/auth/change-password`, preventing unexpected `401` logouts on the next request.
   - **HTTP `403` Suspension Handling (`M6-b`):** `AuthInterceptor` cleanly clears the token and routes suspended users back to `AuthScreen` with the server message while preserving queued local offline mutations.
   - **Server-Side Logout & Sign Out All Devices (`M2`):** Calls `POST /api/auth/logout` before clearing the local token on Sign Out, and adds **Sign Out All Devices** (`allDevices: true`) in Settings → Account & App Security.
2. **Android Storage & Component Hardening:**
   - **Backup Disabled (`M6-c`):** `android:allowBackup="false"` plus strict exclusions in `backup_rules.xml` & `data_extraction_rules.xml`.
   - **Alarm Receiver Locked Down (`M6-d`):** Split `BootCompletedReceiver` (`exported="true"` for `BOOT_COMPLETED` only) from `SlotAlertReceiver` (`exported="false"` for internal `ACTION_SLOT_REMINDER`) with `intent.action` validation.
   - **Release Keystore Hardening (`M6-e`):** Removed silent plaintext `SharedPreferences` fallback on release physical devices in `TokenManager.kt`; recovers corrupted Keystore entries and falls back to volatile in-memory prefs only if Keystore remains unrecoverable.
3. **Sync Resilience, Validation & Notes UX (`H1` / `H3`):**
   - **`MutationDrainer` Backoff:** Preserves queued mutations on HTTP `429` (and `401`/`403`/`5xx`), scheduling delayed WorkManager retries honoring `Retry-After`.
   - **Strict `#RRGGBB` Category Colors:** Normalizes all category color payloads via `CategoryColorValidator`.
   - **Notes 50,000-Char Counter & `413` Handling:** Live `X / 50,000 chars` counter (amber ≥ 45k, red > 50k + warning banner with `+ New Sheet` shortcut), compact `SaveNotesRequest` (`notes = null` when sending `noteSheets`), and non-retryable HTTP `413` error surfacing.
4. **Background Slot Notification Reliability:**
   - Wrapped `SlotAlertReceiver.onReceive()` with `goAsync()` + `finally { pendingResult.finish() }` so Android does not freeze the process before posting alerts.
   - Added monochrome status-bar vector icon (`res/drawable/ic_stat_dayflow.xml`).
   - Added OS notification & Android 14+ Exact Alarm permission banners with one-tap Android Settings deep-links, automatic alarm rescheduling on toggle/resume, and a **Test Alert** button in Settings → Notification Intelligence.
5. **Home Screen Widget Live Sync & "Up Next" Display:**
   - Added centralized `WidgetRefresher` triggered immediately on every local Room slot write (`saveSlot`, `deleteSlot`, `refreshWeekSchedule`, `SyncWorker`, and `AuthRepository.logout`) — eliminating 0-update delays across single edits, templates, bulk actions, todo scheduling, Web sync, and logout.
   - Upgraded `DayFlowWidget` to render both `plannedTask` and `actualTask`, automatically show the next upcoming slot today (`DayFlow • Next` / `Up Next`) when the current 30-min block is free, respect `12h`/`24h` time format and custom category names/icons, and include a manual refresh (`↻`) trigger.
   - Added internal `ACTION_WIDGET_TICK` boundary alarm (`SlotAlertReceiver`, `exported="false"`) so the widget flips cleanly on exact `:00` and `:30` slot transitions.
6. **Notes & Scratchpad Screen Alignment (`TodosScreen.kt`):**
   - Removed duplicate nested `Scaffold` window insets (`contentWindowInsets = WindowInsets(0, 0, 0, 0)`).
   - Fixed unweighted header title collision, centered the week-range selector cleanly, standardized the Notes top action bar (`Edit`/`Preview`, status pill, compact Copy icon, `Save`) and sheet tab strip to uniform single-line heights (`30dp` / `32dp`), and prevented footer character-counter wrapping on narrow phones.

---

## 2. Verified Signed Artifacts Ready for Upload

Both artifacts are cleanly built (`testDebugUnitTest bundleRelease assembleRelease`), signed with the `dayflow_release` upload keystore, unit-tested (`84/84` passing), and verified:

| Artifact | File Path | Local Timestamp | Size | SHA-256 Checksum |
| :--- | :--- | :---: | :---: | :--- |
| **Google Play Bundle (`.aab`)** *(Upload This)* | `c:\githubrepo\myrepos\DayFlow-Mobile\mobile\app\build\outputs\bundle\release\app-release.aab` | `2026-12-17 14:58:45` | `15,925,952` bytes | `D64174D4B7A9747745AA2AB3057332C95F42A4599A637C960770CF4F5D6DBD18` |
| **Signed Release APK (`.apk`)** *(Direct Install / Sideload)* | `c:\githubrepo\myrepos\DayFlow-Mobile\mobile\app\build\outputs\apk\release\app-release.apk` | `2026-12-17 14:58:43` | `16,414,529` bytes | `E05392474D2B56F3EBBA5CD7859AFCCCF4F29FFFE9F73CA54C9FBE6C23C564D3` |

### Binary & Cryptographic Verification Evidence
- **`aapt2 dump badging`:**
  ```text
  package: name='com.dayflowapp.mobile' versionCode='4' versionName='1.0.3' platformBuildVersionName='16' platformBuildVersionCode='36' compileSdkVersion='36' compileSdkVersionCodename='16'
  targetSdkVersion:'36'
  ```
- **Merged Release Manifest Hardening Verified (`aapt2 dump xmltree`):**
  - `android:allowBackup=false`
  - `com.dayflowapp.mobile.notification.SlotAlertReceiver` → `android:exported=false`
  - `com.dayflowapp.mobile.notification.BootCompletedReceiver` → `android:exported=true`
- **`jarsigner -verify -verbose -certs` (`app-release.aab`):**
  ```text
  - Signed by "CN=DayFlow Mobile, OU=Engineering, O=DayFlow, L=Bengaluru, ST=KA, C=IN"
  jar verified.
  ```
- **Unit Test Suite (`.\gradlew.bat testDebugUnitTest --no-daemon`):** `BUILD SUCCESSFUL` (**84/84 tests passing**, 0 failures, 0 errors).

---

## 3. Step-by-Step Google Play Console Upload (`v1.0.3`)

1. Sign in to **Google Play Console** (https://play.google.com/console) and open **DayFlow** (`com.dayflowapp.mobile`).
2. Navigate to **Test and release → Production** *(or **Testing → Closed testing / Internal testing** if staging first)*.
3. Click **Create new release**.
4. Under **App bundles**, click **Upload** and select:
   ```text
   c:\githubrepo\myrepos\DayFlow-Mobile\mobile\app\build\outputs\bundle\release\app-release.aab
   ```
5. Confirm Play Console parses:
   - **Version code:** `4`
   - **Version name:** `1.0.3`
   - **Target SDK:** `36` (Android 16)
   - **Min SDK:** `26+`
6. Under **Release name**, keep **`4 (1.0.3)`**.
7. Under **Release notes**, paste:
   ```xml
   <en-US>
   DayFlow Mobile v1.0.3:
   • Home screen widget now updates immediately on every slot save, template apply, sync, and :00/:30 boundary — plus shows your next upcoming slot and a manual refresh button
   • Refined Notes & Scratchpad layout alignment across all screen sizes with live 50,000-character counter and sheet-splitting warnings
   • Improved background slot reminder reliability with Exact Alarm settings prompt and instant Test Alert in Settings
   • Added "Sign Out All Devices" in Account Security and server-side session revocation on logout
   • Added Forgot Password resend cooldown, smoother session handling after password changes, and hardened local storage encryption & offline sync retries
   </en-US>
   ```
8. Click **Next** → confirm zero blocking errors → **Save** → **Send changes for review / Start rollout**.

---

## 4. Post-Upload Smoke Test Checklist (After Play Store Update)

Once Google Play serves `4 (1.0.3)` to your physical phone:

| # | Check | Action | Expected Result | Pass |
| :---: | :--- | :--- | :--- | :---: |
| 1 | **Update & Version** | Update DayFlow from Google Play | App Info shows version `1.0.3` (`versionCode 4`); existing login/data intact | `[ ]` |
| 2 | **Google Sign-In** | Sign out and tap **Sign in with Google** | Native picker opens and authenticates against `https://dayflowlive.com` | `[ ]` |
| 3 | **Notifications & Test Alert** | Open **Settings → Notification Intelligence** → tap **Allow** (if Exact Alarms prompt appears) → tap **Test Alert** | Instant notification banner appears with monochrome DayFlow clock icon | `[ ]` |
| 4 | **Real Background Slot Alert** | Keep reminders ON, lock phone, wait past next `:25` or `:55` mark | Reminder fires reliably while screen is off | `[ ]` |
| 5 | **Sign Out All Devices** | Open **Settings → Account & App Security → Sign Out All** | Revokes session across devices and returns cleanly to Auth screen | `[ ]` |
| 6 | **Notes Layout & 50k Counter** | Open **Todos → Notes** in portrait & landscape | Top toolbar (`Edit`/`Preview`, status, copy, `Save`), sheet tabs, and `X words • Y / 50,000 chars` footer align cleanly on single lines with zero extra inset gap | `[ ]` |
| 7 | **Home Screen Widget Live Update** | Enter a task in the current or next slot in DayFlow, then view home screen | Widget immediately updates (showing active slot or `DayFlow • Next` upcoming slot) with `12h`/`24h` time format and working `↻` refresh button | `[ ]` |
