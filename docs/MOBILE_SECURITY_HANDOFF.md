# DayFlow Mobile Team — Security Hardening & Backend Alignment Handoff

**To:** DayFlow Android / Mobile Development Team  
**From:** DayFlow Web & Backend Engineering  
**Date:** 2026-12-07  
**Backend Compatibility:** ✅ **100% Backwards-Compatible** with live Android `v1.0.2` (Play Store) — no urgent forced upgrade required, but all items below should be included in the next mobile release (`v1.0.3` / `v1.1.0`).

---

## 1. Summary of Backend & Web Security Changes (Context)

The backend API and web client have been hardened across authentication, email delivery, rate limiting, data quotas, and XSS/CSP defenses:
- **Strict per-endpoint rate limiting** returning HTTP `429 Too Many Requests` with `{ "error": "...", "retryAfterSeconds": <n> }` and a `Retry-After` header:
  - `POST /api/auth/forgot-password`: 5 req / 15 min per IP + silent per-email cap (2/15m, 5/24h).
  - `POST /api/auth/register`: 5 req / hour per IP + strict email format validation.
  - `POST /api/auth/login` & `/google`: 25 req / 15 min per IP + 15 failed-attempts / 15 min per-account lockout.
  - `POST /api/auth/change-password` & `DELETE /api/auth/account`: 5 req / hour per user.
  - Data endpoints (`/api/schedule`, `/api/habits`, `/api/todos`, `/api/templates`, `/api/categories`): 180 reads/min, 90 writes/min.
- **New Server-Side Logout Endpoint:** `POST /api/auth/logout` (body `{ "allDevices": false | true }`) immediately revokes the current JWT in `revoked_tokens` (single device) or increments `token_version` (all devices).
- **Strict Input Validation & Quotas:**
  - `POST/PUT /api/categories`: `color` must match `^#[0-9a-fA-F]{6}$` (6-digit hex).
  - `POST /api/schedule/slot`: `slotKey` must match `^\d{4}-\d{2}-\d{2}_(?:[01]\d|2[0-3]):(?:00|30)$`.
  - Per-user caps: 50 categories, 30 templates, 200 todos/week, 500 habits/week, 20 note sheets/week (150KB total).

---

## 2. Action Items for Mobile Development Team

| # | Priority | Audit ID | Component / File(s) | Required Mobile Change | Status |
|---|---|---|---|---|:---:|
| **1** | **High** | **C1** | `AuthViewModel.kt`, `AuthScreen.kt` | Add 60-second resend cooldown timer on Forgot Password button (`Resend available in Xs`) and display `429` rate-limit errors cleanly. | `[x]` |
| **2** | **High** | **M6-a** | `DayFlowApiService.kt`, `DtoModels.kt`, `AuthRepository.kt` | Fix `changePassword()` response parsing to capture and persist the new `token` returned by `POST /api/auth/change-password`. | `[x]` |
| **3** | **High** | **M6-b** | `AuthInterceptor.kt` | Handle HTTP `403` (account suspended) in addition to `401` so suspended users are cleanly logged out instead of stuck in a retry loop. | `[x]` |
| **4** | **Medium** | **M2** | `DayFlowApiService.kt`, `AuthRepository.kt` | Call `POST /api/auth/logout` (with `{ allDevices: false }`) before clearing local token on Sign Out; optionally add "Sign Out All Devices" (`allDevices: true`) in Settings. | `[x]` |
| **5** | **Medium** | **M6-c** | `AndroidManifest.xml`, `backup_rules.xml`, `data_extraction_rules.xml` | Set `android:allowBackup="false"` so unencrypted Room DB & fallback SharedPreferences are not copied to Google Drive / ADB backups. | `[x]` |
| **6** | **Medium** | **M6-d** | `AndroidManifest.xml`, `SlotAlertReceiver.kt` | Restrict `SlotAlertReceiver` export: split `BOOT_COMPLETED` receiver from internal `ACTION_SLOT_REMINDER` receiver (`android:exported="false"`) and validate `intent.action` inside `onReceive()`. | `[x]` |
| **7** | **Medium** | **M6-e** | `TokenManager.kt` | Remove silent plaintext `SharedPreferences` fallback for JWT storage in release builds (`!BuildConfig.DEBUG && !isEmulator`); fail safely or prompt re-auth if Android Keystore is unavailable. | `[x]` |
| **8** | **Medium** | **H1 / H3** | `MutationDrainer.kt`, `SettingsBottomSheet.kt` | Ensure `MutationDrainer` treats HTTP `429` as a transient retryable error (respecting `Retry-After`, never dropping queued mutations), and ensure custom category color always submits 6-digit `#RRGGBB` hex. | `[x]` |
| **9** | **Medium** | **H1 (UX)** | `TodosScreen.kt`, `TodosViewModel.kt`, `TodoRepository.kt`, `MutationDrainer.kt` | Show live `X / 50,000 chars` counter & warning in Notes editor (amber ≥ 45k, red > 50k); handle HTTP `413 Payload Too Large` clearly without infinite retries; avoid duplicating `notes` alongside `noteSheets` in `SaveNotesRequest`. | `[x]` |

