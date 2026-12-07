/**
 * Route-Specific Rate Limiter & Per-Account Login Lockout Middleware
 * - Bounded in-memory Maps (prevents memory exhaustion under IP floods)
 * - Emits standard Retry-After and X-RateLimit-* headers
 * - Separate strict buckets for forgot-password, register, login, password changes, and general API traffic
 */
import { Request, Response, NextFunction } from 'express';
import { AuthenticatedRequest } from './authMiddleware.js';

const MAX_TRACKED_KEYS = 10000;

interface RateRecord {
  count: number;
  resetTime: number;
}

interface RateLimiterOptions {
  windowMs: number;
  maxProd: number;
  maxDev: number;
  message: string;
  keyGenerator?: (req: Request) => string;
  /** Optional env var override for maxProd */
  envMaxKey?: string;
}

function getClientIp(req: Request): string {
  return req.ip || req.socket.remoteAddress || 'unknown_ip';
}

function isLocalhostIp(ip: string): boolean {
  return ip === '127.0.0.1' || ip === '::1' || ip === '::ffff:127.0.0.1' || ip === 'localhost';
}

function pruneMapIfNeeded(store: Map<string, RateRecord>, now: number) {
  if (store.size >= MAX_TRACKED_KEYS) {
    for (const [k, v] of store.entries()) {
      if (now > v.resetTime) {
        store.delete(k);
      }
    }
    // If still above cap after removing expired entries, evict oldest entries (FIFO)
    while (store.size >= MAX_TRACKED_KEYS) {
      const oldestKey = store.keys().next().value;
      if (oldestKey === undefined) break;
      store.delete(oldestKey);
    }
  }
}

export function createRateLimiter(options: RateLimiterOptions) {
  const store = new Map<string, RateRecord>();
  let lastPrune = Date.now();

  return function rateLimitMiddleware(req: Request, res: Response, next: NextFunction) {
    const now = Date.now();
    const isProd = process.env.NODE_ENV === 'production';
    const ip = getClientIp(req);
    const key = options.keyGenerator ? options.keyGenerator(req) : ip;

    const envOverride = options.envMaxKey ? parseInt(process.env[options.envMaxKey] || '', 10) : NaN;
    let maxAttempts: number;
    if (!isNaN(envOverride) && envOverride > 0) {
      maxAttempts = envOverride;
    } else if (isProd) {
      maxAttempts = options.maxProd;
    } else {
      maxAttempts = isLocalhostIp(ip) ? Math.max(options.maxDev, 500) : options.maxDev;
    }

    // Periodic prune every 5 minutes
    if (now - lastPrune > 5 * 60 * 1000) {
      lastPrune = now;
      for (const [k, v] of store.entries()) {
        if (now > v.resetTime) store.delete(k);
      }
    }

    let record = store.get(key);
    if (!record || now > record.resetTime) {
      pruneMapIfNeeded(store, now);
      record = { count: 1, resetTime: now + options.windowMs };
      store.set(key, record);
      res.setHeader('X-RateLimit-Limit', String(maxAttempts));
      res.setHeader('X-RateLimit-Remaining', String(Math.max(0, maxAttempts - 1)));
      return next();
    }

    record.count += 1;
    const remaining = Math.max(0, maxAttempts - record.count);
    res.setHeader('X-RateLimit-Limit', String(maxAttempts));
    res.setHeader('X-RateLimit-Remaining', String(remaining));

    if (record.count > maxAttempts) {
      const retryAfterSec = Math.max(1, Math.ceil((record.resetTime - now) / 1000));
      res.setHeader('Retry-After', String(retryAfterSec));
      return res.status(429).json({
        error: options.message,
        retryAfterSeconds: retryAfterSec
      });
    }

    return next();
  };
}

// ============================================================================
// Route-Specific Auth Rate Limiters (C1, H4, M5)
// ============================================================================

/** Login & Google Sign-In: 25 attempts / 15 min per IP in prod */
export const loginRateLimiter = createRateLimiter({
  windowMs: 15 * 60 * 1000,
  maxProd: 25,
  maxDev: 200,
  envMaxKey: 'RATE_LIMIT_LOGIN_MAX',
  message: 'Too many sign-in attempts. Please try again after 15 minutes.'
});

/** Registration: strict 5 accounts / hour per IP in prod (prevents bot signups & email harvesting) */
export const registerRateLimiter = createRateLimiter({
  windowMs: 60 * 60 * 1000,
  maxProd: 5,
  maxDev: 200,
  envMaxKey: 'RATE_LIMIT_REGISTER_MAX',
  message: 'Too many account registration attempts from this IP. Please try again later.'
});

/** Forgot Password: strict 5 requests / 15 min per IP in prod (anti-email-bombing layer 1) */
export const forgotPasswordRateLimiter = createRateLimiter({
  windowMs: 15 * 60 * 1000,
  maxProd: 5,
  maxDev: 50,
  envMaxKey: 'RATE_LIMIT_FORGOT_PWD_MAX',
  message: 'Too many password reset requests. Please wait 15 minutes before trying again.'
});

/** Reset Password submission: 15 attempts / 15 min per IP in prod */
export const resetPasswordRateLimiter = createRateLimiter({
  windowMs: 15 * 60 * 1000,
  maxProd: 15,
  maxDev: 100,
  envMaxKey: 'RATE_LIMIT_RESET_PWD_MAX',
  message: 'Too many password reset attempts. Please try again after 15 minutes.'
});

