/**
 * DayFlow Express Server Entry Point
 */
import express, { Request, Response, NextFunction } from 'express';
import cors from 'cors';
import helmet from 'helmet';
import dotenv from 'dotenv';
dotenv.config();
import swaggerUi from 'swagger-ui-express';

import authRoutes from './routes/authRoutes.js';
import scheduleRoutes from './routes/scheduleRoutes.js';
import habitRoutes from './routes/habitRoutes.js';
import todoRoutes from './routes/todoRoutes.js';
import templateRoutes from './routes/templateRoutes.js';
import categoryRoutes from './routes/categoryRoutes.js';
import { generalApiRateLimiter } from './middleware/rateLimiter.js';
import { openApiDocument } from './swagger.js';
import { pool } from './db/db.js';

const app = express();
const PORT = parseInt(process.env.PORT || '5000', 10);
const HOST = process.env.HOST || (process.env.NODE_ENV === 'production' ? '127.0.0.1' : '0.0.0.0');
const isProd = process.env.NODE_ENV === 'production';

// Finding 14: Require APP_URL in production (fail fast)
if (isProd && !process.env.APP_URL) {
  throw new Error('FATAL: APP_URL environment variable must be set in production!');
}

// Parse allowed origins; default to strict check in production, reflect origin in dev
const ALLOWED_ORIGINS: any = process.env.ALLOWED_ORIGINS
  ? process.env.ALLOWED_ORIGINS.split(',').map(o => o.trim())
  : (isProd ? [] : true);

// Trust reverse proxy (e.g. Nginx, Cloudflare, container gateway) for correct client IP & protocol
app.set('trust proxy', 1);

// HTTP Security Headers via Helmet (H3: strict scriptSrc without unsafe-inline)
app.use(helmet({
  contentSecurityPolicy: {
    directives: {
      defaultSrc: ["'self'"],
      scriptSrc: ["'self'", "https://accounts.google.com"],
      connectSrc: ["'self'", "https://accounts.google.com"],
      frameSrc: ["'self'", "https://accounts.google.com"],
      styleSrc: ["'self'", "'unsafe-inline'", "https://fonts.googleapis.com"],
      fontSrc: ["'self'", "https://fonts.gstatic.com"],
      imgSrc: ["'self'", "data:", "https:"],
      objectSrc: ["'none'"],
      baseUri: ["'self'"],
      frameAncestors: ["'self'"]
    }
  },
  crossOriginEmbedderPolicy: false, // Required for Google Identity Services
  hsts: isProd ? { maxAge: 31536000, includeSubDomains: true } : false
}));

// CORS Configuration
app.use(cors({
  origin: ALLOWED_ORIGINS.length === 0 && isProd ? false : ALLOWED_ORIGINS,
  credentials: true
}));

// Request Body Parser with payload limit
app.use(express.json({ limit: '200kb' }));

export const APP_VERSION = '2.10.0';

// Interactive Swagger UI API Documentation at /docs and /api-docs (disabled in production - Finding 39)
if (!isProd) {
  app.use(['/docs', '/api-docs'], swaggerUi.serve, swaggerUi.setup(openApiDocument));
} else {
  app.use(['/docs', '/api-docs'], (_req, res) => {
    res.status(404).json({ error: 'Interactive API documentation is disabled in production.' });
  });
}

// API Base Info Endpoint
app.get(['/', '/api'], (req, res) => {
  const protocol = (req.headers['x-forwarded-proto'] as string) || req.protocol;
  const host = req.get('host');
  const baseUrl = `${protocol}://${host}`;

  res.json({
    name: 'DayFlow REST API Server',
    version: APP_VERSION,
    status: 'online',
    ...(isProd ? {} : { interactiveDocs: `${baseUrl}/docs` }),
    healthCheck: `${baseUrl}/api/health`,
    endpoints: {
      auth: '/api/auth (POST /register, POST /login, POST /google, GET /me)',
      schedule: '/api/schedule (GET /week/:weekStart, POST /slot, DELETE /slot)',
      habits: '/api/habits (GET /week/:weekStart, POST /log, DELETE /:id)',
      todos: '/api/todos (GET /week/:weekStart, POST /todo, PATCH /:id, DELETE /:id, POST /notes)',
      templates: '/api/templates (GET /, POST /, PUT /:id, DELETE /:id)',
      categories: '/api/categories (GET /, POST /, PUT /:id, DELETE /:id)',
      health: '/api/health'
    }
  });
});

