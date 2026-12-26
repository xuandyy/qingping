package com.qingping.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.qingping.app.model.AppBlockStat
import com.qingping.app.model.BlockEvent
import com.qingping.app.model.BlockType
import com.qingping.app.model.DiagnosticEvent
import com.qingping.app.model.RuleSource
import com.qingping.app.model.StatsRange
import com.qingping.app.model.StatsSummary
import com.qingping.app.model.VerificationOutcome
import java.util.Calendar

class QingPingDatabaseHelper(context: Context, databaseName: String = DB_NAME) :
    SQLiteOpenHelper(context, databaseName, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // 启用 WAL 模式，读写并发不卡顿
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_EVENTS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                package_name TEXT NOT NULL,
                block_type TEXT NOT NULL,
                rule_label TEXT NOT NULL,
                target_package TEXT,
                timestamp_ms INTEGER NOT NULL,
                verification_outcome TEXT NOT NULL DEFAULT 'CONFIRMED_SKIPPED',
                rule_source TEXT NOT NULL DEFAULT 'BUILTIN'
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_events_time ON $TABLE_EVENTS(timestamp_ms)")
        db.execSQL("CREATE INDEX idx_events_pkg ON $TABLE_EVENTS(package_name)")
        createDiagnosticsTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val columns = getTableColumns(db, TABLE_EVENTS)
            if ("verification_outcome" !in columns) {
                db.execSQL(
                    "ALTER TABLE $TABLE_EVENTS ADD COLUMN verification_outcome TEXT NOT NULL DEFAULT 'LEGACY'"
                )
            }
            if ("rule_source" !in columns) {
                db.execSQL(
                    "ALTER TABLE $TABLE_EVENTS ADD COLUMN rule_source TEXT NOT NULL DEFAULT 'BUILTIN'"
                )
            }
            createDiagnosticsTable(db)
        }
    }

    private fun createDiagnosticsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_DIAGNOSTICS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp_ms INTEGER NOT NULL,
                package_name TEXT NOT NULL,
                activity_simple_name TEXT,
                stage TEXT NOT NULL,
                outcome_code TEXT NOT NULL,
                reason_code TEXT NOT NULL,
                rule_source TEXT NOT NULL DEFAULT 'BUILTIN',
                rule_label TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_diag_time ON $TABLE_DIAGNOSTICS(timestamp_ms)")
    }

    private fun getTableColumns(db: SQLiteDatabase, tableName: String): Set<String> {
        val columns = HashSet<String>()
        db.rawQuery("PRAGMA table_info($tableName)", null).use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIndex >= 0) {
                    columns.add(cursor.getString(nameIndex))
                }
            }
        }
        return columns
    }

    fun insertEvent(event: BlockEvent, retryOf: Long? = null): Long {
        val values = ContentValues().apply {
            put("package_name", event.packageName)
            put("block_type", event.blockType.dbValue)
            put("rule_label", event.ruleLabel.take(64))
            put("target_package", event.targetPackage)
            put("timestamp_ms", event.timestampMs)
            put("verification_outcome", event.verificationOutcome.name)
            put("rule_source", event.ruleSource.name)
        }
        if (retryOf != null && writableDatabase.update(
                TABLE_EVENTS, values,
                "id = ? AND package_name = ? AND verification_outcome = ?",
                arrayOf(retryOf.toString(), event.packageName, VerificationOutcome.NO_EFFECT.name)
            ) == 1
        ) return retryOf
        return writableDatabase.insertOrThrow(TABLE_EVENTS, null, values)
    }

    fun querySummary(nowMs: Long = System.currentTimeMillis()): StatsSummary {
        val startOfToday = startOfDayMs(nowMs)
        var total = 0
        var today = 0
        var splashTotal = 0
        var mistapTotal = 0

        val sql = """
            SELECT
                COUNT(*) AS total_cnt,
                COALESCE(SUM(CASE WHEN timestamp_ms >= ? THEN 1 ELSE 0 END), 0) AS today_cnt,
                COALESCE(SUM(CASE WHEN block_type IN (?, ?) THEN 1 ELSE 0 END), 0) AS splash_cnt,
                COALESCE(SUM(CASE WHEN block_type IN (?, ?) THEN 1 ELSE 0 END), 0) AS mistap_cnt
            FROM $TABLE_EVENTS
            WHERE verification_outcome IN (?, ?)
               OR block_type IN (?, ?)
        """.trimIndent()

        readableDatabase.rawQuery(
            sql,
            arrayOf(
                startOfToday.toString(),
                BlockType.SPLASH_SKIP.dbValue,
                BlockType.OCR_SPLASH_SKIP.dbValue,
                BlockType.DIALOG_CANCEL.dbValue,
                BlockType.MISTAP_PULLBACK.dbValue,
                VerificationOutcome.CONFIRMED_SKIPPED.name,
                VerificationOutcome.LEGACY.name,
                BlockType.DIALOG_CANCEL.dbValue,
                BlockType.MISTAP_PULLBACK.dbValue
            )
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                total = cursor.getInt(0)
                today = cursor.getInt(1)
                splashTotal = cursor.getInt(2)
                mistapTotal = cursor.getInt(3)
            }
        }

        // 每次开屏跳过平均省 3 秒，每次误触拦截平均省 5 秒
        val savedSeconds = splashTotal * 3 + mistapTotal * 5
        return StatsSummary(
            totalCount = total,
            todayCount = today,
            splashTotal = splashTotal,
            mistapTotal = mistapTotal,
            savedSeconds = savedSeconds
        )
    }

    fun queryAppStats(range: StatsRange, nowMs: Long = System.currentTimeMillis()): List<AppBlockStat> {
        val sinceMs = when (range) {
            StatsRange.TODAY -> startOfDayMs(nowMs)
            StatsRange.LAST_7_DAYS -> startOfDaysAgoMs(nowMs, 6)
            StatsRange.ALL -> 0L
        }

        val sql = """
            SELECT
                package_name,
                COALESCE(SUM(CASE WHEN block_type IN (?, ?) AND verification_outcome IN (?, ?) THEN 1 ELSE 0 END), 0) AS splash_cnt,
                COALESCE(SUM(CASE WHEN block_type IN (?, ?) THEN 1 ELSE 0 END), 0) AS mistap_cnt,
                COALESCE(SUM(CASE WHEN verification_outcome IN (?, ?) OR block_type IN (?, ?) THEN 1 ELSE 0 END), 0) AS total_cnt,
                MAX(timestamp_ms) AS last_ts,
                COALESCE(SUM(CASE WHEN NOT (verification_outcome IN (?, ?) OR block_type IN (?, ?)) THEN 1 ELSE 0 END), 0) AS unconfirmed_cnt
            FROM $TABLE_EVENTS
            WHERE timestamp_ms >= ?
            GROUP BY package_name
            ORDER BY total_cnt DESC, last_ts DESC
        """.trimIndent()

        val result = ArrayList<AppBlockStat>()
        readableDatabase.rawQuery(
            sql,
            arrayOf(
                BlockType.SPLASH_SKIP.dbValue,
                BlockType.OCR_SPLASH_SKIP.dbValue,
                VerificationOutcome.CONFIRMED_SKIPPED.name,
                VerificationOutcome.LEGACY.name,
                BlockType.DIALOG_CANCEL.dbValue,
                BlockType.MISTAP_PULLBACK.dbValue,
                VerificationOutcome.CONFIRMED_SKIPPED.name,
                VerificationOutcome.LEGACY.name,
                BlockType.DIALOG_CANCEL.dbValue,
                BlockType.MISTAP_PULLBACK.dbValue,
                VerificationOutcome.CONFIRMED_SKIPPED.name,
                VerificationOutcome.LEGACY.name,
                BlockType.DIALOG_CANCEL.dbValue,
                BlockType.MISTAP_PULLBACK.dbValue,
                sinceMs.toString()
            )
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    AppBlockStat(
                        packageName = cursor.getString(0),
                        splashCount = cursor.getInt(1),
                        mistapCount = cursor.getInt(2),
                        totalCount = cursor.getInt(3),
                        lastBlockedAt = cursor.getLong(4),
                        unconfirmedCount = cursor.getInt(5)
                    )
                )
            }
        }
        return result
    }

    fun queryRecentEvents(packageName: String, limit: Int = 20): List<BlockEvent> {
        val result = ArrayList<BlockEvent>()
        readableDatabase.query(
            TABLE_EVENTS,
            EVENT_COLUMNS,
            "package_name = ?",
            arrayOf(packageName),
            null,
            null,
            "timestamp_ms DESC, id DESC",
            limit.coerceAtLeast(1).toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readBlockEvent(cursor))
            }
        }
        return result
    }

    fun queryRecentAllEvents(limit: Int = 100): List<BlockEvent> {
        val result = ArrayList<BlockEvent>()
        readableDatabase.query(
            TABLE_EVENTS,
            EVENT_COLUMNS,
            null,
            null,
            null,
            null,
            "timestamp_ms DESC, id DESC",
            limit.coerceAtLeast(1).toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(readBlockEvent(cursor))
            }
        }
        return result
    }

    private fun readBlockEvent(cursor: android.database.Cursor): BlockEvent {
        return BlockEvent(
            id = cursor.getLong(0),
            packageName = cursor.getString(1),
            blockType = BlockType.fromDb(cursor.getString(2)),
            ruleLabel = cursor.getString(3),
            targetPackage = cursor.getString(4),
            timestampMs = cursor.getLong(5),
            verificationOutcome = VerificationOutcome.fromStorage(cursor.getString(6)),
            ruleSource = RuleSource.fromStorage(cursor.getString(7))
        )
    }

    fun insertDiagnostic(event: DiagnosticEvent, nowMs: Long = event.timestampMs): Long {
        val values = ContentValues().apply {
            put("timestamp_ms", event.timestampMs)
            put("package_name", DiagnosticLogExporter.sanitizeCode(event.packageName, 128))
            put("activity_simple_name", DiagnosticLogExporter.sanitizeActivitySimpleName(event.activitySimpleName))
            put("stage", DiagnosticLogExporter.sanitizeCode(event.stage, 32))
            put("outcome_code", DiagnosticLogExporter.sanitizeCode(event.outcomeCode, 40))
            put("reason_code", DiagnosticLogExporter.sanitizeCode(event.reasonCode, 64))
            put("rule_source", event.ruleSource.name)
            put("rule_label", DiagnosticLogExporter.sanitizeCode(event.ruleLabel, 64))
        }

        val db = writableDatabase
        db.beginTransaction()
        return try {
            val rowId = db.insertOrThrow(TABLE_DIAGNOSTICS, null, values)
            val cutoffMs = nowMs - DiagnosticLogExporter.MAX_RETENTION_DAYS * 86_400_000L
            db.delete(TABLE_DIAGNOSTICS, "timestamp_ms < ?", arrayOf(cutoffMs.toString()))
            db.execSQL(
                """
                DELETE FROM $TABLE_DIAGNOSTICS
                WHERE id NOT IN (
                    SELECT id FROM $TABLE_DIAGNOSTICS
                    ORDER BY timestamp_ms DESC, id DESC
                    LIMIT ?
                )
                """.trimIndent(),
                arrayOf<Any>(DiagnosticLogExporter.MAX_DIAGNOSTIC_ROWS)
            )
            db.setTransactionSuccessful()
            rowId
        } finally {
            db.endTransaction()
        }
    }

    fun queryRecentDiagnostics(limit: Int = 200): List<DiagnosticEvent> {
        val result = ArrayList<DiagnosticEvent>()
        readableDatabase.query(
            TABLE_DIAGNOSTICS,
            DIAGNOSTIC_COLUMNS,
            null,
            null,
            null,
            null,
            "timestamp_ms DESC, id DESC",
            limit.coerceAtLeast(1).toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    DiagnosticEvent(
                        id = cursor.getLong(0),
                        timestampMs = cursor.getLong(1),
                        packageName = cursor.getString(2),
                        activitySimpleName = cursor.getString(3),
                        stage = cursor.getString(4),
                        outcomeCode = cursor.getString(5),
                        reasonCode = cursor.getString(6),
                        ruleSource = RuleSource.fromStorage(cursor.getString(7)),
                        ruleLabel = cursor.getString(8) ?: ""
                    )
                )
            }
        }
        return result
    }

    fun countDiagnostics(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_DIAGNOSTICS", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    fun clearDiagnostics() {
        writableDatabase.delete(TABLE_DIAGNOSTICS, null, null)
    }

    fun deleteAppStats(packageName: String): Int {
        return writableDatabase.delete(TABLE_EVENTS, "package_name = ?", arrayOf(packageName))
    }

    fun clearAllStats(): Int {
        return writableDatabase.delete(TABLE_EVENTS, null, null)
    }

    companion object {
        private const val DB_NAME = "qingping_stats.db"
        private const val DB_VERSION = 2
        private const val TABLE_EVENTS = "block_events"
        private const val TABLE_DIAGNOSTICS = "diagnostic_events"

        private val EVENT_COLUMNS = arrayOf(
            "id",
            "package_name",
            "block_type",
            "rule_label",
            "target_package",
            "timestamp_ms",
            "verification_outcome",
            "rule_source"
        )

        private val DIAGNOSTIC_COLUMNS = arrayOf(
            "id",
            "timestamp_ms",
            "package_name",
            "activity_simple_name",
            "stage",
            "outcome_code",
            "reason_code",
            "rule_source",
            "rule_label"
        )

        fun startOfDayMs(nowMs: Long): Long {
            val cal = Calendar.getInstance()
            cal.timeInMillis = nowMs
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }

        fun startOfDaysAgoMs(nowMs: Long, daysAgo: Int): Long {
            val cal = Calendar.getInstance()
            cal.timeInMillis = nowMs
            cal.add(Calendar.DAY_OF_YEAR, -daysAgo)
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
    }
}
