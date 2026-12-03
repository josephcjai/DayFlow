# DayFlow Mobile — Google Play Store Upload Execution Log

**Date range:** 2026-12-02 to 2026-12-03
**Prepared by:** Deployment Team
**App:** DayFlow Mobile (`com.dayflowapp.mobile`)
**Releases covered:** `v1.0.0` (versionCode 1, never published — package collision) → `v1.0.1` (versionCode 2) → `v1.0.2` (versionCode 3)
**Related references:** [`MOBILE_PLAY_STORE_RELEASE_GUIDE.md`](./MOBILE_PLAY_STORE_RELEASE_GUIDE.md), [`DEPLOYMENT_MOBILE_v1.0.2_PLAYSTORE.md`](./DEPLOYMENT_MOBILE_v1.0.2_PLAYSTORE.md)

**Final status as of this log: Closed testing release `3 (1.0.2)` submitted and in Google review. App is NOT yet in production. Production access is blocked pending the mandatory closed-testing requirement (12 opted-in testers, sustained for 14 continuous days) — 0 testers opted in at time of writing.**

---

## 1. Purpose of this document

This is a process/lessons-learned record of the first real Google Play Console upload for DayFlow Mobile, written for the dev team's future reference. The goal is to capture the non-obvious blockers hit along the way — most of which are not mentioned in the original release guide — so the next release (or the next app) doesn't lose time rediscovering them.

---

## 2. Timeline of blockers and resolutions

### 2.1 Package name collision (`com.dayflow.app` → `com.dayflowapp.mobile`)

- The app was originally built with `applicationId = "com.dayflow.app"`.
- Play Console rejected app creation: the package name was already in use by an unrelated, live Play Store listing under a different developer.
- **Resolution:** Renamed the application ID / namespace across the entire mobile codebase to `com.dayflowapp.mobile`, after checking that name (and several alternatives) had no existing published listing. This touched:
  - `app/build.gradle.kts` (`applicationId`, `namespace`)
  - The entire Kotlin package tree (`app/src/main/java`, `app/src/release/java`, `app/src/debug/java`) — moved from `com/dayflow/app/...` to `com/dayflowapp/mobile/...`
  - All `package` declarations inside those files
- **Lesson:** Verify the exact final package name is actually available on the Play Store *before* wiring up Google Cloud OAuth clients, keystore aliases, or any other identity tied to the package name. A rename after those are set up means redoing all of them.

### 2.2 Google Cloud OAuth clients tied to package name + SHA-1

