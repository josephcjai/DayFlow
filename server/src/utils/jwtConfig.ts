/**
 * Shared JWT Configuration
 * Enforces mandatory JWT_SECRET in production and generates an ephemeral runtime
 * secret in non-production environments if unset (no hardcoded credentials).
 */
import crypto from 'crypto';

const isProd = process.env.NODE_ENV === 'production';

if (isProd && !process.env.JWT_SECRET) {
  throw new Error('FATAL: JWT_SECRET environment variable must be set in production!');
}

const EPHEMERAL_DEV_SECRET = crypto.randomBytes(32).toString('hex');

export const JWT_SECRET: string = process.env.JWT_SECRET || EPHEMERAL_DEV_SECRET;

export function hashTokenForRevocation(token: string): string {
  return crypto.createHash('sha256').update(token).digest('hex');
}
