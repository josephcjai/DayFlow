/**
 * Authentication Routes (Register, Login, Google OAuth, Logout, Password Management & Account Deletion)
 */
import { Router } from 'express';
import bcrypt from 'bcryptjs';
import jwt from 'jsonwebtoken';
import crypto from 'crypto';
import { OAuth2Client } from 'google-auth-library';
import { memoryStore, executeQuery, pool } from '../db/db.js';
import { authMiddleware, AuthenticatedRequest } from '../middleware/authMiddleware.js';
import {
  loginRateLimiter,
  registerRateLimiter,
  forgotPasswordRateLimiter,
  resetPasswordRateLimiter,
  sensitiveAccountRateLimiter,
  authReadRateLimiter,
  getAccountLockoutRemainingSeconds,
  recordFailedLoginAttempt,
  clearFailedLoginAttempts
} from '../middleware/rateLimiter.js';
import { sendError } from '../utils/errorHandler.js';
import { EmailService } from '../utils/emailService.js';
import { JWT_SECRET, hashTokenForRevocation } from '../utils/jwtConfig.js';

const router = Router();
const isProd = process.env.NODE_ENV === 'production';

// Finding 26: Pre-computed dummy bcrypt hash (10 rounds) to equalize login timing for non-existent users
const DUMMY_BCRYPT_HASH = '$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy';

// Basic RFC-practical email syntax guard (M4)
const EMAIL_REGEX = /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/;

// Per-email password reset throttling limits (C1)
const RESET_BURST_MAX_15M = parseInt(process.env.RESET_EMAIL_MAX_15M || '2', 10);
const RESET_DAILY_MAX_24H = parseInt(process.env.RESET_EMAIL_MAX_24H || '5', 10);

function signAuthToken(userId: string, email: string, tokenVersion: number): string {
  return jwt.sign(
    { userId, email, tokenVersion, jti: crypto.randomUUID() },
    JWT_SECRET,
    { expiresIn: '30d' }
  );
}

// Get Public Auth Configuration (e.g. Google Client ID)
router.get('/config', authReadRateLimiter, (_req, res) => {
  res.json({
    googleClientId: process.env.GOOGLE_CLIENT_ID || ''
  });
});

