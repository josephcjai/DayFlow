# DayFlow v2.11.0 — Production Deployment Runbook
## Security & Abuse Hardening, Server-Side Session Revocation, Strict CSP, Storage Quotas, and Notes Persistence Rollout

| Property | Details |
|---|---|
| **Target Server** | AWS Lightsail Instance (`13.200.154.214`) |
| **Operating System** | Ubuntu 24.04 LTS (User: `ubuntu`) |
| **Domain** | `https://dayflowlive.com` and `https://www.dayflowlive.com` |
| **Coexisting Application** | **HelpFinder4U** (`hf-web`, `hf-api`, `helpfinder_db`) — **DO NOT TOUCH** |
| **Current Production Version** | `v2.10.0` (commit `b10155f5f38310bff4f48931b1cb7c2cc8105e9d`, deployed 2026-11-04) |
| **Target Release Version** | **`v2.11.0`** |
| **Target Git Tag & Branch** | **`v2.11.0`** on branch `main` |
| **Deployment Type** | In-place zero-downtime upgrade (Additive DB Migration + API Rebuild + PM2 Graceful Reload + Lightsail Nginx Security Hardening) |
| **Database Migration** | **YES (CRITICAL ORDERING: Step 5.4 MUST run BEFORE Step 5.6 API reload)** |
| **Nginx Configuration Update** | **YES (REQUIRED in Step 5.7 — C2 repo-exposure blocks + H3 strict CSP headers + optional edge rate-limit zones)** |
| **QA Verification Status** | ✅ **PASSED & CERTIFIED (2026-12-15)** — 5/5 API batches, 152/152 E2E (0 `test.fail()`), `typecheck`, `contract:check`, `schema:check`, `npm audit` (0 vulns) |
| **Estimated Maintenance Window** | 10 – 15 minutes (Zero expected user downtime) |
| **Audience** | DevOps Engineers / Deployment Team / Site Reliability Engineers |

---

## 1. Release Overview & Architecture Impact

### What's New in `v2.11.0`:
1. **Password-Reset Email Abuse & Brute-Force Protection (C1, H4):**
   - Multi-layer rate limiting on `/api/auth/forgot-password`: IP limiter (`3/15m`, `10/24h`), per-account DB-backed cooldown (`1/60s`, `3/15m`, `5/24h` via `password_reset_tokens`), and global SMTP daily circuit breaker (`150/24h`, configurable via `MAX_DAILY_RESET_EMAILS`).
   - Rebuilt `rateLimiter.ts` with route-specific limiters (`generalApiRateLimiter`, auth/login/register/reset limiters), bounded `Map` (`MAX_TRACKED_KEYS = 10000` FIFO eviction), standard `Retry-After` / `X-RateLimit-*` headers, and per-account failed-login lockout (`15` consecutive failures / 15-minute cooldown, auto-cleared on login success or password reset).
   - Client-side 60-second resend cooldown button countdown on the Forgot Password form.
2. **Server-Side Single-Device Logout & Token Revocation (M2):**
   - Added `POST /api/auth/logout` endpoint and new PostgreSQL `revoked_tokens` table storing SHA-256 hashes of logged-out JWTs until their natural expiration (with automatic periodic cleanup of expired rows).
   - `authMiddleware.ts` checks `revoked_tokens` alongside `token_version` and `is_disabled` on every authenticated request, ensuring logged-out JWTs cannot be replayed.
   - `POST /api/auth/logout-all` / account disable / password reset continue to increment `token_version` for global revocation across all devices.
3. **Google OAuth Pre-Hijack Guard (H2):**
   - Added `users.email_verified BOOLEAN NOT NULL DEFAULT false` column (backfilled to `true` for existing Google-linked accounts during migration).
   - Blocks silent account linking when an unverified password account matches a Google OAuth login email, preventing pre-registration account takeover.
4. **Strict CSP & XSS Hardening + Repo Exposure Protection (C2, H3, L1–L2):**
   - Externalized inline pre-paint script to `src/js/prepaint.js?v=2.10.6` and legal page tab script to `src/js/legalTabs.js?v=2.10.6`.
   - Removed `'unsafe-inline'` from `script-src` in both Express Helmet (`server.ts`) and Nginx config (`script-src 'self' https://accounts.google.com`).
   - Added Nginx dotfile/internal-directory/extension deny rules blocking `/.git`, `/server/`, `/docs/`, `/mobile/`, `/scripts/`, `/nginx/`, `.env`, `.sql`, `.md`, etc.
   - Tightened markdown preview link/URL sanitization (`src/js/notes.js`) and strict category hex color validation (`#RRGGBB`).
5. **Storage Quotas, Payload Caps & OOM Prevention (H1, M1, M3):**
   - Enforced per-user quotas on custom categories (`50`), day templates (`30`), weekly todos (`200`), habit logs per week (`500`), and schedule slots per week (`336`).
   - Enforced strict JSON backup import validation (`importDataJson`) with prototype-pollution guards (`__proto__`/`constructor`/`prototype` stripped), ISO date & slot key validation, and bounded payloads.
   - Express JSON body limit (`200kb`) with explicit `413` error handling; short-TTL (3-second) health check DB probe cache; production default loopback binding (`HOST=127.0.0.1` in `NODE_ENV=production`).
   - Enforced 50,000-character limit per note sheet and 150 KB per week (`MAX_NOTE_SHEET_CHARS = 50000`, up to `20` sheets/week) with live client character counter, warning banner, and `413` toast feedback.
