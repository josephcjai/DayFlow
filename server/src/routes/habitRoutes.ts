/**
 * Habit Ledger Routes
 * Secured with authMiddleware and strict per-user SQL isolation
 */
import { Router } from 'express';
import { memoryStore, executeQuery } from '../db/db.js';
import { authMiddleware, AuthenticatedRequest } from '../middleware/authMiddleware.js';
import { isValidDateRange } from '../utils/dateValidation.js';
import { isValidUuid } from '../utils/uuidValidation.js';
import { sendError } from '../utils/errorHandler.js';

const router = Router();
const isProd = process.env.NODE_ENV === 'production';
const MAX_HABITS_PER_WEEK = parseInt(process.env.MAX_HABITS_PER_WEEK || '500', 10);

// Enforce authMiddleware on all habit routes
router.use(authMiddleware);

// GET Habits for Week
router.get('/week/:weekStart', async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { weekStart } = req.params;

    if (!isValidDateRange(weekStart)) {
      return res.status(400).json({ error: 'Invalid date: weekStart must be between 1800-01-01 and 2200-12-31' });
    }

    let habits: any[] = [];
    try {
      const resPg = await executeQuery(
        'SELECT id, habit_name as name, pts, log_time as time, notes FROM habit_logs WHERE user_id = $1 AND week_start = $2::date ORDER BY created_at ASC',
        [userId, weekStart]
      );
      habits = resPg.rows;
    } catch (e: any) {
      if (process.env.NODE_ENV === 'production') throw e;
      if (memoryStore.scheduleWeeks[`${userId}_${weekStart}`]) {
        habits = memoryStore.scheduleWeeks[`${userId}_${weekStart}`].habits || [];
      }
    }

    res.json({ weekStart, habits });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Log Habit Entry
router.post('/log', async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { weekStart, name, pts, notes, logTime } = req.body;

    if (!isValidDateRange(weekStart)) {
      return res.status(400).json({ error: 'Invalid date: weekStart must be between 1800-01-01 and 2200-12-31' });
    }

    if (!name || typeof name !== 'string' || !name.trim()) {
      return res.status(400).json({ error: 'Habit name is required' });
    }
    const cleanName = name.trim().slice(0, 255);
    const cleanNotes = typeof notes === 'string' ? notes.slice(0, 1000) : '';
    const parsedPts = (pts !== undefined && !isNaN(parseInt(pts, 10))) ? Math.min(10000, Math.max(-1000, parseInt(pts, 10))) : 5;

    if (logTime && typeof logTime === 'string' && /^\d{4}-\d{2}-\d{2}/.test(logTime)) {
      const logDate = logTime.slice(0, 10);
      if (!isValidDateRange(logDate)) {
        return res.status(400).json({ error: 'Invalid log date: must be between 1800-01-01 and 2200-12-31' });
      }
    }

    const now = new Date();
    const rawTimeStr = (typeof logTime === 'string' && logTime.trim())
      ? logTime.trim()
      : `${weekStart} ${now.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}`;
    const timeStr = rawTimeStr.slice(0, 20);

    const newLog: any = {
      id: Date.now(),
      name: cleanName,
      pts: parsedPts,
      time: timeStr,
      notes: cleanNotes
    };

    try {
      const countRes = await executeQuery(
        'SELECT COUNT(*)::int AS count FROM habit_logs WHERE user_id = $1 AND week_start = $2::date',
        [userId, weekStart]
      );
      if ((countRes.rows[0]?.count ?? 0) >= MAX_HABITS_PER_WEEK) {
        return res.status(400).json({ error: `Weekly habit log limit reached (maximum ${MAX_HABITS_PER_WEEK} entries per week).` });
      }

      const insertRes = await executeQuery(
        'INSERT INTO habit_logs (user_id, week_start, habit_name, pts, log_time, notes) VALUES ($1, $2::date, $3, $4, $5, $6) RETURNING id',
        [userId, weekStart, cleanName, newLog.pts, timeStr, cleanNotes]
      );
      if (insertRes.rows[0]) {
        newLog.id = insertRes.rows[0].id;
      }
    } catch (e: any) {
      if (isProd) throw e;
      console.warn('PostgreSQL habit insert fallback to memory store');
      const userWeekKey = `${userId}_${weekStart}`;
      if (!memoryStore.scheduleWeeks[userWeekKey]) {
        memoryStore.scheduleWeeks[userWeekKey] = { slots: {}, habits: [], todos: [], notes: '' };
      }
      memoryStore.scheduleWeeks[userWeekKey].habits.push(newLog);
    }

    res.json({ message: 'Habit logged successfully', habit: newLog });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Delete Habit Log
router.delete('/:id', async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { id } = req.params;
    const logId = parseInt(id, 10);

    let deleted = false;

    if (!isProd) {
      Object.keys(memoryStore.scheduleWeeks).forEach(wKey => {
        if (wKey.startsWith(`${userId}_`)) {
          const prevLen = (memoryStore.scheduleWeeks[wKey].habits || []).length;
          memoryStore.scheduleWeeks[wKey].habits = (memoryStore.scheduleWeeks[wKey].habits || []).filter((h: any) => h.id !== logId && String(h.id) !== String(id));
          if (memoryStore.scheduleWeeks[wKey].habits.length < prevLen) {
            deleted = true;
          }
        }
      });
    }

    if (isValidUuid(id)) {
      try {
        const delRes = await executeQuery('DELETE FROM habit_logs WHERE id = $1 AND user_id = $2', [id, userId]);
        if (delRes && typeof delRes.rowCount === 'number') {
          deleted = delRes.rowCount > 0 || deleted;
        }
      } catch (e: any) {
        if (process.env.NODE_ENV === 'production') throw e;
        console.warn('PostgreSQL habit delete fallback');
      }
    } else if (!deleted) {
      return res.status(400).json({ error: 'Invalid UUID format for habit log id' });
    }

    if (!deleted) {
      return res.status(404).json({ error: 'Habit log not found or unauthorized' });
    }

    res.json({ message: 'Habit log removed' });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

export default router;
