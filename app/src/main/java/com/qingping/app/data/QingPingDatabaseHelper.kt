package com.qingping.app.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.qingping.app.model.AppBlockStat
import com.qingping.app.model.BlockEvent
import com.qingping.app.model.BlockType
import com.qingping.app.model.StatsRange
import com.qingping.app.model.StatsSummary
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
                timestamp_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_events_time ON $TABLE_EVENTS(timestamp_ms)")
        db.execSQL("CREATE INDEX idx_events_pkg ON $TABLE_EVENTS(package_name)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Version 1 schema
    }

    fun insertEvent(event: BlockEvent): Long {
        val values = ContentValues().apply {
            put("package_name", event.packageName)
            put("block_type", event.blockType.dbValue)
            put("rule_label", event.ruleLabel.take(64))
            put("target_package", event.targetPackage)
            put("timestamp_ms", event.timestampMs)
        }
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
                SUM(CASE WHEN timestamp_ms >= ? THEN 1 ELSE 0 END) AS today_cnt,
                SUM(CASE WHEN block_type IN (?, ?) THEN 1 ELSE 0 END) AS splash_cnt,
                SUM(CASE WHEN block_type NOT IN (?, ?) THEN 1 ELSE 0 END) AS mistap_cnt
            FROM $TABLE_EVENTS
        """.trimIndent()

        readableDatabase.rawQuery(
            sql,
            arrayOf(
                startOfToday.toString(),
                BlockType.SPLASH_SKIP.dbValue,
                BlockType.OCR_SPLASH_SKIP.dbValue,
                BlockType.SPLASH_SKIP.dbValue,
                BlockType.OCR_SPLASH_SKIP.dbValue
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
                SUM(CASE WHEN block_type IN (?, ?) THEN 1 ELSE 0 END) AS splash_cnt,
                SUM(CASE WHEN block_type NOT IN (?, ?) THEN 1 ELSE 0 END) AS mistap_cnt,
                COUNT(*) AS total_cnt,
                MAX(timestamp_ms) AS last_ts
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
                BlockType.SPLASH_SKIP.dbValue,
                BlockType.OCR_SPLASH_SKIP.dbValue,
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
                        lastBlockedAt = cursor.getLong(4)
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
            arrayOf("id", "package_name", "block_type", "rule_label", "target_package", "timestamp_ms"),
            "package_name = ?",
            arrayOf(packageName),
            null,
            null,
            "timestamp_ms DESC",
            limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    BlockEvent(
                        id = cursor.getLong(0),
                        packageName = cursor.getString(1),
                        blockType = BlockType.fromDb(cursor.getString(2)),
                        ruleLabel = cursor.getString(3),
                        targetPackage = cursor.getString(4),
                        timestampMs = cursor.getLong(5)
                    )
                )
            }
        }
        return result
    }

    fun deleteAppStats(packageName: String): Int {
        return writableDatabase.delete(TABLE_EVENTS, "package_name = ?", arrayOf(packageName))
    }

    fun clearAllStats(): Int {
        return writableDatabase.delete(TABLE_EVENTS, null, null)
    }

    companion object {
        private const val DB_NAME = "qingping_stats.db"
        private const val DB_VERSION = 1
        private const val TABLE_EVENTS = "block_events"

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