6. **Notes Persistence & Finding 12 Retry Protection:**
   - Preserved `dailyContent` alongside `dailyEntries` in `todoRoutes.ts` and eliminated duplicate notes write payload in `apiClient.js`.
   - Scoped `resetNotesEditorContext({ clearFailedRetries })` so normal same-user page reloads retain pending offline note retries (`STATE.failedNotesWeekKeys`), while logout, session expiry, and different-user logins cleanly reset editor state.
   - Header badge updated to `v2.11.0 Web`; static asset cache-busting parameter aligned uniformly at `?v=2.10.6`.

### Database Impact & Migration Ordering:
- **New Column on `users`:** `email_verified BOOLEAN NOT NULL DEFAULT false` (`ALTER TABLE users ADD COLUMN IF NOT EXISTS email_verified BOOLEAN NOT NULL DEFAULT false;`) plus backfill `UPDATE users SET email_verified = true WHERE google_id IS NOT NULL AND email_verified = false;`.
- **New Table:** `revoked_tokens (token_hash VARCHAR(64) PRIMARY KEY, user_id UUID REFERENCES users(id) ON DELETE CASCADE, expires_at TIMESTAMP WITH TIME ZONE NOT NULL, revoked_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP)`.
- **New Indexes:**
  - `idx_pwd_reset_user_created ON password_reset_tokens (user_id, created_at DESC)`
  - `idx_revoked_tokens_expires ON revoked_tokens (expires_at)`
- **Schema Parity:** `server/src/db/schema.sql` and `server/src/db/migrate.ts` are 100% synchronized (verified by QA `schema:check`).
- **CRITICAL EXECUTION ORDER:** The database migration (`npm run migrate`) **MUST RUN BEFORE** reloading `dayflow-api` (Step 5.6).
  - *Why:* `authMiddleware.ts` queries `revoked_tokens` on **every** authenticated API request (`SELECT 1 FROM revoked_tokens WHERE token_hash = $1`). If `dayflow-api` reloads before `revoked_tokens` exists in PostgreSQL, every authenticated API call will fail with a missing relation error (`503`).
  - *Risk:* Millisecond-level metadata-only `ADD COLUMN IF NOT EXISTS`, small backfill on `users`, empty `CREATE TABLE IF NOT EXISTS`, and two small index builds; zero downtime.
- **Rollback Safety:** If code is reverted to `v2.10.0` (`b10155f`), `users.email_verified`, `revoked_tokens`, and the two new indexes remain safely dormant in PostgreSQL with zero impact on `v2.10.0`. No database rollback is required.

---

## 2. Pre-Deployment Tag & Repository Verification

Verify that the certified release tag `v2.11.0` resolves cleanly on GitHub:

```bash
# Verify tag resolves to expected certified commit
git rev-parse "v2.11.0^{commit}"

# Inspect release commit summary
git show v2.11.0 --stat
```

### QA Sign-Off Verification Certificate:
- **QA Retest Date:** 2026-12-15 (web/backend code certified at `196d51ff7f3a0f724a782b4a274ed91f73998c85`; followed only by mobile widget commit `73dae07` and `v2.11.0` version/runbook prep)
- **API Suite:** 5/5 batches passed (100% pass, including logout revocation, category hex validation, quotas, and note-sheet limits)
- **E2E Suite:** 152/152 passed across 13 batches — **0 remaining `test.fail()` markers** (Finding 12 note-retry persistence regression guard confirmed passing)
- **Static & Contract Guards:** `typecheck`, `contract:check`, `schema:check`, and `npm audit --omit=dev` (0 vulnerabilities) all clean
- **Note on `prodcheck`:** Skipped in QA's local sandbox only due to a port-5101 collision with QA's concurrent mobile test track; production-mode verification (`GET /docs` → `404`, strict CSP, loopback bind, C2 Nginx blocks) is explicitly verified live in Section 6 below.
- **Verdict:** ✅ Certified clear to ship from the web & backend side.

---

## 3. Critical Multi-App Coexistence Safety Rules

> [!CAUTION]
> **CRITICAL PRODUCTION SAFETY RULES FOR DEPLOYMENT TEAM:**
> 1. **DO NOT restart PostgreSQL service:** Never run `sudo systemctl restart postgresql`. PostgreSQL is shared with the production **HelpFinder4U** application.
> 2. **DO NOT touch HelpFinder directories, Nginx configs, or PM2 processes:** Do not modify anything under `/var/www/helpfinder`, `/etc/nginx/sites-available/helpfinder*`, `hf-api`, or `hf-web`.
> 3. **DO NOT run `pm2 restart all`:** Only reload the DayFlow process specifically: `pm2 reload dayflow-api --update-env`.
> 4. **DO NOT change the host default Node version (`nvm alias default`):** Keep the host on Node.js 20 LTS (`v20.20.1`).
> 5. **DO NOT reboot the server:** A server reboot will cause downtime for all hosted applications.

