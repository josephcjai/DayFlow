import { Request, Response, NextFunction } from 'express';
import jwt from 'jsonwebtoken';
import { executeQuery, memoryStore } from '../db/db.js';
import { JWT_SECRET, hashTokenForRevocation } from '../utils/jwtConfig.js';

const isProd = process.env.NODE_ENV === 'production';

export interface AuthenticatedRequest extends Request {
  userId?: string;
  userEmail?: string;
  tokenVersion?: number;
  rawToken?: string;
  tokenExp?: number;
}

export async function authMiddleware(req: AuthenticatedRequest, res: Response, next: NextFunction) {
  const authHeader = req.headers.authorization;

  if (authHeader && authHeader.startsWith('Bearer ')) {
    const token = authHeader.split(' ')[1];
    try {
      const decoded = jwt.verify(token, JWT_SECRET) as { userId: string; email: string; tokenVersion?: number; exp?: number };

      // Finding 15 & 24: Invalidate sessions when token_version has been bumped (password changed/reset)
      // Fail-closed: Never accept tokens if DB errors out or if userId is malformed
      if (typeof decoded.userId !== 'string' || !decoded.userId) {
        return res.status(401).json({ error: 'Session expired or invalid token. Please sign in again.' });
      }

      const tokenHash = hashTokenForRevocation(token);
      if (!isProd && memoryStore.revokedTokens && memoryStore.revokedTokens.has(tokenHash)) {
        return res.status(401).json({ error: 'Session expired or invalidated. Please sign in again.' });
      }

      let currentTokenVersion: number | null = null;
      const isUuid = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(decoded.userId);

      if (!isUuid) {
        if (!isProd) {
          const memUser = memoryStore.users.find(u => u.id === decoded.userId);
          if (memUser) {
            if (memUser.is_disabled) {
              return res.status(403).json({ error: 'This account has been suspended. Please contact support.' });
            }
            currentTokenVersion = memUser.token_version ?? 1;
          } else {
            return res.status(401).json({ error: 'Unauthorized access. Invalid user identifier.' });
          }
        } else {
          return res.status(401).json({ error: 'Unauthorized access. Invalid user identifier.' });
        }
      } else {
        try {
          const [userResult, revokedResult] = await Promise.all([
            executeQuery('SELECT token_version, is_disabled FROM users WHERE id = $1', [decoded.userId]),
            executeQuery('SELECT 1 FROM revoked_tokens WHERE token_hash = $1 AND expires_at > NOW() LIMIT 1', [tokenHash])
          ]);

          if (revokedResult.rows.length > 0) {
            return res.status(401).json({ error: 'Session expired or invalidated. Please sign in again.' });
          }

          if (userResult.rows.length > 0) {
            if (userResult.rows[0].is_disabled) {
              return res.status(403).json({ error: 'This account has been suspended. Please contact support.' });
            }
            currentTokenVersion = userResult.rows[0].token_version ?? 1;
          } else if (!isProd) {
            const memUser = memoryStore.users.find(u => u.id === decoded.userId);
            if (memUser) {
              if (memUser.is_disabled) {
                return res.status(403).json({ error: 'This account has been suspended. Please contact support.' });
              }
              currentTokenVersion = memUser.token_version ?? 1;
            } else {
              return res.status(401).json({ error: 'Unauthorized access. User no longer exists.' });
            }
          } else {
            return res.status(401).json({ error: 'Unauthorized access. User no longer exists.' });
          }
        } catch (dbErr: any) {
          if (!isProd) {
            const memUser = memoryStore.users.find(u => u.id === decoded.userId);
            if (memUser) {
              if (memUser.is_disabled) {
                return res.status(403).json({ error: 'This account has been suspended. Please contact support.' });
              }
              currentTokenVersion = memUser.token_version ?? 1;
            } else {
              console.error('❌ [authMiddleware] Database error during session version check:', dbErr.message);
              return res.status(503).json({ error: 'Database service is temporarily unavailable. Please try again later.' });
            }
          } else {
            // Fail closed! If DB lookup fails, return 503 instead of falling open
            console.error('❌ [authMiddleware] Database error during session version check:', dbErr.message);
            return res.status(503).json({ error: 'Database service is temporarily unavailable. Please try again later.' });
          }
        }
      }

      if (currentTokenVersion === null) {
        return res.status(401).json({ error: 'Unauthorized access. User session could not be verified.' });
      }

      const decodedTokenVersion = decoded.tokenVersion ?? 1;
      if (decodedTokenVersion !== currentTokenVersion) {
        return res.status(401).json({ error: 'Session expired or invalidated. Please sign in again.' });
      }

      req.userId = decoded.userId;
      req.userEmail = decoded.email;
      req.tokenVersion = decodedTokenVersion;
      req.rawToken = token;
      req.tokenExp = decoded.exp;
      return next();
    } catch (err) {
      return res.status(401).json({ error: 'Session expired or invalid token. Please sign in again.' });
    }
  }

  return res.status(401).json({ error: 'Unauthorized access. Authentication token required.' });
}