// Google One-Tap / Identity Services Login & Registration
router.post('/google', loginRateLimiter, async (req, res) => {
  try {
    const { credential } = req.body;
    if (!credential || typeof credential !== 'string') {
      return res.status(400).json({ error: 'Google credential token is required' });
    }

    const googleClientId = process.env.GOOGLE_CLIENT_ID;
    if (!googleClientId) {
      return res.status(500).json({ error: 'GOOGLE_CLIENT_ID is not configured in the server environment (.env)' });
    }

    const client = new OAuth2Client(googleClientId);
    const ticket = await client.verifyIdToken({
      idToken: credential,
      audience: googleClientId,
    });

    const payload = ticket.getPayload();
    if (!payload || !payload.email) {
      return res.status(401).json({ error: 'Unable to verify Google credential token.' });
    }

    // C3: Require Google to attest that the email address is verified
    if (payload.email_verified !== true) {
      return res.status(401).json({ error: 'Google account email address is not verified.' });
    }

    const googleId = payload.sub;
    const cleanEmail = payload.email.trim().toLowerCase();
    const displayName = (payload.name || payload.email.split('@')[0] || 'DayFlow User').slice(0, 100);
    const avatarUrl = payload.picture || null;

    // Check existing user by google_id or email
    const userResult = await executeQuery('SELECT * FROM users WHERE google_id = $1 OR LOWER(email) = $2', [googleId, cleanEmail]);
    let user = userResult.rows[0];

    if (user) {
      if (user.is_disabled) {
        return res.status(403).json({ error: 'This account has been suspended. Please contact support.' });
      }

      // C3: Anti-Pre-Hijacking Guard
      // If an unverified password account was pre-registered with this email before the real Google owner
      // ever signed in, neutralize the unverified password and revoke any pre-existing sessions/reset tokens.
      const isUnverifiedPreRegistration = !user.google_id && user.email_verified === false;
      if (isUnverifiedPreRegistration) {
        const takeoverRes = await executeQuery(
          `UPDATE users
           SET google_id = $1,
               avatar_url = COALESCE(avatar_url, $2),
               display_name = COALESCE(display_name, $3),
               password_hash = NULL,
               email_verified = true,
               token_version = COALESCE(token_version, 1) + 1
           WHERE id = $4
           RETURNING *`,
          [googleId, avatarUrl, displayName, user.id]
        );
        await executeQuery('UPDATE password_reset_tokens SET used = TRUE WHERE user_id = $1 AND used = FALSE', [user.id]);
        if (takeoverRes.rows[0]) {
          user = takeoverRes.rows[0];
        }
      } else if (!user.google_id || !user.avatar_url || !user.email_verified) {
        // Legitimate verified account (or already Google-linked): preserve hybrid password & link Google cleanly
        const linkRes = await executeQuery(
          `UPDATE users
           SET google_id = COALESCE(google_id, $1),
               avatar_url = COALESCE(avatar_url, $2),
               display_name = COALESCE(display_name, $3),
               email_verified = true
           WHERE id = $4
           RETURNING *`,
          [googleId, avatarUrl, displayName, user.id]
        );
        if (linkRes.rows[0]) {
          user = linkRes.rows[0];
        }
      }
    } else {
      // Create new verified Google user without password_hash
      const insertResult = await executeQuery(
        'INSERT INTO users (email, display_name, google_id, avatar_url, email_verified) VALUES ($1, $2, $3, $4, true) RETURNING id, email, display_name, avatar_url, token_version, password_hash, email_verified',
        [cleanEmail, displayName, googleId, avatarUrl]
      );
      user = insertResult.rows[0];

      if (!user && !isProd) {
        user = { id: `usr_${Date.now()}`, email: cleanEmail, displayName, googleId, avatarUrl, email_verified: true, token_version: 1 };
        memoryStore.users.push(user);
      }
    }

    clearFailedLoginAttempts(cleanEmail);

    const token = signAuthToken(user.id, user.email, user.token_version ?? user.tokenVersion ?? 1);
    res.json({
      message: 'Google authentication successful',
      token,
      user: {
        id: user.id,
        email: user.email,
        displayName: user.display_name || user.displayName,
        avatarUrl: user.avatar_url || user.avatarUrl || avatarUrl,
        hasPassword: !!(user.password_hash || user.passwordHash)
      },
    });
  } catch (err: any) {
    console.error('Google Auth Verification Error:', err);
    res.status(401).json({ error: 'Invalid Google credential: ' + (err.message || 'Verification failed') });
  }
});