---

## 4. Pre-Deployment Health Check & Baseline Recording

### Step 4.1: Connect to Server via SSH
```bash
chmod 400 LightsailDefaultKey-ap-south-1.pem
ssh -i LightsailDefaultKey-ap-south-1.pem ubuntu@13.200.154.214
```

### Step 4.2: Record Pre-Deployment Health Baselines
```bash
# 1. Inspect PM2 processes and record current restart counts
pm2 status

# Expected output shows:
# dayflow-api    online    port 5000
# hf-api         online    port 5001
# hf-web         online    port 3000

# 2. Check Nginx web server status and identify DayFlow site config filename
sudo systemctl status nginx --no-pager
ls -la /etc/nginx/sites-enabled/

# 3. Check current live production API health
curl -s https://dayflowlive.com/api/health | jq .
# Expected: {"status":"online","database":"connected","service":"DayFlow API Server","version":"2.10.0",...}
```

---

## 5. Step-by-Step Production Deployment Procedure

### Quick-Reference Execution Sequence Checklist
For fast operational reference during deployment, follow this exact sequence:

| # | Step | Exact Command | Expected Output / Check | Logged Status |
|---|---|---|---|:---:|
| **1** | Database Snapshot | `sudo -u postgres pg_dump -Fc dayflow_db > ~/backups/dayflow_db_pre_v2.11.0_$(date +%Y%m%d_%H%M).dump` | Valid dump created (`pg_restore --list` clean) | `[ ]` |
| **2** | Record Rollback Pin | `cd /var/www/dayflow && git log -1 --oneline` | Record `b10155f` (`v2.10.0`) as rollback target | `[ ]` |
| **3** | Fetch Tags | `git fetch --tags origin` | Latest tags fetched (`v2.11.0`) | `[ ]` |
| **4** | Checkout Release | `git checkout v2.11.0` | `HEAD detached at v2.11.0` | `[ ]` |
| **5** | Verify Clean Tree | `git status` | `nothing to commit, working tree clean` | `[ ]` |
| **6** | Host Node Runtime Check | `node --version` | `v20.x.x` LTS (DO NOT change NVM default) | `[ ]` |
| **7** | **Execute DB Migration**<br>*(MUST precede API reload)* | `cd /var/www/dayflow/server && npm run migrate` | `✅ DayFlow schema migrations and indexes completed successfully!` | `[ ]` |
| **8** | Verify Schema in DB | `sudo -u postgres psql -d dayflow_db -c "\d users" -c "\d revoked_tokens"` | `users.email_verified` & `revoked_tokens` table + indexes present | `[ ]` |
| **9** | Install & Build Server | `npm ci --omit=dev && npm run build` | Exit code `0`, `dayflow-server@2.11.0`, `dist/server.js` & `dist/admin/cli.js` built | `[ ]` |
| **10** | *(Optional)* Archive/Flush Stale Error Log | `cp ~/.pm2/logs/dayflow-api-error.log ~/backups/ && pm2 flush dayflow-api` | Clears legacy Oct 5 UUID error line before reload | `[ ]` |
| **11** | Graceful PM2 Reload | `pm2 reload dayflow-api --update-env` | Status `online`, restart count increments by 1 | `[ ]` |
| **12** | Verify Exact API Boot Logs | `pm2 logs dayflow-api --lines 25 --nostream` | `🚀 DayFlow Express REST API running on http://localhost:5000` & `✅ Connected directly to PostgreSQL Database ('dayflow_db' on localhost:5432)!` (no Swagger line) | `[ ]` |
| **13** | Verify Admin CLI | `npm run admin -- stats` | Banner `(v2.11.0)` + user & ledger telemetry | `[ ]` |
| **14** | Harden Nginx Config & Reload | Backup `dayflow.conf`, apply C2/H3/rate-limit blocks, `sudo nginx -t && sudo systemctl reload nginx` | `syntax is ok, test is successful`, clean reload | `[ ]` |

---

### Step 5.1: Database Pre-Upgrade Backup (MANDATORY)
Perform a full custom-format snapshot backup of PostgreSQL before modifying code or schema:
```bash
mkdir -p ~/backups
sudo -u postgres pg_dump -Fc dayflow_db > ~/backups/dayflow_db_pre_v2.11.0_$(date +%Y%m%d_%H%M).dump

# Verify backup integrity (must show valid archive header and TOC without errors)
ls -lh ~/backups/dayflow_db_pre_v2.11.0_*.dump
pg_restore --list ~/backups/dayflow_db_pre_v2.11.0_*.dump | head -n 10
```

### Step 5.2: Record Rollback Baseline Commit
```bash
cd /var/www/dayflow
git log -1 --oneline
# Expected: b10155f ... (v2.10.0) — record this commit hash and tag as the rollback target.
```

### Step 5.3: Fetch Latest Remote Tags & Checkout `v2.11.0`
```bash
cd /var/www/dayflow

# Fetch latest tags and commits from origin
git fetch --tags origin

# Checkout the certified v2.11.0 production release tag
git checkout v2.11.0

# Verify checkout status
git describe --tags
# Output MUST BE: v2.11.0

git status
# Output MUST SHOW: HEAD detached at v2.11.0, nothing to commit, working tree clean
```

