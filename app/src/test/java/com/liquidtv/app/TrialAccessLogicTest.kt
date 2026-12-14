package com.liquidtv.app

import com.liquidtv.app.domain.model.TrialClockPolicy
import com.liquidtv.app.domain.model.TrialConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialAccessLogicTest {

    private val t0 = 1_750_000_000_000L

    @Test
    fun `first launch anchors trial to package install time and starts 20-day countdown`() {
        val result = TrialClockPolicy.evaluate(
            existing = null,
            nowWallMs = t0,
            nowElapsedMs = 10_000L,
            packageFirstInstallMs = t0,
        )

        assertEquals(t0, result.trialState.installTimeMs)
        assertEquals(t0 + TrialConstants.TRIAL_DURATION_MS, result.trialState.expiresAtMs)
        assertEquals(20, result.trialState.remainingDays)
        assertFalse(result.trialState.isExpired)
        assertFalse(result.trialState.isTampered)
    }

    @Test
    fun `trial remains active before 20 days and persists original install anchor across restarts`() {
        val initial = TrialClockPolicy.evaluate(
            existing = null,
            nowWallMs = t0,
            nowElapsedMs = 5_000L,
            packageFirstInstallMs = t0,
        ).updatedRecord

        val day12Now = t0 + 12L * TrialConstants.DAY_MS
        val restartEval = TrialClockPolicy.evaluate(
            existing = initial,
            nowWallMs = day12Now,
            nowElapsedMs = 1_000L, // reboot reset elapsedRealtime
            packageFirstInstallMs = t0,
        )

        assertEquals(t0, restartEval.trialState.installTimeMs)
        assertEquals(8, restartEval.trialState.remainingDays)
        assertFalse(restartEval.trialState.isExpired)

        val day19AlmostDone = t0 + 19L * TrialConstants.DAY_MS + (23L * 60L * 60L * 1000L)
        val day19Eval = TrialClockPolicy.evaluate(
            existing = restartEval.updatedRecord,
            nowWallMs = day19AlmostDone,
            nowElapsedMs = 20_000L,
            packageFirstInstallMs = t0,
        )
        assertEquals(1, day19Eval.trialState.remainingDays)
        assertFalse(day19Eval.trialState.isExpired)
    }

    @Test
    fun `trial expires immediately upon reaching 20 days`() {
        val initial = TrialClockPolicy.evaluate(
            existing = null,
            nowWallMs = t0,
            nowElapsedMs = 5_000L,
            packageFirstInstallMs = t0,
        ).updatedRecord

        val atDay20 = TrialClockPolicy.evaluate(
            existing = initial,
            nowWallMs = t0 + TrialConstants.TRIAL_DURATION_MS,
            nowElapsedMs = 50_000L,
            packageFirstInstallMs = t0,
        )

        assertTrue(atDay20.trialState.isExpired)
        assertEquals(0, atDay20.trialState.remainingDays)
        assertEquals(0L, atDay20.trialState.remainingMs)
    }

    @Test
    fun `clock rollback tampering locks trial permanently and resists backward time changes`() {
        val day10 = t0 + 10L * TrialConstants.DAY_MS
        val recordAtDay10 = TrialClockPolicy.evaluate(
            existing = TrialClockPolicy.createInitialRecord(t0, 1_000L, t0),
            nowWallMs = day10,
            nowElapsedMs = 10_000L,
            packageFirstInstallMs = t0,
        ).updatedRecord

        assertFalse(recordAtDay10.expiredLocked)

        // User turns system clock backward by 2 days -> must flag tamper and lock trial.
        val rolledBackWall = day10 - (2L * TrialConstants.DAY_MS)
        val rollbackResult = TrialClockPolicy.evaluate(
            existing = recordAtDay10,
            nowWallMs = rolledBackWall,
            nowElapsedMs = 20_000L,
            packageFirstInstallMs = t0,
        )

        assertTrue(rollbackResult.trialState.isTampered)
        assertTrue(rollbackResult.trialState.isExpired)
        assertEquals(0L, rollbackResult.trialState.remainingMs)

        // Restoring clock forward later still stays expired.
        val subsequentCheck = TrialClockPolicy.evaluate(
            existing = rollbackResult.updatedRecord,
            nowWallMs = day10 + 1_000L,
            nowElapsedMs = 25_000L,
            packageFirstInstallMs = t0,
        )
        assertTrue(subsequentCheck.trialState.isExpired)
        assertTrue(subsequentCheck.trialState.isTampered)
    }

    @Test
    fun `small NTP clock drift within 5 minutes does not false-trigger tamper lock`() {
        val day5 = t0 + 5L * TrialConstants.DAY_MS
        val recordAtDay5 = TrialClockPolicy.evaluate(
            existing = TrialClockPolicy.createInitialRecord(t0, 1_000L, t0),
            nowWallMs = day5,
            nowElapsedMs = 10_000L,
            packageFirstInstallMs = t0,
        ).updatedRecord

        val slightBackDrift = day5 - (2L * 60L * 1000L)
        val driftResult = TrialClockPolicy.evaluate(
            existing = recordAtDay5,
            nowWallMs = slightBackDrift,
            nowElapsedMs = 15_000L,
            packageFirstInstallMs = t0,
        )

        assertFalse(driftResult.trialState.isTampered)
        assertFalse(driftResult.trialState.isExpired)
        assertEquals(15, driftResult.trialState.remainingDays)
    }
}
