# DayFlow Mobile — Deployment Team Play Store Upload Runbook (`v1.0.2` / `versionCode = 3`)

> **Release:** `v1.0.2` (`versionCode = 3`)  
> **Prepared:** December 3, 2026  
> **Git Commit (`origin/main`):** `08b6c53`  
> **Application ID / Package Name:** `com.dayflowapp.mobile`  
> **SDK Levels:** `compileSdk = 36` / `targetSdk = 36` (Android 16) / `minSdk = 26` (Android 8.0)  
> **Production API Base URL:** `https://dayflowlive.com/api/`  
> **Master Reference Guide:** [`docs/MOBILE_PLAY_STORE_RELEASE_GUIDE.md`](MOBILE_PLAY_STORE_RELEASE_GUIDE.md)

---

## 1. Release Summary — What's Included in `v1.0.2 (3)`

This release addresses all feedback from initial closed-testing verification on real Android devices and emulators:

1. **Google Sign-In Upgrade (`AuthScreen.kt`):**
   - Upgraded the **"Sign in with Google"** button from `GetGoogleIdOption` (One-Tap, which triggered `"No credentials available"` on cooldowns or when One-Tap prompts were disabled) to Google's official **`GetSignInWithGoogleOption`** explicit account-picker API, paired with safe `Activity` context resolution (`findActivity()`).
2. **Real-Device Top Bar & Edge-to-Edge Fix (`MainActivity.kt`):**
   - Replaced the internal `"Docker Sync"` subtitle with **`"Cloud Sync"`**.
   - Redesigned the top bar into a left-weighted `DayFlow` / `<User> · Cloud Sync` stack with compact `34dp` icon buttons (`Settings`, `Lock` [only when Biometric App Lock is enabled], `Widget`) and a single-line `Logout` pill so the header stays ~56dp tall and never crushes `Logout` vertically on narrow phones.
   - Added `.background(BackgroundDark)` prior to system-bar insets to eliminate the white status-bar strip on Android 15/16 (`targetSdk = 36`).
3. **Adaptive Landscape & Large-Screen Support (`MainActivity.kt`, `ScheduleTimelineScreen.kt`, `TodosScreen.kt`):**
   - **Navigation:** Automatically switches the bottom `NavigationBar` to a slim left-side **`NavigationRail`** in landscape with `.displayCutoutPadding()` and preserved tab state (`rememberSaveable`).
   - **Schedule Screen:** Automatically switches to a **46% / 54% 2-column split view** in landscape (left: scrollable calendar, focus analytics, and category filters; right: full-height 30-minute timeline) while keeping Portrait identical.
   - **Notes Scratchpad:** Made the landscape Notes editor vertically scrollable with a `220dp` minimum writing height and preserved `Todos`/`Notes` & `Edit`/`Preview` state across rotations.
   - **Timeline Time Labels:** Widened the time column to `68dp` with `maxLines = 1` so `11:00 PM` / `12:00 AM` never wrap onto two lines.

---

## 2. Verified Signed Artifacts Ready for Upload

Both artifacts are already cleanly built, signed with the `dayflow_release` upload keystore, unit-tested (`31/31` passing), and verified against commit `08b6c53`:

| Artifact | File Path | Local Timestamp | Size | SHA-256 Checksum |
| :--- | :--- | :---: | :---: | :--- |
| **Google Play Bundle (`.aab`)** *(Upload This)* | `c:\githubrepo\myrepos\DayFlow-Mobile\mobile\app\build\outputs\bundle\release\app-release.aab` | `2026-12-03 14:39:31` | `15,880,349` bytes | `492860D238B9A1FBBDF5D47471B189A5BC94AC8197CA926DBF3A2188923DAE88` |
| **Signed Release APK (`.apk`)** *(Direct Install / QA)* | `c:\githubrepo\myrepos\DayFlow-Mobile\mobile\app\build\outputs\apk\release\app-release.apk` | `2026-12-03 14:39:27` | `16,380,897` bytes | `141ACB0A86DD4082DFA577D4A135278852278F9E9680D99FE4D0EEDD13D8DD72` |

### Binary & Cryptographic Verification Evidence
- **`aapt2 dump badging`:**
  ```text
  package: name='com.dayflowapp.mobile' versionCode='3' versionName='1.0.2' platformBuildVersionName='16' platformBuildVersionCode='36' compileSdkVersion='36' compileSdkVersionCodename='16'
  minSdkVersion:'26'
  targetSdkVersion:'36'
  ```
- **`jarsigner -verify -verbose -certs`:**
  ```text
  - Signed by "CN=DayFlow Mobile, OU=Engineering, O=DayFlow, L=Bengaluru, ST=KA, C=IN"
  jar verified.
  ```
- **Unit Test Suite (`.\gradlew.bat testDebugUnitTest`):** `BUILD SUCCESSFUL` (all 31 unit tests passing).

> **Optional Local Rebuild Command** *(only needed if rebuilding on another machine that has `mobile/release-key.jks` and `mobile/key.properties`)*:
> ```powershell
> cd c:\githubrepo\myrepos\DayFlow-Mobile\mobile
> git pull origin main
> .\gradlew.bat clean testDebugUnitTest bundleRelease assembleRelease
> ```

---

## 3. Pre-Upload Verification Checklist (Google Cloud & Signing)