// API Routes (auth routes apply dedicated per-endpoint rate limiters internally; data routes apply general read/write limiters)
app.use('/api/auth', authRoutes);
app.use('/api/schedule', generalApiRateLimiter, scheduleRoutes);
app.use('/api/habits', generalApiRateLimiter, habitRoutes);
app.use('/api/todos', generalApiRateLimiter, todoRoutes);
app.use('/api/templates', generalApiRateLimiter, templateRoutes);
app.use('/api/categories', generalApiRateLimiter, categoryRoutes);

// Health & Database Readiness Check Endpoint (Finding 37 + M3 short-TTL DB probe cache to prevent unauthenticated DB floods)
let healthCache: { ok: boolean; checkedAt: number; error?: string } | null = null;
const HEALTH_CACHE_TTL_MS = 3000;

app.get('/api/health', async (_req, res) => {
  const now = Date.now();
  if (healthCache && (now - healthCache.checkedAt) < HEALTH_CACHE_TTL_MS) {
    if (healthCache.ok) {
      return res.json({
        status: 'online',
        database: 'connected',
        service: 'DayFlow API Server',
        version: APP_VERSION,
        timestamp: new Date()
      });
    }
    return res.status(503).json({
      status: 'degraded',
      database: 'disconnected',
      service: 'DayFlow API Server',
      version: APP_VERSION,
      error: isProd ? 'Database connection unavailable' : healthCache.error,
      timestamp: new Date()
    });
  }

  try {
    await pool.query('SELECT 1');
    healthCache = { ok: true, checkedAt: now };
    res.json({
      status: 'online',
      database: 'connected',
      service: 'DayFlow API Server',
      version: APP_VERSION,
      timestamp: new Date()
    });
  } catch (err: any) {
    healthCache = { ok: false, checkedAt: now, error: err.message };
    console.error('Database Health Check Failed:', err.message);
    res.status(503).json({
      status: 'degraded',
      database: 'disconnected',
      service: 'DayFlow API Server',
      version: APP_VERSION,
      error: isProd ? 'Database connection unavailable' : err.message,
      timestamp: new Date()
    });
  }
});

// Fallback 404 for unhandled API routes
app.use('/api', (req, res) => {
  res.status(404).json({ error: `API route not found: ${req.method} ${req.originalUrl}` });
});

// Global Error Handling Middleware
app.use((err: any, _req: Request, res: Response, _next: NextFunction) => {
  if (err && (err.status === 413 || err.type === 'entity.too.large')) {
    return res.status(413).json({
      error: 'Request payload is too large (maximum 200 KB per request; notes are limited to 50,000 chars per sheet / 150 KB per week).'
    });
  }
  console.error('Unhandled Server Error:', err);
  res.status(err.status || 500).json({
    error: isProd ? 'Internal server error' : (err.message || 'Unknown server error')
  });
});

// Start Express Listener
const server = app.listen(PORT, HOST, () => {
  console.log(`🚀 DayFlow Express REST API running on http://localhost:${PORT}`);
  if (!isProd) {
    console.log(`📚 Interactive Swagger API Documentation available at http://localhost:${PORT}/docs`);
  }
});

// Graceful Shutdown on SIGTERM / SIGINT
let isShuttingDown = false;
async function gracefulShutdown(signal: string) {
  if (isShuttingDown) return;
  isShuttingDown = true;
  console.log(`\n🛑 Received ${signal}. Initiating graceful shutdown...`);

  server.close(async () => {
    console.log('🔒 Closed incoming HTTP connections.');
    try {
      await pool.end();
      console.log('💾 PostgreSQL connection pool drained.');
      process.exit(0);
    } catch (dbErr: any) {
      console.error('Error draining PostgreSQL pool:', dbErr.message);
      process.exit(1);
    }
  });

  setTimeout(() => {
    console.error('⚠️ Forceful shutdown timeout exceeded. Exiting.');
    process.exit(1);
  }, 10000).unref();
}

process.on('SIGTERM', () => gracefulShutdown('SIGTERM'));
process.on('SIGINT', () => gracefulShutdown('SIGINT'));