---

## 3. Detailed Implementation Guidance

### Item 1 — Forgot Password 60s Cooldown UI (`C1`)
- **Files:** `mobile/app/src/main/java/com/dayflowapp/mobile/presentation/auth/AuthViewModel.kt`, `AuthScreen.kt`
- **Details:**
  - Add `forgotPasswordCooldownSec: Int = 0` to `AuthUiState`.
  - After `authRepository.forgotPassword(email)` succeeds, start a 60-second coroutine countdown in `viewModelScope` decrementing `forgotPasswordCooldownSec` each second.
  - In `AuthScreen.kt`, disable the **"Send Reset Link"** button while `uiState.forgotPasswordCooldownSec > 0` and show `"Resend in ${uiState.forgotPasswordCooldownSec}s"`.
  - Note: `AuthRepositoryImpl.parseErrorMessage()` already parses `{ "error": "..." }` from HTTP `429` responses, so server rate-limit errors will display automatically.

### Item 2 — Persist Refreshed JWT on `changePassword()` (`M6-a`)
- **Files:** `DayFlowApiService.kt`, `DtoModels.kt`, `AuthRepository.kt`
- **Root Cause:** When `POST /api/auth/change-password` succeeds, the backend increments `users.token_version` (invalidating all older JWTs) and returns `{ "message": "Password updated successfully", "token": "<freshToken>" }`. Currently, `DayFlowApiService.changePassword` parses `Response<MessageResponse>` (which discards `token`), causing the mobile app's very next authenticated API call to receive `401 Unauthorized` and log the user out.
- **Fix:** Add `ChangePasswordResponse(val message: String, val token: String? = null)` in `DtoModels.kt`, update `DayFlowApiService.changePassword`, and call `response.body()?.token?.let { tokenManager.saveToken(it) }` in `AuthRepositoryImpl.changePassword()`.