Confirm these one-time OAuth entries exist under Google Cloud Project **`1033021313424`** (👉 https://console.cloud.google.com/apis/credentials?project=1033021313424):

| # | OAuth 2.0 Client Name | Type | Package Name | SHA-1 Certificate Fingerprint | Status |
| :---: | :--- | :--- | :--- | :--- | :---: |
| 1 | `DayFlow Web Client` | Web application | N/A | Client ID: `1033021313424-jm6ke98n03tjl3ti7gndk10fv2pphq8p.apps.googleusercontent.com` | `[ ]` |
| 2 | `DayFlow Android` *(Debug)* | Android | `com.dayflowapp.mobile` | Local debug keystore SHA-1 | `[ ]` |
| 3 | `DayFlow Android (Production Release)` *(Upload Key)* | Android | `com.dayflowapp.mobile` | `3B:82:3A:10:25:30:6A:71:21:74:95:29:07:36:C4:E7:1D:6E:87:33` | `[ ]` |
| 4 | `DayFlow Android (Google Play Store Key)` *(App Signing Key)* | Android | `com.dayflowapp.mobile` | Play Console → **Setup → App signing → App signing key (In use) → Classical key SHA-1** | `[ ]` |

---

## 4. Step-by-Step Google Play Console Upload (`v1.0.2`)

1. Sign in to **Google Play Console** (https://play.google.com/console) and open **DayFlow** (`com.dayflowapp.mobile`).
2. In the left sidebar, navigate to:
   - **Test and release → Testing → Closed testing** *(or **Internal testing** for rapid 5-minute tester verification / **Production** once closed testing completes)*.
3. Select the active track and click **Create new release** (top right).
4. Under **App bundles**, click **Upload** and select:
   ```text
   c:\githubrepo\myrepos\DayFlow-Mobile\mobile\app\build\outputs\bundle\release\app-release.aab
   ```
5. Confirm Play Console parses the uploaded bundle with these exact values:
   - **Version code:** `3`
   - **Version name:** `1.0.2`
   - **Target SDK:** `36` (Android 16)
   - **Min SDK:** `26+`
6. Under **Release details → Release name**, keep **`3 (1.0.2)`**.
7. Under **Release notes**, paste:
   ```xml
   <en-US>
   DayFlow Mobile v1.0.2:
   • Improved Google Sign-In reliability with native account chooser
   • Redesigned compact top header with Cloud Sync indicator and edge-to-edge system bars
   • Added adaptive landscape split-screen layout for Schedule, Navigation Rail, and scrollable Notes editor
   • Fixed time label wrapping on narrow screens
   </en-US>
   ```
8. Click **Next** → review the release summary (verify zero errors; note that the optional R8 mapping/native debug symbols advisories are non-blocking while `isMinifyEnabled = false`).
9. Click **Save** → **Go to overview** (or **Send changes for review / Start rollout to Closed testing**).

---

## 5. Store Listing Graphic Assets (Reference — Already Uploaded)

All Play Store graphic assets are committed under `mobile/playstore-assets/` if needed again:
- **App Icon (`512×512`):** `mobile/playstore-assets/ic_launcher-web.png`
- **Feature Graphic (`1024×500`):** `mobile/playstore-assets/feature-graphic-1024x500.png`
- **Phone Screenshots (`1080×2400`):**
  - `mobile/playstore-assets/01-schedule-timeline.png`
  - `mobile/playstore-assets/02-daily-focus-analytics.png`
  - `mobile/playstore-assets/03-habits-tracker.png`
  - `mobile/playstore-assets/04-settings-theme-selector.png`

---

## 6. Post-Upload Smoke Test & Deployment Sign-Off Checklist

Once Google Play publishes `3 (1.0.2)` to the testing track and a tester updates/installs from Google Play, verify each item individually:

| # | Check | Action | Expected Result | Pass | Evidence / Notes |
| :---: | :--- | :--- | :--- | :---: | :--- |
| 1 | **Play Store Install & Version** | Update/install DayFlow from Play Store testing link | Installs cleanly; Settings/App Info reports version `1.0.2` (`versionCode 3`) | `[ ]` | |
| 2 | **Google Sign-In (Play-Signed)** | Tap **Sign in with Google** on Auth screen | Native **"Choose an account to continue to DayFlow"** picker opens and logs into `dayflowlive.com` | `[ ]` | |
| 3 | **Email & Password Login** | Sign in with standard email & password credentials | Authenticates against `https://dayflowlive.com/api/auth/login` and loads user schedule | `[ ]` | |
| 4 | **Header & Edge-to-Edge UI (Portrait)** | Inspect top bar with Biometric App Lock OFF and ON | Compact ~56dp header showing `DayFlow` / `<Name> • Cloud Sync`, crisp `Logout` button, and theme-matched status bar | `[ ]` | |
| 5 | **Adaptive Landscape — Schedule** | Rotate phone to landscape on Schedule tab | Left `NavigationRail` appears; Schedule splits 46%/54% with scrollable timeline visible on the right | `[ ]` | |
| 6 | **Adaptive Landscape — Notes** | Switch to Todos → Notes tab in landscape and type text | Full scrollable Notes editor (`≥ 220dp` tall) with clear text entry and Save/Preview working | `[ ]` | |
| 7 | **Schedule Sync & Slot Clear** | Create a slot, pull-to-refresh, clear it, pull-to-refresh | Slot persists on creation and remains cleared after refresh | `[ ]` | |

**Deployed By:** ______________________  **Date / Time:** ______________________  **Track:** `[ ] Internal` `[ ] Closed` `[ ] Production`
