package com.qingping.app.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qingping.app.model.BlockType
import com.qingping.app.model.StatsRange
import com.qingping.app.model.BlockAttempt
import com.qingping.app.model.VerificationOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class StatsPersistenceTest {
    @Test fun ocrEditsAndExportRoundTripWithoutMovingAnExistingTarget() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = java.io.File(base.cacheDir, "rule-test-${UUID.randomUUID()}").apply { mkdirs() }
        val ctx = object : android.content.ContextWrapper(base) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getFilesDir(): java.io.File = dir
        }
        val dbName = "rule-test-${UUID.randomUUID()}.db"
        val db = QingPingDatabaseHelper(base, dbName)
        val repo = QingPingRepository(ctx, db)
        val pkg = "com.example.fixture"
        val top = com.qingping.app.engine.rules.OcrRegionHint.TOP_RIGHT
        val bottom = com.qingping.app.engine.rules.OcrRegionHint.BOTTOM_RIGHT
        try {
            assertTrue(runCatching { repo.exportOcrAndExternalRulePackJson() }.isFailure)
            assertTrue(repo.mergeLocalCustomOcrRule(pkg, "fixture", listOf("直接进入"), emptyList(), top).isSuccess)
            assertTrue(repo.addCustomOcrWord(pkg, "fixture", "关闭开屏", true, bottom).isFailure)
            assertTrue(repo.addCustomOcrWord(pkg, "fixture", "独家冠名", false, bottom).isSuccess)
            val packed = repo.exportOcrAndExternalRulePackJson()
            val roundTrip = requireNotNull(repo.previewExternalRuleImport(packed).candidateBundle)
            val rule = roundTrip.ocrRules.single()
            assertEquals(top, rule.regionHint)
            assertEquals(listOf("直接进入"), rule.skipKeywords)
            assertEquals(listOf("独家冠名"), rule.adEvidenceKeywords)
            assertTrue(RuleGovernanceStore(ctx).saveExternalBundle(roundTrip.copy(ocrRules = listOf(rule.copy(regionHint = bottom)))))
            val reopened = QingPingRepository(ctx, db)
            assertTrue(runCatching { reopened.exportOcrAndExternalRulePackJson() }.isFailure)
            assertEquals(top, reopened.mergedRuleState.value.localCustomOcrRules.single().regionHint)
        } finally {
            db.close()
            base.deleteDatabase(dbName)
            dir.deleteRecursively()
        }
    }

    @Test fun retryUpdatesOnlyItsOwnFailedAttempt() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "retry-test-${UUID.randomUUID()}.db"
        val db = QingPingDatabaseHelper(context, name)
        try {
            val repo = QingPingRepository(context, db)
            val done = CountDownLatch(3)
            val retry = BlockAttempt()
            fun record(attempt: BlockAttempt, outcome: VerificationOutcome) {
                repo.recordBlockAsync("fixture", BlockType.SPLASH_SKIP, "跳过",
                    verificationOutcome = outcome, attempt = attempt) { done.countDown() }
            }
            record(retry, VerificationOutcome.NO_EFFECT)
            record(BlockAttempt(), VerificationOutcome.NO_EFFECT)
            record(retry, VerificationOutcome.CONFIRMED_SKIPPED)
            assertTrue(done.await(10, TimeUnit.SECONDS))
            val events = repo.getRecentEvents("fixture")
            assertEquals(2, events.size)
            assertEquals(VerificationOutcome.CONFIRMED_SKIPPED, events.minBy { it.id }.verificationOutcome)
            assertEquals(VerificationOutcome.NO_EFFECT, events.maxBy { it.id }.verificationOutcome)
            assertEquals(1, repo.getSummary().totalCount)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun clearingOneAppOrAllStatsInvalidatesNotificationCounts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "stats-clear-test-${UUID.randomUUID()}.db"
        val db = QingPingDatabaseHelper(context, name)
        try {
            val repo = QingPingRepository(context, db)
            val inserted = CountDownLatch(2)
            for (pkg in listOf("fixture.one", "fixture.two")) {
                repo.recordBlockAsync(pkg, BlockType.SPLASH_SKIP, "广告跳过控件") { inserted.countDown() }
            }
            assertTrue(inserted.await(10, TimeUnit.SECONDS))
            assertEquals(2, repo.notificationTotals()?.totalCount)
            assertEquals(1, repo.clearAppStats("fixture.one"))
            assertNull(repo.notificationTotals())
            assertEquals(1, repo.getSummary().totalCount)
            assertEquals(1, repo.notificationTotals()?.totalCount)
            assertEquals(1, repo.clearAllStats())
            assertNull(repo.notificationTotals())
            assertEquals(0, repo.getSummary().totalCount)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun storedOnceSurvivesReopenAndRejectedInsertIsNotCounted() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "stats-test-${UUID.randomUUID()}.db"
        val db = QingPingDatabaseHelper(context, name)
        try {
            val repo = QingPingRepository(context, db)
            val inserted = CountDownLatch(1)
            repo.recordBlockAsync("fixture.chat", BlockType.MISTAP_PULLBACK, "开屏广告跨应用拉回", "fixture.other") {
                inserted.countDown()
            }
            assertTrue(inserted.await(10, TimeUnit.SECONDS))
            assertEquals(1L, repo.statsVersion.value)
            assertEquals(1, repo.getSummary().todayCount)
            assertEquals(1, repo.getAppStats(StatsRange.ALL).single().mistapCount)
            val reopened = QingPingDatabaseHelper(context, name)
            try {
                assertEquals("fixture.other", reopened.queryRecentEvents("fixture.chat").single().targetPackage)
                assertEquals(1, reopened.querySummary(System.currentTimeMillis()).totalCount)
            } finally { reopened.close() }
            db.writableDatabase.execSQL("CREATE TRIGGER reject_event BEFORE INSERT ON block_events BEGIN SELECT RAISE(ABORT, 'test'); END")
            repo.recordBlockAsync("fixture.chat", BlockType.SPLASH_SKIP, "广告跳过控件")
            runBlocking { withTimeout(10_000L) { repo.writeIssue.first { it } } }
            assertEquals(1L, repo.statsVersion.value)
            assertEquals(1, repo.getSummary().totalCount)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