### Step 5.3.1: Host Node.js Runtime & Environment Verification
```bash
node --version
# Expected: v20.x.x (Lightsail production runtime is Node 20 LTS, e.g. v20.20.1)

# Confirm APP_URL and NODE_ENV=production are present in server/.env (values hidden)
grep -E '^(NODE_ENV|PORT|APP_URL|ALLOWED_ORIGINS|HOST)=' /var/www/dayflow/server/.env | sed 's/=.*/=<SET>/'
```

> [!NOTE]
> - **Do NOT run `nvm alias default` or upgrade Node on the host.** DayFlow `v2.11.0` targets Node.js 20 LTS (`"engines": { "node": ">=20.0.0" }`). Any `EBADENGINE` advisory from `google-auth-library` during `npm ci` is benign.
> - **Loopback Binding (`M3`):** In `NODE_ENV=production`, `dayflow-api` now binds to `127.0.0.1:5000` by default (unless overridden by `HOST`), matching Lightsail Nginx's `proxy_pass http://127.0.0.1:5000/api/`. No `.env` change is required.

### Step 5.4: Execute Database Schema Migration (CRITICAL STEP)
> [!IMPORTANT]
> This step **MUST RUN BEFORE** reloading `dayflow-api` (Step 5.6). It adds `users.email_verified` (and backfills `true` for existing Google users), creates the `revoked_tokens` table queried by `authMiddleware.ts` on every authenticated request, and adds `idx_pwd_reset_user_created` and `idx_revoked_tokens_expires`.

```bash
cd /var/www/dayflow/server

# Execute additive migration script
npm run migrate

# Expected Output:
# 🔄 Running DayFlow PostgreSQL schema migrations...
# ✅ DayFlow schema migrations and indexes completed successfully!
```

### Step 5.4.1: Verify `users.email_verified`, `revoked_tokens`, & New Indexes in PostgreSQL
```bash
# 1. Verify email_verified column on users table
sudo -u postgres psql -d dayflow_db -c "\d users"
# Confirm column: email_verified | boolean | not null | false

# 2. Verify Google-linked accounts were backfilled to email_verified = true
sudo -u postgres psql -d dayflow_db -c "SELECT count(*) FILTER (WHERE google_id IS NOT NULL) AS google_users, count(*) FILTER (WHERE email_verified = true) AS verified_users FROM users;"
# Confirm verified_users >= google_users

# 3. Verify revoked_tokens table and idx_revoked_tokens_expires index
sudo -u postgres psql -d dayflow_db -c "\d revoked_tokens"
# Confirm columns: token_hash (PK), user_id (FK -> users), expires_at, revoked_at
# Confirm index: "idx_revoked_tokens_expires" btree (expires_at)

# 4. Verify idx_pwd_reset_user_created index on password_reset_tokens
sudo -u postgres psql -d dayflow_db -c "\d password_reset_tokens"
# Confirm index: "idx_pwd_reset_user_created" btree (user_id, created_at DESC)
```

### Step 5.5: Build Server TypeScript Bundle (API + Admin CLI)
```bash
cd /var/www/dayflow/server

# Install production dependencies cleanly
npm ci --omit=dev

# Compile TypeScript to dist/
npm run build

# Verify build succeeded with exit code 0
echo $?
# Output MUST BE: 0
# Build header MUST report: dayflow-server@2.11.0

# Confirm both dist/server.js and dist/admin/cli.js were compiled
ls -l dist/server.js dist/admin/cli.js
```

### Step 5.5.1: *(Optional)* Archive & Clear Legacy Pre-Existing PM2 Error Log
Prior production runs carried a single stale Oct 5 (`v2.7.0`-era) UUID log line in `~/.pm2/logs/dayflow-api-error.log`. To start `v2.11.0` with a clean error baseline without losing historical logs:
```bash
if [ -s ~/.pm2/logs/dayflow-api-error.log ]; then
  cp ~/.pm2/logs/dayflow-api-error.log ~/backups/dayflow-api-error_pre_v2.11.0_$(date +%Y%m%d_%H%M).log
  pm2 flush dayflow-api
fi
```

### Step 5.6: Zero-Downtime PM2 API Graceful Reload
```bash
# Gracefully reload dayflow-api ONLY (never pm2 restart all)
pm2 reload dayflow-api --update-env

# Verify PM2 status shows dayflow-api online and hf-api/hf-web restart counts unchanged
pm2 status

# Inspect recent logs to verify EXACT clean boot strings
pm2 logs dayflow-api --lines 25 --nostream
```

**Expected exact boot log strings in `dayflow-api-out.log`:**
```text
🚀 DayFlow Express REST API running on http://localhost:5000
✅ Connected directly to PostgreSQL Database ('dayflow_db' on localhost:5432)!
```
- **Confirm ABSENT:** `📚 Interactive Swagger API Documentation` must **NOT** appear (production gate active).
- **Confirm loopback bind (`M3`):**
  ```bash
  ss -tlnp | grep :5000
  # Expected: LISTEN ... 127.0.0.1:5000
  ```