- Renaming the package id invalidated the existing Android OAuth 2.0 clients in Google Cloud Console (they're keyed on package name + signing certificate SHA-1 together).
- Had to recreate:
  1. `DayFlow Android` (Debug) — package `com.dayflowapp.mobile` + local debug keystore SHA-1
  2. `DayFlow Android (Production Release)` — package `com.dayflowapp.mobile` + upload keystore SHA-1
  3. (Pending, not yet confirmed done) `DayFlow Android (Google Play Store Key)` — Play App Signing's own SHA-1, only obtainable **after** Play App Signing is active, from **Play Console → Setup → App signing**.
- **Lesson:** Item 3 above can only be added after the first successful upload enrolls the app in Play App Signing. This is a necessary follow-up step, not optional — Google Sign-In will fail for anyone running a Play-Store-installed (not sideloaded) build until that fourth client exists.

### 2.3 Mandatory `targetSdk` policy level

- Google enforces an annually-increasing minimum `targetSdk` for all new app submissions. At the time of this release, the floor is **API 36** (Android 16).
- The app was originally built against `targetSdk 35`. Play Console's release-preview screen surfaced this as a **hard blocking error**, not a warning — the release could not be submitted for review until fixed.
- **Resolution:** Bumped `compileSdk` and `targetSdk` to `36` in `app/build.gradle.kts`, rebuilt.
- **Lesson:** Check Google's current mandatory `targetSdk` requirement before the final build, not after an upload attempt fails. This changes roughly once a year and the deadline is enforced automatically by Play Console's upload validation, independent of any date communicated elsewhere.

### 2.4 Config changed but artifacts not rebuilt (caught twice)

- Twice during this release, the dev team reported a config fix as "done" (package rename once, `targetSdk` bump once) while the actual `.aab`/`.apk` files on disk still predated the source change — i.e., the Gradle config was edited but nobody had re-run the build.
- Each time, this was caught by comparing file modification timestamps: `app/build.gradle.kts`'s mtime vs. `app/build/outputs/bundle/release/app-release.aab`'s mtime. If the artifact is older than the config change, the artifact does not reflect the fix.
- **Lesson:** "The config is updated" and "the build is updated" are two different claims. Before re-uploading to Play Console after any fix, confirm the artifact's timestamp is *after* the relevant source/config change — don't take a verbal "already rebuilt" at face value. (This log itself follows that rule: every artifact check below was done by comparing file timestamps and SHA-256 checksums against the source commit, not by trusting a status report.)

### 2.5 `versionCode` cannot be reused once uploaded

- After fixing the `targetSdk` issue, the rebuilt `v1.0.0` bundle was re-uploaded still carrying `versionCode = 1`. Play Console rejected it: **"Version code 1 has already been used. Try another version code."**
- This happens because Google Play permanently reserves a version code the moment *any* bundle with that code is uploaded to *any* track — even a draft release that is later discarded and never published.
- **Resolution:** Bumped `versionCode` to `2` (`versionName` to `1.0.1`), rebuilt, re-uploaded successfully.
- **Lesson:** Every single upload attempt — including failed/discarded ones — permanently burns that version code. Future releases must always increment `versionCode`, never reuse or decrement, even if a prior upload attempt never actually went live.

### 2.6 Personal developer account closed-testing requirement

- This Play Console account is a **personal** developer account type. Google requires personal accounts to run a closed test with a minimum number of testers (**12**, as shown for this account) opted in continuously for **14 days** before production publishing access unlocks. This is enforced in-product (visible on the app's Dashboard under "Apply for access to production") and is separate from, and not satisfied by, Internal testing.
- As of this log, the app has **0 opted-in testers** — the 14-day clock has not started.
- **Lesson:** Start recruiting closed-testing testers as early as possible in the process, in parallel with the technical upload work — it is very likely to be the longest pole in the schedule, not the build/upload steps.
- **Tester mechanics worth knowing:**
  - This Play Console UI only offers **Email lists** or **Google Groups** for managing closed-testing access — there is no anonymous/public opt-in link. Every tester's exact email must be added to the list.
  - The **"Join on the web"** link (Testing → Closed testing → Alpha → Testers) only works for people already on the configured email list(s); it is not an open signup link.
  - The 14-day window only starts once the tester count actually reaches the required minimum (12) via real installs/opt-ins — not from when their emails are merely added to the list, and not from when a release is approved.
  - There is no deadline to start this window — a submitted/approved closed-testing release does not expire while waiting for testers.

### 2.7 Missing Play Store visual assets

- No PNG app icon, feature graphic, or screenshots existed anywhere in the repo at the start — only the vector XML launcher icon source (`ic_launcher_foreground.xml` / `ic_launcher_background.xml`).
- **Resolution:** Dev team generated and committed all required assets under `mobile/playstore-assets/`:
  - `ic_launcher-web.png` (512×512)
  - `feature-graphic-1024x500.png` (1024×500)
  - Four phone screenshots (1080×2400 each)
- **Lesson:** Generate and commit Play Store visual assets (icon, feature graphic, screenshots) as part of the normal release prep, well before the first Play Console upload attempt — this was the one item that required manual design/content work rather than a config or code fix, and took the longest lead time of all the blockers.

### 2.8 Play Console UI drift from the written release guide

- Several steps in the original [`MOBILE_PLAY_STORE_RELEASE_GUIDE.md`](./MOBILE_PLAY_STORE_RELEASE_GUIDE.md) no longer matched the live Play Console UI at time of execution — e.g. "App access" is now "Sign-in details"; the standalone "App content" sidebar entry is now surfaced as a Dashboard task list; "Target audience and content" and "Data safety" are now bundled multi-step wizards covering what used to be separate pages.
- **Lesson:** Treat the release guide as a checklist of *requirements*, not a pixel-accurate click-path — Google reorganizes the Console UI periodically. Confirm each requirement is satisfied by what's actually on screen rather than searching for an exact label match from the doc.

---

## 3. Releases shipped in this cycle

| Version | versionCode | Status | Notes |
|---|---|---|---|
| `1.0.0` | 1 | Never published | Blocked by package collision, then burned permanently once uploaded under the old package id during troubleshooting |
| `1.0.1` | 2 | Submitted, approved, live on Closed testing - Alpha | First successful upload after package rename + `targetSdk 36` fix |
| `1.0.2` | 3 | Submitted, **in Google review** at time of writing | Google Sign-In reliability fix, redesigned header, adaptive landscape layout for Schedule/Notes — see [`DEPLOYMENT_MOBILE_v1.0.2_PLAYSTORE.md`](./DEPLOYMENT_MOBILE_v1.0.2_PLAYSTORE.md) for full details and verified artifact checksums |

---

## 4. Outstanding items / what's still needed before production

1. **Testers:** Recruit at least 12 real people willing to opt in and install via the closed-testing email list, then sustain that for 14 continuous days.
2. **Play App Signing SHA-1 → Google Cloud OAuth client:** Once Play App Signing is confirmed active (Play Console → Setup → App signing), register its SHA-1 as the 4th Android OAuth client (see §2.2, item 3) — without this, Google Sign-In will fail for real Play-Store-installed builds even though it works for sideloaded/debug builds.
3. **`v1.0.2` review outcome:** Confirm Google approves the release with zero errors (two non-blocking warnings — missing deobfuscation file and missing native debug symbols — are expected and safe to ignore while `isMinifyEnabled = false`).
4. **Apply for production access** once the 12-tester/14-day requirement is met — this is a manual "Apply for production" action on the app Dashboard, not automatic.
5. **Final smoke test** against the post-upload checklist in [`DEPLOYMENT_MOBILE_v1.0.2_PLAYSTORE.md §6`](./DEPLOYMENT_MOBILE_v1.0.2_PLAYSTORE.md) once a tester build is installed from Play Store.

---

## 5. Recommendations for the next release

- Keep `versionCode` bumps and visual-asset refreshes as a standing pre-flight checklist item, not an afterthought — both caused avoidable round-trips this cycle.
- Before any upload, verify locally: `applicationId`, `versionCode`/`versionName`, `compileSdk`/`targetSdk` against Google's *current* minimum, and artifact timestamps vs. the relevant source commit — all four were the direct cause of a blocked upload at least once in this cycle.
- Start tester recruitment the moment a release is release-candidate quality, not after the first successful Play Console upload — it is the longest-lead-time item in the whole process, unrelated to code or build readiness.
