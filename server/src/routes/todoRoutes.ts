/**
 * Weekly Todo & Notes Routes
 * Secured with authMiddleware and strict per-user SQL isolation & persistence
 */
import { Router } from 'express';
import { memoryStore, executeQuery } from '../db/db.js';
import { authMiddleware, AuthenticatedRequest } from '../middleware/authMiddleware.js';
import { isValidDateRange } from '../utils/dateValidation.js';
import { isValidUuid } from '../utils/uuidValidation.js';
import { sendError } from '../utils/errorHandler.js';

const router = Router();
const isProd = process.env.NODE_ENV === 'production';
const MAX_TODOS_PER_WEEK = parseInt(process.env.MAX_TODOS_PER_WEEK || '200', 10);
const MAX_NOTE_SHEETS_PER_WEEK = parseInt(process.env.MAX_NOTE_SHEETS_PER_WEEK || '20', 10);
const MAX_SHEET_CONTENT_CHARS = parseInt(process.env.MAX_SHEET_CONTENT_CHARS || '50000', 10);
const MAX_NOTES_TOTAL_BYTES = parseInt(process.env.MAX_NOTES_TOTAL_BYTES || '150000', 10);

// Enforce authMiddleware on all todo & notes routes
router.use(authMiddleware);

// GET Todos & Notes for Week
router.get('/week/:weekStart', async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { weekStart } = req.params;

    if (!isValidDateRange(weekStart)) {
      return res.status(400).json({ error: 'Invalid date: weekStart must be between 1800-01-01 and 2200-12-31' });
    }

    let todos: any[] = [];
    let notes = '';
    let noteSheets: any[] = [];

    const defaultSheets = (journalText: string) => [
      { id: 'journal', title: 'Weekly Journal', icon: '📓', content: journalText || '', isDefault: true },
      { id: 'tech', title: 'Tech & Architecture', icon: '💻', content: '', isDefault: true },
      { id: 'backlog', title: 'Sprint Backlog', icon: '💼', content: '', isDefault: true },
      { id: 'scratchpad', title: 'Quick Scratchpad', icon: '⚡', content: '', isDefault: true }
    ];

    try {
      // Get week record, notes, and note_sheets
      const weekRes = await executeQuery(
        'SELECT id, weekly_notes, note_sheets FROM schedule_weeks WHERE user_id = $1 AND start_date = $2::date',
        [userId, weekStart]
      );

      if (weekRes.rows.length > 0) {
        notes = weekRes.rows[0].weekly_notes || '';
        const rawSheets = weekRes.rows[0].note_sheets;
        if (Array.isArray(rawSheets) && rawSheets.length > 0) {
          noteSheets = rawSheets;
        } else {
          noteSheets = defaultSheets(notes);
        }

        const weekId = weekRes.rows[0].id;
        const todoRes = await executeQuery(
          'SELECT id, text, is_completed as completed, COALESCE(priority, \'Medium\') as priority, COALESCE(category, \'General\') as category, to_char(due_date, \'YYYY-MM-DD\') as "dueDate" FROM todo_items WHERE week_id = $1 ORDER BY created_at ASC',
          [weekId]
        );
        todos = todoRes.rows;
      } else {
        noteSheets = defaultSheets('');
      }
    } catch (e: any) {
      if (process.env.NODE_ENV === 'production') throw e;
      const userWeekKey = `${userId}_${weekStart}`;
      if (memoryStore.scheduleWeeks[userWeekKey]) {
        todos = memoryStore.scheduleWeeks[userWeekKey].todos || [];
        notes = memoryStore.scheduleWeeks[userWeekKey].notes || '';
        noteSheets = memoryStore.scheduleWeeks[userWeekKey].noteSheets || defaultSheets(notes);
      } else {
        noteSheets = defaultSheets('');
      }
    }

    res.json({ weekStart, todos, notes, noteSheets });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Add Todo Item
router.post('/todo', async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { weekStart, text, priority, category, dueDate } = req.body;

    if (!isValidDateRange(weekStart)) {
      return res.status(400).json({ error: 'Invalid date: weekStart must be between 1800-01-01 and 2200-12-31' });
    }
    if (dueDate && !isValidDateRange(dueDate)) {
      return res.status(400).json({ error: 'Invalid dueDate: must be between 1800-01-01 and 2200-12-31' });
    }
    if (!text || typeof text !== 'string' || !text.trim()) {
      return res.status(400).json({ error: 'Todo text is required' });
    }
    if (priority !== undefined && !['High', 'Medium', 'Low'].includes(priority)) {
      return res.status(400).json({ error: 'Invalid priority: must be High, Medium, or Low' });
    }

    const cleanText = text.trim().slice(0, 255);
    const todoPriority = priority || 'Medium';
    const todoCategory = (typeof category === 'string' && category.trim()) ? category.trim().slice(0, 50) : 'General';
    const formattedDueDate = dueDate && isValidDateRange(dueDate) ? dueDate : null;
    const newTodo: any = { id: Date.now(), text: cleanText, priority: todoPriority, category: todoCategory, completed: false, dueDate: formattedDueDate };

    try {
      // Ensure schedule_weeks row exists
      const weekRes = await executeQuery(
        `INSERT INTO schedule_weeks (user_id, start_date)
         VALUES ($1, $2::date)
         ON CONFLICT (user_id, start_date) DO UPDATE SET updated_at = CURRENT_TIMESTAMP
         RETURNING id`,
        [userId, weekStart]
      );
      const weekId = weekRes.rows[0].id;

      const todoCountRes = await executeQuery('SELECT COUNT(*)::int AS count FROM todo_items WHERE week_id = $1', [weekId]);
      if ((todoCountRes.rows[0]?.count ?? 0) >= MAX_TODOS_PER_WEEK) {
        return res.status(400).json({ error: `Weekly todo limit reached (maximum ${MAX_TODOS_PER_WEEK} items per week).` });
      }

      const insertRes = await executeQuery(
        'INSERT INTO todo_items (week_id, text, priority, category, is_completed, due_date) VALUES ($1, $2, $3, $4, $5, $6) RETURNING id, to_char(due_date, \'YYYY-MM-DD\') as "dueDate"',
        [weekId, cleanText, todoPriority, todoCategory, false, formattedDueDate]
      );
      if (insertRes.rows[0]) {
        newTodo.id = insertRes.rows[0].id;
        newTodo.dueDate = insertRes.rows[0].dueDate || formattedDueDate;
      }
    } catch (e: any) {
      if (isProd) throw e;
      console.warn('PostgreSQL todo insert fallback to memory store');
      const userWeekKey = `${userId}_${weekStart}`;
      if (!memoryStore.scheduleWeeks[userWeekKey]) {
        memoryStore.scheduleWeeks[userWeekKey] = { slots: {}, habits: [], todos: [], notes: '' };
      }
      memoryStore.scheduleWeeks[userWeekKey].todos.push(newTodo);
    }

    res.json({ message: 'Todo item added', todo: newTodo });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Update Todo Item (Completion Status, Text, Priority, Category, Due Date)
router.patch('/:id', async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { id } = req.params;
    const { completed, dueDate, text, priority, category } = req.body;

    if (dueDate && dueDate !== null && dueDate !== '' && !isValidDateRange(dueDate)) {
      return res.status(400).json({ error: 'Invalid dueDate: must be between 1800-01-01 and 2200-12-31' });
    }

    if (priority !== undefined && !['High', 'Medium', 'Low'].includes(priority)) {
      return res.status(400).json({ error: 'Invalid priority: must be High, Medium, or Low' });
    }

    if (text !== undefined && (typeof text !== 'string' || text.trim().length === 0)) {
      return res.status(400).json({ error: 'Task text cannot be empty' });
    }

    let updated = false;

    // Update in-memory fallback store (non-production only - H2)
    if (!isProd) {
      Object.keys(memoryStore.scheduleWeeks).forEach(wKey => {
        if (wKey.startsWith(`${userId}_`)) {
          const item = (memoryStore.scheduleWeeks[wKey].todos || []).find((t: any) => String(t.id) === String(id));
          if (item) {
            if (completed !== undefined) item.completed = !!completed;
            if (dueDate !== undefined) item.dueDate = (dueDate === '' || dueDate === null) ? null : dueDate;
            if (text !== undefined) item.text = text.trim().slice(0, 255);
            if (priority !== undefined) item.priority = priority;
            if (category !== undefined) item.category = String(category).trim().slice(0, 50) || 'General';
            updated = true;
          }
        }
      });
    }

    const isUuid = isValidUuid(id);
    if (!isUuid) {
      let existsInMem = false;
      if (!isProd) {
        Object.keys(memoryStore.scheduleWeeks).forEach(wKey => {
          if (wKey.startsWith(`${userId}_`)) {
            if ((memoryStore.scheduleWeeks[wKey].todos || []).some((t: any) => String(t.id) === String(id))) {
              existsInMem = true;
            }
          }
        });
      }
      if (!existsInMem) {
        return res.status(400).json({ error: 'Invalid UUID format for todo id' });
      }
    }

    if (isUuid) {
      try {
        const fields: string[] = [];
        const values: any[] = [];
        let paramIdx = 1;

        if (completed !== undefined) {
          fields.push(`is_completed = $${paramIdx++}`);
          values.push(!!completed);
        }
        if (dueDate !== undefined) {
          if (!dueDate || dueDate === '' || dueDate === null) {
            fields.push(`due_date = NULL`);
          } else {
            fields.push(`due_date = $${paramIdx++}::date`);
            values.push(dueDate);
          }
        }
        if (text !== undefined) {
          fields.push(`text = $${paramIdx++}`);
          values.push(text.trim().slice(0, 255));
        }
        if (priority !== undefined) {
          fields.push(`priority = $${paramIdx++}`);
          values.push(priority);
        }
        if (category !== undefined) {
          fields.push(`category = $${paramIdx++}`);
          values.push(String(category).trim().slice(0, 50) || 'General');
        }

        if (fields.length > 0) {
          values.push(id);
          const idParam = paramIdx++;
          values.push(userId);
          const userParam = paramIdx++;

          const patchRes = await executeQuery(
            `UPDATE todo_items 
             SET ${fields.join(', ')}
             WHERE id = $${idParam} AND week_id IN (SELECT id FROM schedule_weeks WHERE user_id = $${userParam})
             RETURNING id, text, is_completed as completed, priority, category, to_char(due_date, 'YYYY-MM-DD') as "dueDate"`,
            values
          );

          if (patchRes && typeof patchRes.rowCount === 'number' && patchRes.rowCount > 0) {
            updated = true;
          }
        } else {
          // No fields passed: check existence
          const checkRes = await executeQuery(
            `SELECT id FROM todo_items WHERE id = $1 AND week_id IN (SELECT id FROM schedule_weeks WHERE user_id = $2)`,
            [id, userId]
          );
          if (checkRes && typeof checkRes.rowCount === 'number' && checkRes.rowCount > 0) {
            updated = true;
          }
        }
      } catch (e: any) {
        if (process.env.NODE_ENV === 'production') throw e;
        console.warn('PostgreSQL todo patch fallback to memory store:', e);
      }
    }

    if (!updated) {
      return res.status(404).json({ error: 'Todo item not found or unauthorized' });
    }

    res.json({ message: 'Todo updated successfully' });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Delete Todo Item
router.delete('/:id', async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { id } = req.params;

    let deleted = false;

    if (!isProd) {
      Object.keys(memoryStore.scheduleWeeks).forEach(wKey => {
        if (wKey.startsWith(`${userId}_`)) {
          const prevLen = (memoryStore.scheduleWeeks[wKey].todos || []).length;
          memoryStore.scheduleWeeks[wKey].todos = (memoryStore.scheduleWeeks[wKey].todos || []).filter((t: any) => String(t.id) !== String(id));
          if (memoryStore.scheduleWeeks[wKey].todos.length < prevLen) {
            deleted = true;
          }
        }
      });
    }

    if (isValidUuid(id)) {
      try {
        const delRes = await executeQuery(
          `DELETE FROM todo_items 
           WHERE id = $1 AND week_id IN (SELECT id FROM schedule_weeks WHERE user_id = $2)`,
          [id, userId]
        );
        if (delRes && typeof delRes.rowCount === 'number') {
          deleted = delRes.rowCount > 0 || deleted;
        }
      } catch (e: any) {
        if (process.env.NODE_ENV === 'production') throw e;
        console.warn('PostgreSQL todo delete fallback to memory store');
      }
    } else if (!deleted) {
      return res.status(400).json({ error: 'Invalid UUID format for todo id' });
    }

    if (!deleted) {
      return res.status(404).json({ error: 'Todo item not found or unauthorized' });
    }

    res.json({ message: 'Todo item deleted' });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

// Update Weekly Scratchpad Notes & Multi-Sheets
router.post('/notes', async (req: AuthenticatedRequest, res) => {
  try {
    const userId = req.userId;
    const { weekStart, notes, noteSheets } = req.body;

    if (!isValidDateRange(weekStart)) {
      return res.status(400).json({ error: 'Invalid date: weekStart must be between 1800-01-01 and 2200-12-31' });
    }

    // H1/H3: Validate & bound noteSheets array and total serialized payload size
    let sanitizedSheets: any[] | null = null;
    if (noteSheets !== undefined && noteSheets !== null) {
      if (!Array.isArray(noteSheets)) {
        return res.status(400).json({ error: 'noteSheets must be an array' });
      }
      if (noteSheets.length > MAX_NOTE_SHEETS_PER_WEEK) {
        return res.status(400).json({ error: `Maximum ${MAX_NOTE_SHEETS_PER_WEEK} note sheets allowed per week` });
      }
      // Explicitly reject oversized sheets with 413 instead of silently truncating user notes
      for (const s of noteSheets) {
        const sheetTitle = (s && typeof s.title === 'string' && s.title.trim()) ? s.title.trim().slice(0, 60) : 'Untitled';
        if (s && typeof s.content === 'string' && s.content.length > MAX_SHEET_CONTENT_CHARS) {
          return res.status(413).json({
            error: `Note sheet "${sheetTitle}" exceeds the ${MAX_SHEET_CONTENT_CHARS.toLocaleString()}-character limit. Please shorten it or split into a new sheet.`
          });
        }
        const dailyMaps = [s?.dailyContent, s?.dailyEntries];
        for (const dMap of dailyMaps) {
          if (dMap && typeof dMap === 'object' && !Array.isArray(dMap)) {
            for (const [dKey, dVal] of Object.entries(dMap)) {
              if (typeof dVal === 'string' && dVal.length > MAX_SHEET_CONTENT_CHARS) {
                return res.status(413).json({
                  error: `Daily note (${dKey}) in "${sheetTitle}" exceeds the ${MAX_SHEET_CONTENT_CHARS.toLocaleString()}-character limit. Please shorten it or split into a new sheet.`
                });
              }
            }
          }
        }
      }

      sanitizedSheets = noteSheets.map((s: any, idx: number) => {
        const rawId = (s && typeof s.id === 'string' && s.id.trim()) ? s.id.trim().replace(/[^a-zA-Z0-9_-]/g, '').slice(0, 64) : `sheet_${idx}`;
        const rawTitle = (s && typeof s.title === 'string') ? s.title.trim().slice(0, 100) : 'Untitled';
        const rawIcon = (s && typeof s.icon === 'string') ? s.icon.replace(/[<>"'&]/g, '').trim().slice(0, 10) : '📝';
        const rawContent = (s && typeof s.content === 'string') ? s.content.slice(0, MAX_SHEET_CONTENT_CHARS) : '';
        const cleaned: any = {
          id: rawId || `sheet_${idx}`,
          title: rawTitle || 'Untitled',
          icon: rawIcon || '📝',
          content: rawContent,
          ...(s?.isDefault ? { isDefault: true } : {})
        };
        if (s && s.dailyContent && typeof s.dailyContent === 'object' && !Array.isArray(s.dailyContent)) {
          const cleanDaily: Record<string, string> = {};
          for (const [dKey, dVal] of Object.entries(s.dailyContent)) {
            if (/^\d{4}-\d{2}-\d{2}$/.test(dKey) && typeof dVal === 'string') {
              cleanDaily[dKey] = dVal.slice(0, MAX_SHEET_CONTENT_CHARS);
            }
          }
          cleaned.dailyContent = cleanDaily;
        }
        if (s && s.dailyEntries && typeof s.dailyEntries === 'object' && !Array.isArray(s.dailyEntries)) {
          const cleanEntries: Record<string, string> = {};
          for (const [dKey, dVal] of Object.entries(s.dailyEntries)) {
            if (/^\d{4}-\d{2}-\d{2}$/.test(dKey) && typeof dVal === 'string') {
              cleanEntries[dKey] = dVal.slice(0, MAX_SHEET_CONTENT_CHARS);
            }
          }
          cleaned.dailyEntries = cleanEntries;
        }
        return cleaned;
      });

      const serializedSize = Buffer.byteLength(JSON.stringify(sanitizedSheets), 'utf8');
      if (serializedSize > MAX_NOTES_TOTAL_BYTES) {
        return res.status(413).json({ error: `Note sheets payload exceeds maximum allowed size (${Math.round(MAX_NOTES_TOTAL_BYTES / 1024)}KB)` });
      }
    }

    // Determine legacy weekly_notes string (primary journal sheet content or notes param)
    const primarySheet = sanitizedSheets ? sanitizedSheets.find((s: any) => s.id === 'journal') : null;
    const rawLegacyNotes = primarySheet ? (primarySheet.content || '') : (typeof notes === 'string' ? notes : '');
    const legacyNotes = rawLegacyNotes.slice(0, MAX_NOTES_TOTAL_BYTES);

    try {
      if (sanitizedSheets) {
        await executeQuery(
          `INSERT INTO schedule_weeks (user_id, start_date, weekly_notes, note_sheets)
           VALUES ($1, $2, $3, $4::jsonb)
           ON CONFLICT (user_id, start_date) DO UPDATE SET weekly_notes = $3, note_sheets = $4::jsonb, updated_at = CURRENT_TIMESTAMP`,
          [userId, weekStart, legacyNotes, JSON.stringify(sanitizedSheets)]
        );
      } else {
        await executeQuery(
          `INSERT INTO schedule_weeks (user_id, start_date, weekly_notes)
           VALUES ($1, $2, $3)
           ON CONFLICT (user_id, start_date) DO UPDATE SET weekly_notes = $3, updated_at = CURRENT_TIMESTAMP`,
          [userId, weekStart, legacyNotes]
        );
      }
    } catch (e: any) {
      if (isProd) throw e;
      console.warn('PostgreSQL notes update fallback to memory store');
      const userWeekKey = `${userId}_${weekStart}`;
      if (!memoryStore.scheduleWeeks[userWeekKey]) {
        memoryStore.scheduleWeeks[userWeekKey] = { slots: {}, habits: [], todos: [], notes: '', noteSheets: [] };
      }
      memoryStore.scheduleWeeks[userWeekKey].notes = legacyNotes;
      if (sanitizedSheets) {
        memoryStore.scheduleWeeks[userWeekKey].noteSheets = sanitizedSheets;
      }
    }

    res.json({ message: 'Notes updated successfully', noteSheets: sanitizedSheets || noteSheets });
  } catch (err: any) {
    sendError(res, 500, err);
  }
});

export default router;