### Step 5.7: Harden Lightsail Nginx Configuration & Reload (REQUIRED for C2 & H3)
Because Lightsail serves DayFlow static files directly from `root /var/www/dayflow;`, updating `/etc/nginx/sites-available/dayflow.conf` (verify exact filename from Step 4.2) is **required** to close repository exposure (`.git`, `/server/`, `/docs/`, `.env`) and enforce strict CSP headers (`script-src 'self' https://accounts.google.com` without `'unsafe-inline'`).

#### 5.7.1: Back Up Current Nginx Site Configuration
```bash
# Confirm exact filename first (typically /etc/nginx/sites-available/dayflow.conf)
DAYFLOW_NGINX="/etc/nginx/sites-available/dayflow.conf"
ls -la "$DAYFLOW_NGINX"

# Create timestamped backup before editing
sudo cp "$DAYFLOW_NGINX" ~/backups/dayflow.conf.pre_v2.11.0_$(date +%Y%m%d_%H%M).bak
```

#### 5.7.2: Verify New Externalized CSP Scripts Exist in Web Root
```bash
ls -l /var/www/dayflow/src/js/prepaint.js /var/www/dayflow/src/js/legalTabs.js \
      /var/www/dayflow/about.html /var/www/dayflow/terms.html /var/www/dayflow/privacy.html
```