### Item 3 — Handle HTTP `403` Account Suspension (`M6-b`)
- **File:** `mobile/app/src/main/java/com/dayflowapp/mobile/data/remote/AuthInterceptor.kt`
- **Details:**
  - Currently lines 31–33 only clear the token when `response.code == 401`.
  - Extend to also clear the token and emit a suspension event when `response.code == 403` on non-login endpoints (matching Web's Finding 48 behavior: clear token & route to Auth screen, **do NOT wipe local offline pending mutations** so offline work survives reactivation if the admin re-enables the account).

### Item 4 — Server-Side Logout Revocation (`M2`)
- **Files:** `DayFlowApiService.kt`, `AuthRepository.kt`
- **Details:**
  - Add `@POST("auth/logout") suspend fun logout(@Body request: LogoutRequest = LogoutRequest()): Response<MessageResponse>` where `data class LogoutRequest(val allDevices: Boolean = false)`.
  - Inside `AuthRepositoryImpl.logout()`, fire `apiService.logout(LogoutRequest(allDevices = false))` on `Dispatchers.IO` (best-effort with short timeout, ignoring network failure) **before** calling `tokenManager.clearToken()`, so the JWT is immediately revoked on the server.
  - Optionally expose a **"Sign Out All Devices"** action in `SettingsBottomSheet.kt` calling `logout(allDevices = true)`.

### Item 5 — Disable Cloud Backup of Unencrypted Local DB (`M6-c`)
- **File:** `mobile/app/src/main/AndroidManifest.xml`
- **Details:** Set `android:allowBackup="false"`. Because DayFlow syncs all schedules, habits, todos, notes, templates, and categories to PostgreSQL, Android Auto Backup is unnecessary and currently risks backing up the unencrypted Room SQLite database and `dayflow_fallback_prefs.xml`.

### Item 6 — Lock Down Exported `SlotAlertReceiver` (`M6-d`)
- **Files:** `AndroidManifest.xml`, `SlotAlertReceiver.kt`
- **Details:**
  - Any third-party app on the device can currently broadcast `com.dayflowapp.mobile.ACTION_SLOT_REMINDER` because `SlotAlertReceiver` has `android:exported="true"`.
  - Keep a dedicated `BootCompletedReceiver` (`exported="true"` receiving only `android.intent.action.BOOT_COMPLETED` and checking `if (intent.action == Intent.ACTION_BOOT_COMPLETED)`) and set `SlotAlertReceiver` to `android:exported="false"` for internal `AlarmManager` slot reminders.

### Item 7 — Harden `TokenManager` Release Fallback (`M6-e`)
- **File:** `mobile/app/src/main/java/com/dayflowapp/mobile/data/remote/TokenManager.kt`
- **Details:** In release builds (`!BuildConfig.DEBUG && !isEmulator`), if `EncryptedSharedPreferences.create()` throws an exception (e.g., corrupted Keystore entry after restore), clear the corrupted keystore alias and recreate `EncryptedSharedPreferences` instead of silently falling back to plaintext `dayflow_fallback_prefs`.

### Item 8 — `429` Backoff in `MutationDrainer` & Hex Color Validation (`H1 / H3`)
- **Files:** `MutationDrainer.kt`, `SettingsBottomSheet.kt`
- **Details:**
  - Verify `MutationDrainer` treats HTTP `429` as retryable (exponential backoff / stop draining batch until next WorkManager run) rather than dropping the queued mutation.
  - Verify custom category creation/editing always sends a 6-digit hex color matching `^#[0-9a-fA-F]{6}$` (e.g., `#3B82F6`).

### Item 9 — Scratchpad Note 50,000-Char Limit Warning & `413` Handling (`H1 UX`)
- **Files:** `TodosScreen.kt`, `TodosViewModel.kt`, `TodoRepository.kt`, `MutationDrainer.kt`
- **Backend Behavior:** `POST /api/todos/notes` now explicitly rejects (HTTP `413 Payload Too Large`) any individual sheet or daily entry exceeding **50,000 characters**, or any combined weekly `noteSheets` payload exceeding **150 KB** (instead of silently truncating text).
- **Details:**
  - Display a live character counter (`X / 50,000 chars`) in the Notes editor, highlighting amber at ≥45,000 chars and red with a clear warning banner/snackbar above 50,000 chars (suggesting splitting into a new sheet).
  - When sending `noteSheets` to `POST /api/todos/notes`, omit or pass empty `notes` so the primary journal text is not duplicated twice in the JSON body (cutting payload size by ~50%).
  - In `MutationDrainer.kt`, treat HTTP `413` as a non-retryable payload-size error and surface the server's error message to the user rather than retrying the oversized payload indefinitely.