// Register New User
router.post('/register', registerRateLimiter, async (req, res) => {
  try {
    const { email, password, displayName } = req.body;
    if (!email || !password) {
      return res.status(400).json({ error: 'Email and password are required' });
    }

    if (typeof email !== 'string' || typeof password !== 'string') {
      return res.status(400).json({ error: 'Email and password must be valid strings' });
    }

    // Finding 27: Email length validation (max 255 chars for database column)
    if (email.length > 255) {
      return res.status(400).json({ error: 'Email address cannot exceed 255 characters' });
    }

    const cleanEmail = email.trim().toLowerCase();
    // M4: Validate basic email format
    if (!EMAIL_REGEX.test(cleanEmail)) {
      return res.status(400).json({ error: 'Please enter a valid email address' });
    }

    // Finding 23: displayName validation (string check and 100-char max cap)
    if (displayName !== undefined && displayName !== null) {
      if (typeof displayName !== 'string') {
        return res.status(400).json({ error: 'Display name must be a string' });
      }
      if (displayName.length > 100) {
        return res.status(400).json({ error: 'Display name cannot exceed 100 characters' });
      }
    }

    // Finding 16 & 19: String check, trim length check, and max 72 bcrypt length (chars & bytes)
    if (password.trim().length < 6) {
      return res.status(400).json({ error: 'Password must be at least 6 characters long' });
    }

    if (password.length > 72) {
      return res.status(400).json({ error: 'Password cannot exceed 72 characters' });
    }

    if (Buffer.byteLength(password, 'utf8') > 72) {
      return res.status(400).json({ error: 'Password cannot exceed 72 bytes' });
    }

    const salt = await bcrypt.genSalt(10);
    const passwordHash = await bcrypt.hash(password, salt);

    // Check existing user in PostgreSQL
    const existing = await executeQuery('SELECT id FROM users WHERE LOWER(email) = $1', [cleanEmail]);
    if (existing.rows.length > 0) {
      return res.status(400).json({ error: 'An account with this email already exists. Please sign in.' });
    }

    const result = await executeQuery(
      'INSERT INTO users (email, password_hash, display_name, email_verified) VALUES ($1, $2, $3, false) RETURNING id, email, display_name, token_version',
      [cleanEmail, passwordHash, (displayName && displayName.trim()) || 'DayFlow User']
    );

    let user = result.rows[0];
    if (!user && !isProd) {
      user = { id: `usr_${Date.now()}`, email: cleanEmail, displayName: (displayName && displayName.trim()) || 'DayFlow User', token_version: 1, email_verified: false };
      memoryStore.users.push({ ...user, passwordHash });
    }

    const token = signAuthToken(user.id, user.email, user.token_version ?? 1);
    res.json({
      message: 'Registration successful',
      token,
      user: {
        id: user.id,
        email: user.email,
        displayName: user.display_name || user.displayName,
        hasPassword: true
      }
    });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Login User
router.post('/login', loginRateLimiter, async (req, res) => {
  try {
    const { email, password } = req.body;
    if (!email || !password) {
      return res.status(400).json({ error: 'Email and password are required' });
    }

    if (typeof email !== 'string' || typeof password !== 'string') {
      return res.status(400).json({ error: 'Email and password must be valid strings' });
    }

    const cleanEmail = email.trim().toLowerCase();

    // H4: Per-account failed-login lockout (defeats multi-IP distributed credential stuffing)
    const lockoutSec = getAccountLockoutRemainingSeconds(cleanEmail);
    if (lockoutSec > 0) {
      res.setHeader('Retry-After', String(lockoutSec));
      const mins = Math.max(1, Math.ceil(lockoutSec / 60));
      return res.status(429).json({
        error: `Too many failed sign-in attempts for this account. Please try again in ${mins} minute${mins === 1 ? '' : 's'}.`,
        retryAfterSeconds: lockoutSec
      });
    }

    // Finding 25: For login, truncate password to 72 bytes (matching bcrypt's historical behavior)
    // so legacy accounts registered with >72-byte passwords prior to the limit can still sign in.
    let passwordToCompare = password;
    if (Buffer.byteLength(password, 'utf8') > 72) {
      passwordToCompare = Buffer.from(password, 'utf8').subarray(0, 72).toString('utf8');
    }

    const result = await executeQuery('SELECT * FROM users WHERE LOWER(email) = $1', [cleanEmail]);
    let user = result.rows[0];

    if (!user && !isProd) {
      const memUser = memoryStore.users.find(u => u.email.toLowerCase() === cleanEmail);
      if (memUser) {
        user = memUser;
      }
    }

    const passwordHash = user ? (user.password_hash || user.passwordHash) : null;

    if (!user || !passwordHash) {
      // Finding 26: Always run bcrypt compare against dummy hash to prevent user enumeration via response timing
      await bcrypt.compare(passwordToCompare, DUMMY_BCRYPT_HASH);
      recordFailedLoginAttempt(cleanEmail);
      if (user && !passwordHash) {
        return res.status(401).json({ error: 'This account was created with Google Sign-In. Please continue with Google.' });
      }
      return res.status(401).json({ error: 'Invalid email or password.' });
    }

    const isMatch = await bcrypt.compare(passwordToCompare, passwordHash);
    if (!isMatch) {
      recordFailedLoginAttempt(cleanEmail);
      return res.status(401).json({ error: 'Invalid email or password.' });
    }

    // Finding 49: Only reveal suspension status after password verification (or dummy comparison)
    // to ensure constant-time response and prevent account suspension enumeration
    if (user.is_disabled) {
      return res.status(403).json({ error: 'This account has been suspended. Please contact support.' });
    }

    clearFailedLoginAttempts(cleanEmail);

    const token = signAuthToken(user.id, user.email, user.token_version ?? user.tokenVersion ?? 1);
    res.json({
      token,
      user: {
        id: user.id,
        email: user.email,
        displayName: user.display_name || user.displayName,
        hasPassword: true
      }
    });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Logout (M2: Server-side JWT revocation — single-device denylist OR global all-devices revocation)
router.post('/logout', authReadRateLimiter, authMiddleware, async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const rawToken = req.rawToken;
    const { allDevices } = req.body || {};

    if (!userId || !rawToken) {
      return res.status(401).json({ error: 'Unauthorized access.' });
    }

    if (allDevices === true) {
      await executeQuery(
        'UPDATE users SET token_version = COALESCE(token_version, 1) + 1 WHERE id = $1',
        [userId]
      );
      if (!isProd) {
        const memUser = memoryStore.users.find(u => u.id === userId);
        if (memUser) memUser.token_version = (memUser.token_version || 1) + 1;
      }
      return res.json({ message: 'Signed out from all devices successfully.' });
    }

    const tokenHash = hashTokenForRevocation(rawToken);
    const expiresAt = req.tokenExp ? new Date(req.tokenExp * 1000) : new Date(Date.now() + 30 * 24 * 60 * 60 * 1000);

    try {
      await executeQuery(
        `INSERT INTO revoked_tokens (token_hash, user_id, expires_at)
         VALUES ($1, $2, $3)
         ON CONFLICT (token_hash) DO NOTHING`,
        [tokenHash, userId, expiresAt]
      );
      // Opportunistically prune already-expired denylist entries
      executeQuery('DELETE FROM revoked_tokens WHERE expires_at < NOW()').catch(() => {});
    } catch (e: any) {
      if (isProd) throw e;
    }

    if (!isProd && memoryStore.revokedTokens) {
      memoryStore.revokedTokens.add(tokenHash);
    }

    res.json({ message: 'Signed out successfully.' });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Get Current User Profile
router.get('/me', authReadRateLimiter, authMiddleware, async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const result = await executeQuery('SELECT id, email, display_name, avatar_url, (password_hash IS NOT NULL) AS has_password FROM users WHERE id = $1', [userId]);
    const user = result.rows[0] || (!isProd ? memoryStore.users.find(u => u.id === userId) : null);

    if (user) {
      res.json({
        user: {
          id: user.id,
          email: user.email,
          displayName: user.display_name || user.displayName,
          avatarUrl: user.avatar_url || user.avatarUrl || null,
          hasPassword: user.has_password !== undefined ? !!user.has_password : !!(user.password_hash || user.passwordHash)
        }
      });
    } else {
      res.status(404).json({ error: 'User profile not found' });
    }
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Change Password (from Settings - Authenticated)
router.post('/change-password', authMiddleware, sensitiveAccountRateLimiter, async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { currentPassword, newPassword } = req.body;

    // Finding 16: Guard against non-strings
    if (currentPassword !== undefined && typeof currentPassword !== 'string') {
      return res.status(400).json({ error: 'Current password must be a string' });
    }

    if (!newPassword || typeof newPassword !== 'string' || newPassword.trim().length < 6) {
      return res.status(400).json({ error: 'New password must be at least 6 characters long' });
    }

    // Finding 19: Enforce max 72 characters and max 72 bytes to prevent bcrypt silent truncation
    if (newPassword.length > 72) {
      return res.status(400).json({ error: 'Password cannot exceed 72 characters' });
    }

    if (Buffer.byteLength(newPassword, 'utf8') > 72) {
      return res.status(400).json({ error: 'Password cannot exceed 72 bytes' });
    }

    const result = await executeQuery('SELECT * FROM users WHERE id = $1', [userId]);
    let user = result.rows[0] || (!isProd ? memoryStore.users.find(u => u.id === userId) : null);

    if (!user) {
      return res.status(404).json({ error: 'User account not found' });
    }

    const existingHash = user.password_hash || user.passwordHash;
    if (existingHash) {
      if (!currentPassword) {
        return res.status(400).json({ error: 'Current password is required to set a new password' });
      }
      const isMatch = await bcrypt.compare(currentPassword, existingHash);
      if (!isMatch) {
        return res.status(400).json({ error: 'Current password is incorrect' });
      }
    }

    const salt = await bcrypt.genSalt(10);
    const newHash = await bcrypt.hash(newPassword, salt);

    // Finding 15: Increment token_version to invalidate all prior sessions
    const updateRes = await executeQuery(
      'UPDATE users SET password_hash = $1, token_version = COALESCE(token_version, 1) + 1 WHERE id = $2 RETURNING token_version',
      [newHash, userId]
    );

    const newTokenVersion = updateRes.rows[0]?.token_version ?? ((user.token_version || 1) + 1);
    if (!isProd) {
      if (user.passwordHash !== undefined) user.passwordHash = newHash;
      user.password_hash = newHash;
      user.token_version = newTokenVersion;
      if (user.tokenVersion !== undefined) user.tokenVersion = newTokenVersion;
    }

    // Issue fresh token with new tokenVersion so current active session remains valid
    const freshToken = signAuthToken(user.id, user.email, newTokenVersion);

    // Send security notification asynchronously
    EmailService.sendPasswordChangedNotice(user.email, user.display_name || user.displayName).catch(err => {
      console.warn('Could not dispatch password change notice:', err);
    });

    res.json({ message: 'Password updated successfully', token: freshToken });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Delete Account (Permanent User & Data Purge - Transactional - M4)
router.delete(['/account', '/me'], authMiddleware, sensitiveAccountRateLimiter, async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    if (!userId) {
      return res.status(401).json({ error: 'Unauthorized access. Authentication token required.' });
    }
    const { password, confirmation } = req.body || {};

    const userResult = await executeQuery('SELECT * FROM users WHERE id = $1', [userId]);
    let user = userResult.rows[0] || (!isProd ? memoryStore.users.find(u => u.id === userId) : null);

    if (!user) {
      return res.status(404).json({ error: 'User account not found' });
    }

    const existingHash = user.password_hash || user.passwordHash;
    if (existingHash) {
      if (!password || typeof password !== 'string') {
        return res.status(400).json({ error: 'Your current password is required to confirm account deletion.' });
      }
      let passwordToCompare = password;
      if (Buffer.byteLength(password, 'utf8') > 72) {
        passwordToCompare = Buffer.from(password, 'utf8').subarray(0, 72).toString('utf8');
      }
      const isMatch = await bcrypt.compare(passwordToCompare, existingHash);
      if (!isMatch) {
        return res.status(400).json({ error: 'Incorrect password. Account deletion denied.' });
      }
    } else {
      const cleanConfirm = typeof confirmation === 'string' ? confirmation.trim().toUpperCase() : '';
      const cleanEmail = typeof confirmation === 'string' ? confirmation.trim().toLowerCase() : '';
      if (cleanConfirm !== 'DELETE' && cleanEmail !== (user.email || '').toLowerCase()) {
        return res.status(400).json({ error: 'Please confirm account deletion by typing "DELETE" or your email address.' });
      }
    }

    // M4: Execute cascading cleanup inside an atomic PostgreSQL transaction
    const dbClient = await pool.connect();
    try {
      await dbClient.query('BEGIN');
      await dbClient.query('DELETE FROM schedule_slots WHERE week_id IN (SELECT id FROM schedule_weeks WHERE user_id = $1)', [userId]);
      await dbClient.query('DELETE FROM todo_items WHERE week_id IN (SELECT id FROM schedule_weeks WHERE user_id = $1)', [userId]);
      await dbClient.query('DELETE FROM schedule_weeks WHERE user_id = $1', [userId]);
      await dbClient.query('DELETE FROM habit_logs WHERE user_id = $1', [userId]);
      await dbClient.query('DELETE FROM user_day_templates WHERE user_id = $1', [userId]);
      await dbClient.query('DELETE FROM user_categories WHERE user_id = $1', [userId]);
      await dbClient.query('DELETE FROM password_reset_tokens WHERE user_id = $1', [userId]);
      await dbClient.query('DELETE FROM revoked_tokens WHERE user_id = $1', [userId]);
      await dbClient.query('DELETE FROM users WHERE id = $1', [userId]);
      await dbClient.query('COMMIT');
    } catch (txErr) {
      await dbClient.query('ROLLBACK').catch(() => {});
      throw txErr;
    } finally {
      dbClient.release();
    }

    // Memory Store cleanup (dev fallback only - H2)
    if (!isProd && memoryStore) {
      memoryStore.users = memoryStore.users.filter(u => u.id !== userId);
      Object.keys(memoryStore.scheduleWeeks).forEach(k => {
        if (k === userId || k.startsWith(`${userId}_`)) {
          delete memoryStore.scheduleWeeks[k];
        }
      });
      delete memoryStore.habitLogs[userId];
      delete memoryStore.todos[userId];
      delete memoryStore.dayTemplates[userId];
      delete memoryStore.categories[userId];
      if (memoryStore.passwordResetTokens) {
        memoryStore.passwordResetTokens = memoryStore.passwordResetTokens.filter(t => t.userId !== userId);
      }
    }

    res.json({
      message: 'Your account and all associated data have been permanently deleted.'
    });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Forgot Password (Public - Protected by IP rate limit, per-email burst/daily cap, & Brevo circuit breaker - C1)
router.post('/forgot-password', forgotPasswordRateLimiter, async (req, res) => {
  const startTime = Date.now();
  try {
    const { email } = req.body;
    if (!email || typeof email !== 'string') {
      return res.status(400).json({ error: 'Valid email address is required' });
    }

    const cleanEmail = email.trim().toLowerCase();
    if (cleanEmail.length > 255 || !EMAIL_REGEX.test(cleanEmail)) {
      return res.status(400).json({ error: 'Valid email address is required' });
    }

    const genericSuccess = {
      message: 'If an account exists for this email address, a password reset link has been dispatched. Please check your inbox.'
    };

    // Finding 20: In production, surface failure if email delivery service is unconfigured
    if (isProd && !EmailService.isConfigured()) {
      return res.status(503).json({ error: 'Email delivery service is currently unavailable. Please try again later.' });
    }

    const userResult = await executeQuery('SELECT id, email, display_name, is_disabled FROM users WHERE LOWER(email) = $1', [cleanEmail]);
    let user = userResult.rows[0];

    if (!user && !isProd) {
      const memUser = memoryStore.users.find(u => u.email.toLowerCase() === cleanEmail);
      if (memUser) user = memUser;
    }

    let shouldSuppressSend = !user || Boolean(user.is_disabled);

    // C1: Per-email sliding-window burst cap (max 2 / 15 min) & daily cap (max 5 / 24h)
    // Silently suppresses email dispatch while preserving exact 200 OK generic response (Finding 17 anti-enumeration)
    if (!shouldSuppressSend && user) {
      try {
        const capRes = await executeQuery(
          `SELECT
             COUNT(*) FILTER (WHERE created_at > NOW() - INTERVAL '15 minutes')::int AS recent_15m,
             COUNT(*) FILTER (WHERE created_at > NOW() - INTERVAL '24 hours')::int AS recent_24h
           FROM password_reset_tokens
           WHERE user_id = $1`,
          [user.id]
        );
        const recent15m = capRes.rows[0]?.recent_15m ?? 0;
        const recent24h = capRes.rows[0]?.recent_24h ?? 0;
        if (recent15m >= RESET_BURST_MAX_15M || recent24h >= RESET_DAILY_MAX_24H) {
          shouldSuppressSend = true;
          console.warn(`🛡️ [Auth] Per-email reset cap reached for user ${user.id} (15m=${recent15m}, 24h=${recent24h}); suppressing email.`);
        }
      } catch (capErr: any) {
        console.warn('Could not evaluate per-email reset cap:', capErr.message);
      }
    }

    if (shouldSuppressSend) {
      // Finding 17: Timing mitigation for non-existent, disabled, or per-email-throttled accounts
      const dummyToken = crypto.randomBytes(32).toString('hex');
      crypto.createHash('sha256').update(dummyToken).digest('hex');
      try {
        await executeQuery('SELECT id FROM users WHERE id = $1', ['00000000-0000-0000-0000-000000000000']);
      } catch {}
    } else {
      // L1: Opportunistically prune old used/expired reset tokens (>24h old)
      executeQuery(
        `DELETE FROM password_reset_tokens
         WHERE (used = TRUE OR expires_at < NOW()) AND created_at < NOW() - INTERVAL '24 hours'`
      ).catch(() => {});

      // Generate secure 32-byte hex token and store its SHA-256 hash
      const rawToken = crypto.randomBytes(32).toString('hex');
      const tokenHash = crypto.createHash('sha256').update(rawToken).digest('hex');
      const expiresAt = new Date(Date.now() + 60 * 60 * 1000); // 1 hour expiration

      // Invalidate any previous unused tokens for this user
      await executeQuery('UPDATE password_reset_tokens SET used = TRUE WHERE user_id = $1 AND used = FALSE', [user.id]);

      // Insert new reset token
      await executeQuery(
        'INSERT INTO password_reset_tokens (user_id, token_hash, expires_at) VALUES ($1, $2, $3)',
        [user.id, tokenHash, expiresAt]
      );

      if (!isProd && memoryStore.passwordResetTokens) {
        memoryStore.passwordResetTokens.push({
          userId: user.id,
          email: cleanEmail,
          tokenHash,
          expiresAt,
          used: false
        });
      }

      // Finding 14: Never pass client Origin/Referer headers
      // In dev/test, await email send so QA mailbox reader can capture link from log
      const sendPromise = EmailService.sendPasswordResetEmail(cleanEmail, user.display_name || user.displayName || 'User', rawToken);
      if (!isProd) {
        await sendPromise;
      } else {
        sendPromise.catch(err => {
          console.error('Failed to dispatch password reset email:', err);
        });
      }
    }

    // Finding 17: Pad response time to eliminate timing side-channel differences
    const MIN_RESPONSE_TIME_MS = 100;
    const elapsed = Date.now() - startTime;
    if (elapsed < MIN_RESPONSE_TIME_MS) {
      await new Promise(resolve => setTimeout(resolve, MIN_RESPONSE_TIME_MS - elapsed));
    }

    res.json(genericSuccess);
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Reset Password (Public - Verifies token & updates password)
router.post('/reset-password', resetPasswordRateLimiter, async (req, res) => {
  try {
    const { email, token, newPassword } = req.body;

    // Finding 16: Guard against non-strings
    if (!email || !token || !newPassword) {
      return res.status(400).json({ error: 'Email, reset token, and new password are required' });
    }

    if (typeof email !== 'string' || typeof token !== 'string' || typeof newPassword !== 'string') {
      return res.status(400).json({ error: 'Email, token, and new password must be valid strings' });
    }

    // Finding 19: Enforce min 6 characters and max 72 characters & bytes
    if (newPassword.trim().length < 6) {
      return res.status(400).json({ error: 'Password must be at least 6 characters long' });
    }

    if (newPassword.length > 72) {
      return res.status(400).json({ error: 'Password cannot exceed 72 characters' });
    }

    if (Buffer.byteLength(newPassword, 'utf8') > 72) {
      return res.status(400).json({ error: 'Password cannot exceed 72 bytes' });
    }

    const cleanEmail = email.trim().toLowerCase();
    const tokenHash = crypto.createHash('sha256').update(token.trim()).digest('hex');

    const result = await executeQuery(`
      SELECT prt.id as token_id, prt.expires_at, prt.used, u.id as user_id, u.email, u.display_name, u.is_disabled
      FROM password_reset_tokens prt
      JOIN users u ON u.id = prt.user_id
      WHERE LOWER(u.email) = $1 AND prt.token_hash = $2
      ORDER BY prt.created_at DESC
      LIMIT 1
    `, [cleanEmail, tokenHash]);

    let record = result.rows[0];

    if (!record && !isProd && memoryStore.passwordResetTokens) {
      const memToken = memoryStore.passwordResetTokens.find(
        t => t.email.toLowerCase() === cleanEmail && t.tokenHash === tokenHash
      );
      if (memToken) {
        const memUser = memoryStore.users.find(u => u.id === memToken.userId);
        if (memUser) {
          record = {
            token_id: 'mem_tok',
            expires_at: memToken.expiresAt,
            used: memToken.used,
            user_id: memUser.id,
            email: memUser.email,
            display_name: memUser.displayName,
            is_disabled: memUser.is_disabled ?? false
          };
        }
      }
    }

    if (!record || record.used) {
      return res.status(400).json({ error: 'This password reset link is invalid or has already been used. Please request a new one.' });
    }

    if (record.is_disabled) {
      return res.status(403).json({ error: 'This account has been suspended. Please contact support.' });
    }

    if (new Date(record.expires_at).getTime() < Date.now()) {
      return res.status(400).json({ error: 'This password reset link has expired. Password reset links are valid for 1 hour.' });
    }

    // Finding 28: Atomically consume the token BEFORE doing the slow bcrypt hashing (~60-100ms)
    if (record.token_id !== 'mem_tok') {
      const consumeResult = await executeQuery(
        'UPDATE password_reset_tokens SET used = TRUE WHERE id = $1 AND used = FALSE AND expires_at > NOW() RETURNING id',
        [record.token_id]
      );
      if (!consumeResult.rows || consumeResult.rows.length === 0) {
        return res.status(400).json({ error: 'This password reset link is invalid or has already been used. Please request a new one.' });
      }
    } else if (!isProd && memoryStore.passwordResetTokens) {
      const memToken = memoryStore.passwordResetTokens.find(
        t => t.email.toLowerCase() === cleanEmail && t.tokenHash === tokenHash
      );
      if (!memToken || memToken.used) {
        return res.status(400).json({ error: 'This password reset link is invalid or has already been used. Please request a new one.' });
      }
      memToken.used = true;
    }

    const salt = await bcrypt.genSalt(10);
    const passwordHash = await bcrypt.hash(newPassword, salt);

    // Finding 15 + C3: Increment token_version to invalidate prior/stolen sessions and mark email_verified = true (user proved inbox ownership)
    await executeQuery(
      'UPDATE users SET password_hash = $1, token_version = COALESCE(token_version, 1) + 1, email_verified = true WHERE id = $2',
      [passwordHash, record.user_id]
    );

    clearFailedLoginAttempts(cleanEmail);

    if (!isProd) {
      const memUser = memoryStore.users.find(u => u.id === record.user_id);
      if (memUser) {
        memUser.passwordHash = passwordHash;
        memUser.password_hash = passwordHash;
        memUser.token_version = (memUser.token_version || 1) + 1;
        memUser.email_verified = true;
      }
    }

    // Send security notification
    EmailService.sendPasswordChangedNotice(cleanEmail, record.display_name || 'User').catch(err => {
      console.warn('Could not dispatch password change notice after reset:', err);
    });

    res.json({ message: 'Password has been reset successfully. You can now sign in with your new password.' });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

export default router;
