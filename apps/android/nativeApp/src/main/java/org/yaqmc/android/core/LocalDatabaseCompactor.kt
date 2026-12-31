package org.yaqmc.android.core

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import java.io.File

/**
 * Safely compacts YA3MC's Rust Core SQLite database (`filesDir/library.sqlite3`) strictly BEFORE
 * `CoreManager.initialize()` opens it, so zero concurrent connections exist.
 *
 * - Purges only expired `provider_cache` rows (never touches `listening_sessions`, `playback_history`,
 *   `app_settings`, or `queue_state`).
 * - Runs `PRAGMA wal_checkpoint(TRUNCATE)` and `VACUUM` to reclaim fragmented pages and bloated WAL files.
 * - Throttled so cold starts stay instant once the database is already compact.
 */
internal object LocalDatabaseCompactor {
    private const val TAG = "LocalDbCompactor"
    private const val PREFS_NAME = "ya3mc_db_compactor"
    private const val KEY_LAST_COMPACT_MS = "last_compact_ms"
    private const val KEY_COMPACT_GENERATION = "compact_generation"
    private const val CURRENT_GENERATION = 1
    private const val MIN_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val WAL_TRIGGER_BYTES = 512L * 1024L
    private const val TOTAL_TRIGGER_BYTES = 2L * 1024L * 1024L

    fun compactBeforeCoreStart(context: Context) {
        val appCtx = context.applicationContext
        val dbFile = File(appCtx.filesDir, "library.sqlite3")
        if (!dbFile.isFile) return
        val walFile = File(appCtx.filesDir, "library.sqlite3-wal")
        val shmFile = File(appCtx.filesDir, "library.sqlite3-shm")
        val beforeBytes = fileSize(dbFile) + fileSize(walFile) + fileSize(shmFile)
        val walBytes = fileSize(walFile)

        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val lastRun = prefs.getLong(KEY_LAST_COMPACT_MS, 0L)
        val lastGen = prefs.getInt(KEY_COMPACT_GENERATION, 0)
        val forceOnce = lastGen < CURRENT_GENERATION
        val shouldRun = forceOnce ||
            (now - lastRun >= MIN_INTERVAL_MS && (walBytes >= WAL_TRIGGER_BYTES || beforeBytes >= TOTAL_TRIGGER_BYTES))
        if (!shouldRun) return

        runCatching {
            val db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READWRITE,
            )
            try {
                // Purge expired transient API/metadata cache entries only; never touch listening history.
                runCatching {
                    db.execSQL(
                        "DELETE FROM provider_cache WHERE expires_at_ms IS NOT NULL AND expires_at_ms > 0 AND expires_at_ms < ?",
                        arrayOf<Any>(now),
                    )
                }
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                db.execSQL("VACUUM")
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            } finally {
                db.close()
            }
            val afterBytes = fileSize(dbFile) + fileSize(walFile) + fileSize(shmFile)
            prefs.edit()
                .putLong(KEY_LAST_COMPACT_MS, now)
                .putInt(KEY_COMPACT_GENERATION, CURRENT_GENERATION)
                .apply()
            Log.i(
                TAG,
                "library.sqlite3 compacted: ${beforeBytes / 1024} KB -> ${afterBytes / 1024} KB (saved ${(beforeBytes - afterBytes).coerceAtLeast(0L) / 1024} KB)",
            )
        }.onFailure { err ->
            Log.w(TAG, "compaction skipped: ${err.message}")
        }
    }

    private fun fileSize(file: File): Long = if (file.isFile) file.length().coerceAtLeast(0L) else 0L
}