/** Password change / account deletion: 5 attempts / hour per userId (or IP) in prod */
export const sensitiveAccountRateLimiter = createRateLimiter({
  windowMs: 60 * 60 * 1000,
  maxProd: 5,
  maxDev: 100,
  envMaxKey: 'RATE_LIMIT_SENSITIVE_ACCOUNT_MAX',
  keyGenerator: (req: Request) => {
    const authReq = req as AuthenticatedRequest;
    return authReq.userId ? `usr:${authReq.userId}` : `ip:${getClientIp(req)}`;
  },
  message: 'Too many sensitive account requests. Please wait before trying again.'
});

/** Lightweight auth read routes (/config, /me, /logout): 60 req / min per IP */
export const authReadRateLimiter = createRateLimiter({
  windowMs: 60 * 1000,
  maxProd: 60,
  maxDev: 300,
  message: 'Too many requests. Please slow down.'
});

// ============================================================================
// General Authenticated API Rate Limiters (H1)
// ============================================================================

/** Data Read Limiter (GET /schedule, /habits, /todos, /templates, /categories): 180 req/min per user/IP */
export const apiReadRateLimiter = createRateLimiter({
  windowMs: 60 * 1000,
  maxProd: 180,
  maxDev: 600,
  keyGenerator: (req: Request) => {
    const authReq = req as AuthenticatedRequest;
    return authReq.userId ? `r_usr:${authReq.userId}` : `r_ip:${getClientIp(req)}`;
  },
  message: 'Too many read requests. Please wait a moment and try again.'
});

/** Data Write Limiter (POST/PUT/PATCH/DELETE): 90 req/min per user/IP */
export const apiWriteRateLimiter = createRateLimiter({
  windowMs: 60 * 1000,
  maxProd: 90,
  maxDev: 400,
  keyGenerator: (req: Request) => {
    const authReq = req as AuthenticatedRequest;
    return authReq.userId ? `w_usr:${authReq.userId}` : `w_ip:${getClientIp(req)}`;
  },
  message: 'Too many write requests. Please slow down and try again shortly.'
});

/** Combined middleware applying read/write limiters by HTTP method */
export function generalApiRateLimiter(req: Request, res: Response, next: NextFunction) {
  if (req.method === 'GET' || req.method === 'HEAD' || req.method === 'OPTIONS') {
    return apiReadRateLimiter(req, res, next);
  }
  return apiWriteRateLimiter(req, res, next);
}

/** Backwards-compatible alias */
export const authRateLimiter = createRateLimiter({
  windowMs: 15 * 60 * 1000,
  maxProd: 50,
  maxDev: 500,
  message: 'Too many authentication attempts. Please try again after 15 minutes.'
});

// ============================================================================
// Per-Account Failed-Login Lockout (Defeats Multi-IP Credential Stuffing - H4)
// ============================================================================

const failedLoginStore = new Map<string, { count: number; resetTime: number; lockedUntil: number }>();
const LOGIN_LOCKOUT_WINDOW_MS = 15 * 60 * 1000;
const LOGIN_LOCKOUT_DURATION_MS = 15 * 60 * 1000;

function getLoginLockoutThreshold(): number {
  const envVal = parseInt(process.env.LOGIN_LOCKOUT_MAX_ATTEMPTS || '', 10);
  if (!isNaN(envVal) && envVal > 0) return envVal;
  // 15 failed attempts in 15 min: defeats brute force while staying safely above QA's 12-pair timing suite
  return 15;
}

export function getAccountLockoutRemainingSeconds(email: string): number {
  const key = email.trim().toLowerCase();
  const rec = failedLoginStore.get(key);
  if (!rec) return 0;
  const now = Date.now();
  if (rec.lockedUntil > now) {
    return Math.ceil((rec.lockedUntil - now) / 1000);
  }
  if (now > rec.resetTime) {
    failedLoginStore.delete(key);
  }
  return 0;
}

export function recordFailedLoginAttempt(email: string): void {
  const key = email.trim().toLowerCase();
  const now = Date.now();
  const maxFailures = getLoginLockoutThreshold();

  if (failedLoginStore.size >= MAX_TRACKED_KEYS) {
    for (const [k, v] of failedLoginStore.entries()) {
      if (now > v.resetTime && now > v.lockedUntil) failedLoginStore.delete(k);
    }
    while (failedLoginStore.size >= MAX_TRACKED_KEYS) {
      const oldest = failedLoginStore.keys().next().value;
      if (oldest === undefined) break;
      failedLoginStore.delete(oldest);
    }
  }

  let rec = failedLoginStore.get(key);
  if (!rec || now > rec.resetTime) {
    rec = { count: 1, resetTime: now + LOGIN_LOCKOUT_WINDOW_MS, lockedUntil: 0 };
    failedLoginStore.set(key, rec);
    return;
  }

  rec.count += 1;
  if (rec.count >= maxFailures) {
    rec.lockedUntil = now + LOGIN_LOCKOUT_DURATION_MS;
  }
}

export function clearFailedLoginAttempts(email: string): void {
  failedLoginStore.delete(email.trim().toLowerCase());
}