#### 5.7.3: *(Recommended)* Add Isolated Edge Rate-Limit Zones for DayFlow
Create an isolated drop-in file in `/etc/nginx/conf.d/` (included inside Nginx's `http {}` block without modifying `/etc/nginx/nginx.conf` or HelpFinder4U):
```bash
sudo tee /etc/nginx/conf.d/dayflow-ratelimit.conf > /dev/null <<'EOF'
# DayFlow v2.11.0 Edge Rate & Connection Limiting Zones (isolated from HelpFinder4U)
limit_req_zone $binary_remote_addr zone=dayflow_auth_strict:10m rate=5r/m;
limit_req_zone $binary_remote_addr zone=dayflow_auth_login:10m rate=20r/m;
limit_req_zone $binary_remote_addr zone=dayflow_api_general:10m rate=120r/m;
limit_conn_zone $binary_remote_addr zone=dayflow_conn_ip:10m;
EOF
```

#### 5.7.4: Update DayFlow HTTPS `server {}` Block in `/etc/nginx/sites-available/dayflow.conf`
Open `/etc/nginx/sites-available/dayflow.conf` (`sudo nano /etc/nginx/sites-available/dayflow.conf`) and ensure the HTTPS (`listen 443 ssl ...`) `server {}` block contains:

1. **Security Headers (H3 — strict `script-src` without `'unsafe-inline'`):**
   ```nginx
   # Concurrent connection cap per client IP (optional if Step 5.7.3 applied)
   limit_conn dayflow_conn_ip 40;
   limit_req_status 429;

   add_header X-Frame-Options "SAMEORIGIN" always;
   add_header X-Content-Type-Options "nosniff" always;
   add_header Referrer-Policy "strict-origin-when-cross-origin" always;
   add_header Permissions-Policy "geolocation=(), microphone=(), camera=()" always;
   add_header Content-Security-Policy "default-src 'self'; script-src 'self' https://accounts.google.com; connect-src 'self' https://accounts.google.com; frame-src 'self' https://accounts.google.com; style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; font-src 'self' https://fonts.gstatic.com; img-src 'self' data: https:; object-src 'none'; base-uri 'self'; frame-ancestors 'self';" always;
   ```
   *(Keep existing Certbot SSL directives and `Strict-Transport-Security` header intact.)*

2. **C2 Repository Exposure Blocks (place BEFORE `location /`):**
   ```nginx
   # C2: CRITICAL — Block dotfiles (.git, .env) and non-public repository folders/files
   location ~ /\. {
       deny all;
       return 404;
   }
   location ~* ^/(server|docs|mobile|scripts|nginx|temp|scratch|node_modules)/ {
       deny all;
       return 404;
   }
   location ~* \.(md|ts|sql|yml|yaml|lock|sh|bat|cjs|example|env)$ {
       deny all;
       return 404;
   }
   ```

3. **Edge Rate-Limited Auth & API Proxy Blocks (if Step 5.7.3 applied; place BEFORE `location /api/`):**
   ```nginx
   location ~ ^/api/auth/(forgot-password|register)$ {
       limit_req zone=dayflow_auth_strict burst=5 nodelay;
       proxy_pass http://127.0.0.1:5000;
       proxy_http_version 1.1;
       proxy_set_header Host $host;
       proxy_set_header X-Real-IP $remote_addr;
       proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
       proxy_set_header X-Forwarded-Proto $scheme;
       proxy_read_timeout 60s;
   }

   location ~ ^/api/auth/(login|google|reset-password)$ {
       limit_req zone=dayflow_auth_login burst=10 nodelay;
       proxy_pass http://127.0.0.1:5000;
       proxy_http_version 1.1;
       proxy_set_header Host $host;
       proxy_set_header X-Real-IP $remote_addr;
       proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
       proxy_set_header X-Forwarded-Proto $scheme;
       proxy_read_timeout 60s;
   }
   ```
   *(And inside the existing `location /api/` block, add `limit_req zone=dayflow_api_general burst=40 nodelay;`.)*

#### 5.7.5: Test & Reload Nginx
```bash
# Test Nginx configuration syntax before touching live traffic
sudo nginx -t
# Output MUST BE:
# nginx: the configuration file /etc/nginx/nginx.conf syntax is ok
# nginx: configuration file /etc/nginx/nginx.conf test is successful

# Reload Nginx gracefully
sudo systemctl reload nginx
```

---

## 6. Post-Deployment Verification & Smoke Tests

Execute these validation commands immediately from the server and an external browser:

### Smoke Test 1: Verify API Root & Version (`2.11.0`)
```bash
curl -s https://dayflowlive.com/api/ | jq .
# Expected exact shape (note: NO interactiveDocs key in production):
# {
#   "name": "DayFlow REST API Server",
#   "version": "2.11.0",
#   "status": "online",
#   "healthCheck": "https://dayflowlive.com/api/health",
#   "endpoints": {
#     "auth": "/api/auth (POST /register, POST /login, POST /google, GET /me)",
#     "schedule": "/api/schedule (GET /week/:weekStart, POST /slot, DELETE /slot)",
#     "habits": "/api/habits (GET /week/:weekStart, POST /log, DELETE /:id)",
#     "todos": "/api/todos (GET /week/:weekStart, POST /todo, PATCH /:id, DELETE /:id, POST /notes)",
#     "templates": "/api/templates (GET /, POST /, PUT /:id, DELETE /:id)",
#     "categories": "/api/categories (GET /, POST /, PUT /:id, DELETE /:id)",
#     "health": "/api/health"
#   }
# }
```

### Smoke Test 2: Verify Health Endpoint
```bash
curl -s https://dayflowlive.com/api/health | jq .
# Expected exact shape (note: NO uptime field):
# {
#   "status": "online",
#   "database": "connected",
#   "service": "DayFlow API Server",
#   "version": "2.11.0",
#   "timestamp": "..."
# }
```

### Smoke Test 3: Verify Auth Guards, Logout Endpoint & Production Swagger Gate
```bash
# 1. Unauthenticated POST /api/auth/logout must return 401
curl -s -o /dev/null -w "POST /api/auth/logout: %{http_code}\n" -X POST https://dayflowlive.com/api/auth/logout
# Expected: 401

# 2. Unauthenticated DELETE /api/auth/account must return 401
curl -s -o /dev/null -w "DELETE /api/auth/account: %{http_code}\n" -X DELETE https://dayflowlive.com/api/auth/account
# Expected: 401

# 3. Unauthenticated GET /api/categories must return 401
curl -s -o /dev/null -w "GET /api/categories: %{http_code}\n" https://dayflowlive.com/api/categories
# Expected: 401

# 4. Swagger UI must remain disabled in production (404)
curl -s -o /dev/null -w "GET /docs: %{http_code}\n" https://dayflowlive.com/docs
# Expected: 404
```

### Smoke Test 4: Verify Server-Side Admin CLI (`npm run admin -- stats`)
```bash
cd /var/www/dayflow/server
npm run admin -- stats
# Expected exact banner and boxed table format:
# ================================================================
#    🛡️  DAYFLOW DEVOPS & ADMINISTRATIVE CLI (v2.11.0)
#    Zero-Attack-Surface Operations • Strict User Privacy
# ================================================================
#
# 📊 Fetching DayFlow Platform Telemetry & Metrics...
#
# ┌─────────────────────────────────────────────────────────────┐
# │ Database Storage Footprint:  ...                            │
# ├─────────────────────────────────────────────────────────────┤
# │ Total Registered Users:      ...                            │
# │  • Active Accounts:          ...                            │
# │  • Suspended Accounts:       ...                            │
# │  • Google Auth Users:        ...                            │
# │  • Password Auth Users:      ...                            │
# ├─────────────────────────────────────────────────────────────┤
# │ Productivity Records Ledger:                                │
# │  • Schedule Weeks:           ...                            │
# │  • Schedule Slots:           ...            (... productive) │
# │  • Habit Logs:               ...                            │
# │  • Todo Items:               ...            (... completed)  │
# │  • Custom Categories:        ...                            │
# │  • Day Templates:            ...                            │
# └─────────────────────────────────────────────────────────────┘
```
*(Note: `Google Auth Users` and `Password Auth Users` count independent auth methods enabled per user; hybrid accounts with both Google OAuth and a password set appear in both counts, so their sum may exceed `Total Registered Users`.)*

### Smoke Test 5: Verify C2 Repo Protection, Strict CSP Headers & Cache-Busting (`?v=2.10.6`)
```bash
# 1. C2: Verify dotfiles, server code, docs, and internal files return 404
for path in "/.git/HEAD" "/server/package.json" "/server/.env" "/docs/DEPLOYMENT_v2.10.0_PRODUCTION.md" "/docker-compose.prod.yml"; do
  echo -n "$path -> "
  curl -s -o /dev/null -w "%{http_code}\n" "https://dayflowlive.com$path"
done
# Expected: ALL MUST RETURN 404

# 2. H3: Verify strict Content-Security-Policy header (NO 'unsafe-inline' in script-src)
curl -s -I https://dayflowlive.com/ | grep -iE 'content-security-policy|permissions-policy|x-frame-options|x-content-type-options'
# Expected: Content-Security-Policy contains "script-src 'self' https://accounts.google.com"

# 3. Verify index.html serves v2.11.0 Web badge and v=2.10.6 assets (including prepaint.js)
curl -s https://dayflowlive.com/ | grep -E 'v2.11.0 Web|v=2.10.6'
# Expected matches:
# <link rel="stylesheet" href="src/css/styles.css?v=2.10.6">
# <script src="src/js/prepaint.js?v=2.10.6"></script>
# <span class="badge">v2.11.0 Web</span>
# <script type="module" src="src/js/app.js?v=2.10.6"></script>

# 4. Verify standalone legal pages and externalized CSP scripts return HTTP 200
for path in "/about.html" "/terms.html" "/privacy.html" "/src/js/prepaint.js" "/src/js/legalTabs.js"; do
  echo -n "$path -> "
  curl -s -o /dev/null -w "%{http_code}\n" "https://dayflowlive.com$path"
done
# Expected: ALL MUST RETURN 200
```

### Smoke Test 6: End-to-End Browser Verification
Open `https://dayflowlive.com` in a browser (with DevTools Console open to verify **0 CSP violations**):
1. **Strict CSP & Login Screen:**
   - Page loads with zero Content-Security-Policy console errors.
   - Footer links (**About Us**, **Terms & Conditions**, **Privacy Policy**) open the in-app modal; **↗ Full Page** opens `/about.html` (or `/terms.html`, `/privacy.html`), tab switching works smoothly (`legalTabs.js`), and **← Launch DayFlow** returns directly to login.
2. **Forgot Password Cooldown UI:**
   - Open **Forgot Password?** from login, verify the form renders cleanly (no console errors). *(Only submit using a test account if desired; confirm 60s countdown button state.)*
3. **Header Badge & "NOW" Cell Auto-Centering:**
   - Sign in → header displays **`v2.11.0 Web`** and schedule grid auto-centers on the **"📍 NOW"** 30-minute slot.
   - Reload (`F5` / `Ctrl+R`) → schedule grid re-centers on **"📍 NOW"** with zero CSP errors.
4. **Notes Persistence & 50,000-Char Counter:**
   - Open **Notes & Todo** → type a short note, verify "Saved" indicator and live `words • chars / 50,000` counter.
   - Reload page → note persists intact.
5. **Server-Side Logout Revocation:**
   - Click **Logout** → cleanly returns to login screen, clears session, and revokes the JWT on the server (`POST /api/auth/logout` returns `200` in Network tab).

---

## 7. Coexisting Application Health Check (HelpFinder4U)

Confirm that HelpFinder4U was completely unaffected:
```bash
# 1. Inspect HelpFinder PM2 processes (restart counts must NOT have increased from Step 4.2)
pm2 status

# 2. Query HelpFinder API endpoint
curl -s -I http://127.0.0.1:5001/api/health | head -n 3
# Expected: HTTP/1.1 200 OK

# 3. Query HelpFinder Web frontend
curl -s -I http://127.0.0.1:3000/ | head -n 3
# Expected: HTTP/1.1 200 OK
```

---

## 8. Rollback Runbook (Zero-Downtime Reversion)

If a critical issue is discovered post-deployment, revert cleanly to `v2.10.0` (`b10155f`):

```bash
cd /var/www/dayflow

# 1. Checkout previous certified release tag (v2.10.0)
git checkout v2.10.0

# 2. Rebuild server bundle
cd /var/www/dayflow/server
npm ci --omit=dev
npm run build

# 3. Reload PM2 process
pm2 reload dayflow-api --update-env

# 4. (If Nginx CSP/rate-limit rules caused an issue) Restore pre-upgrade Nginx config
#    NOTE: Keep the C2 dotfile/directory deny blocks even on rollback if possible,
#    or restore the full backup from Step 5.7.1:
# sudo cp ~/backups/dayflow.conf.pre_v2.11.0_*.bak /etc/nginx/sites-available/dayflow.conf
# sudo rm -f /etc/nginx/conf.d/dayflow-ratelimit.conf
sudo nginx -t && sudo systemctl reload nginx

# 5. Verify rollback health
curl -s https://dayflowlive.com/api/health | jq .
# Expected: "version": "2.10.0", "database": "connected"
```
*(Note: Database rollback is **NOT** required. The additive `users.email_verified` column, `revoked_tokens` table, and two new indexes remain safely dormant in PostgreSQL without affecting `v2.10.0`.)*

---

## 9. Post-Execution Log & Production Sign-Off Certificate

*(Note: To be completed by the Deployment Team upon executing the rollout.)*

### Server & CLI Verification Checklist
- [ ] **Database Backup:** `dayflow_db_pre_v2.11.0_*.dump` verified with `pg_restore --list`.
- [ ] **Database Migration (Pre-Reload):** `npm run migrate` succeeded; `users.email_verified`, `revoked_tokens`, `idx_revoked_tokens_expires`, and `idx_pwd_reset_user_created` verified in `psql`.
- [ ] **API Build & Boot:** `npm run build` reported `dayflow-server@2.11.0` (exit `0`); `pm2 logs` confirmed exact boot strings (`🚀 DayFlow Express REST API running on http://localhost:5000`, `✅ Connected directly to PostgreSQL Database ('dayflow_db' on localhost:5432)!`), no Swagger line, listening on `127.0.0.1:5000`.
- [ ] **API Root & Health:** `GET /api/` and `GET /api/health` both report `"version": "2.11.0"`, `"status": "online"`, `"database": "connected"`.
- [ ] **Auth Guards & Swagger Gate:** Unauthenticated `POST /api/auth/logout`, `DELETE /api/auth/account`, `GET /api/categories` return `401`; `GET /docs` returns `404`.
- [ ] **Admin CLI Operational:** `npm run admin -- stats` displays `(v2.11.0)` banner and clean telemetry over SSH.
- [ ] **Nginx C2 Repo Protection:** `/.git/HEAD`, `/server/package.json`, `/server/.env`, `/docs/DEPLOYMENT_v2.10.0_PRODUCTION.md`, `/docker-compose.prod.yml` all return `404`.
- [ ] **Nginx H3 Strict CSP & Static Assets:** `Content-Security-Policy` header active without `'unsafe-inline'` in `script-src`; `/about.html`, `/terms.html`, `/privacy.html`, `/src/js/prepaint.js`, `/src/js/legalTabs.js` all return `200`; `index.html` serves `v2.11.0 Web` & `?v=2.10.6`.
- [ ] **HelpFinder4U Coexistence:** `hf-web` and `hf-api` remain `online` with unchanged restart counts and HTTP `200` health responses.

### Per-Item Browser Verification Checklist (Smoke Test 6)
Record explicit pass/fail and brief observation/evidence for **each** browser item:

- [ ] **6.1 Strict CSP & Zero Console Errors:** Login screen and authenticated dashboard load with 0 CSP violations in DevTools Console.
  - *Evidence / Notes:* ______________________________________________________
- [ ] **6.2 Legal Pages & Tab Switching:** Footer links open in-app modal; **↗ Full Page** (`/about.html`, `/terms.html`, `/privacy.html`) switches tabs smoothly via `legalTabs.js` and **← Launch DayFlow** returns directly to login.
  - *Evidence / Notes:* ______________________________________________________
- [ ] **6.3 Header Badge & "NOW" Cell Auto-Centering:** Header displays `v2.11.0 Web`; schedule grid centers on **"📍 NOW"** on both initial login and full page reload (`F5`).
  - *Evidence / Notes:* ______________________________________________________
- [ ] **6.4 Notes Persistence & 50k-Char Counter:** Note edit saves (`Saved`), displays `words • chars / 50,000` counter, and persists across page reload.
  - *Evidence / Notes:* ______________________________________________________
- [ ] **6.5 Server-Side Logout Revocation:** Clicking **Logout** calls `POST /api/auth/logout` (`200`), clears client session, and returns cleanly to login screen.
  - *Evidence / Notes:* ______________________________________________________

### Execution Log & Sign-Off Record

```
========================================================================
DAYFLOW PRODUCTION DEPLOYMENT SIGN-OFF: RELEASE v2.11.0
========================================================================
Deployment Date:     ____________________ (YYYY-MM-DD)
Deployment Time:     ________ to ________ (UTC / Local)
Deployment Engineer: ____________________
Rollback Baseline:   v2.10.0 (b10155f)
Target Release Tag:  v2.11.0
Git Checkout Tag:    v2.11.0 confirmed (git describe --tags -> v2.11.0)
Commit SHA:          Confirmed via git rev-parse "v2.11.0^{commit}"
Database Backup:     ~/backups/dayflow_db_pre_v2.11.0_*.dump verified
Database Migration:  npm run migrate -> email_verified & revoked_tokens verified
API Build Status:    tsc build successful (dayflow-server@2.11.0)
Admin CLI Check:     npm run admin -- stats (v2.11.0) verified
PM2 Process Status:  dayflow-api online, loopback 127.0.0.1:5000, exact boot logs
Nginx Hardening:     C2 deny rules (404) + H3 strict CSP + reload verified
API Health Check:    GET /api/health -> version: 2.11.0, database: connected
Web Asset Check:     HTML header badge v2.11.0 Web, cache-buster ?v=2.10.6
Browser Smoke Test:  Items 6.1 – 6.5 individually verified above
HelpFinder Coexist:  hf-web & hf-api verified online and untouched
========================================================================
DEPLOYMENT RESULT:   [  ] SUCCESSFUL ROLLOUT    [  ] ROLLBACK TRIGGERED
SIGN-OFF VERDICT:    [  ] APPROVED & CERTIFIED IN PRODUCTION
========================================================================
Engineer Notes:
________________________________________________________________________
________________________________________________________________________
========================================================================
```
