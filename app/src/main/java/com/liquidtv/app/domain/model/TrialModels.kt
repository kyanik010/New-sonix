package com.liquidtv.app.domain.model

import kotlin.math.ceil

object TrialConstants {
    const val TRIAL_DURATION_DAYS = 20
    const val DAY_MS = 24L * 60L * 60L * 1000L
    const val TRIAL_DURATION_MS = TRIAL_DURATION_DAYS * DAY_MS

    const val WHATSAPP_DISPLAY_NUMBER = "+966548295936"
    const val WHATSAPP_SUPPORT_URL = "https://wa.me/966548295936"

    const val PREMIUM_CUSTOM_SERVERS_LOCK_MESSAGE = "تتوفر فقط لمشتركين بريميوم"
    const val PREMIUM_FEATURE_LOCK_MESSAGE = "لمشتركي بريميوم فقط"
    const val TRIAL_EXPIRED_TITLE = "انتهت فترتك التجريبية"
    const val TRIAL_EXPIRED_SUBTITLE = "للاشتراك والتجديد تواصل معنا"
}

data class TrialState(
    val installTimeMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val remainingMs: Long = TrialConstants.TRIAL_DURATION_MS,
    val remainingDays: Int = TrialConstants.TRIAL_DURATION_DAYS,
    val isExpired: Boolean = false,
    val isTampered: Boolean = false,
    val lastVerifiedAtMs: Long = 0L,
)

/**
 * Pure Kotlin evaluation policy for the local 20-day trial period.
 * Anchors to first install time and guards against backward wall-clock tampering.
 */
object TrialClockPolicy {

    // Tolerate minor NTP / DST adjustments up to 5 minutes before flagging clock rollback.
    private const val CLOCK_ROLLBACK_TOLERANCE_MS = 5L * 60L * 1000L

    data class PersistedRecord(
        val firstInstallMs: Long,
        val lastSeenWallMs: Long,
        val lastSeenElapsedMs: Long,
        val maxAccumulatedElapsedMs: Long,
        val expiredLocked: Boolean,
        val tamperLocked: Boolean,
    )

    data class EvaluationResult(
        val updatedRecord: PersistedRecord,
        val trialState: TrialState,
    )

    fun createInitialRecord(
        nowWallMs: Long,
        nowElapsedMs: Long,
        packageFirstInstallMs: Long,
    ): PersistedRecord {
        val anchorInstallMs = resolveAnchorInstallTime(
            packageFirstInstallMs = packageFirstInstallMs,
            fallbackNowWallMs = nowWallMs,
        )
        val wallElapsedSinceInstall = (nowWallMs - anchorInstallMs).coerceAtLeast(0L)
        val clampedElapsed = wallElapsedSinceInstall.coerceAtMost(TrialConstants.TRIAL_DURATION_MS + 1L)
        val expired = wallElapsedSinceInstall >= TrialConstants.TRIAL_DURATION_MS
        return PersistedRecord(
            firstInstallMs = anchorInstallMs,
            lastSeenWallMs = nowWallMs,
            lastSeenElapsedMs = nowElapsedMs.coerceAtLeast(0L),
            maxAccumulatedElapsedMs = clampedElapsed,
            expiredLocked = expired,
            tamperLocked = false,
        )
    }

    fun evaluate(
        existing: PersistedRecord?,
        nowWallMs: Long,
        nowElapsedMs: Long,
        packageFirstInstallMs: Long,
    ): EvaluationResult {
        if (existing == null) {
            val initial = createInitialRecord(nowWallMs, nowElapsedMs, packageFirstInstallMs)
            return EvaluationResult(initial, toTrialState(initial, nowWallMs))
        }

        val validPkgInstall = packageFirstInstallMs.takeIf { it > 0L && it <= nowWallMs }
        val effectiveInstallMs = when {
            validPkgInstall != null && existing.firstInstallMs > 0L -> minOf(existing.firstInstallMs, validPkgInstall)
            existing.firstInstallMs > 0L -> existing.firstInstallMs
            validPkgInstall != null -> validPkgInstall
            else -> nowWallMs
        }

        val wallRollback = existing.lastSeenWallMs > 0L &&
            nowWallMs + CLOCK_ROLLBACK_TOLERANCE_MS < existing.lastSeenWallMs
        val elapsedSinceLastSeenWall = (nowWallMs - existing.lastSeenWallMs).coerceAtLeast(0L)
        val monotonicDelta = if (nowElapsedMs >= existing.lastSeenElapsedMs && existing.lastSeenElapsedMs > 0L) {
            nowElapsedMs - existing.lastSeenElapsedMs
        } else {
            0L
        }

        val wallTotalElapsed = (nowWallMs - effectiveInstallMs).coerceAtLeast(0L)
        val incrementedAccumulated = existing.maxAccumulatedElapsedMs + maxOf(elapsedSinceLastSeenWall, monotonicDelta)
        val effectiveElapsed = maxOf(wallTotalElapsed, incrementedAccumulated)

        val isTampered = existing.tamperLocked || wallRollback
        val isExpired = existing.expiredLocked || isTampered || effectiveElapsed >= TrialConstants.TRIAL_DURATION_MS

        val updated = PersistedRecord(
            firstInstallMs = effectiveInstallMs,
            lastSeenWallMs = maxOf(existing.lastSeenWallMs, nowWallMs),
            lastSeenElapsedMs = nowElapsedMs.coerceAtLeast(0L),
            maxAccumulatedElapsedMs = effectiveElapsed.coerceAtMost(TrialConstants.TRIAL_DURATION_MS + 1L),
            expiredLocked = isExpired,
            tamperLocked = isTampered,
        )
        return EvaluationResult(updated, toTrialState(updated, nowWallMs))
    }

    private fun resolveAnchorInstallTime(
        packageFirstInstallMs: Long,
        fallbackNowWallMs: Long,
    ): Long {
        return if (packageFirstInstallMs in 1L..fallbackNowWallMs) {
            packageFirstInstallMs
        } else {
            fallbackNowWallMs
        }
    }

    fun toTrialState(
        record: PersistedRecord,
        nowWallMs: Long,
    ): TrialState {
        val expiresAtMs = record.firstInstallMs + TrialConstants.TRIAL_DURATION_MS
        val remainingMs = if (record.expiredLocked || record.tamperLocked) {
            0L
        } else {
            val byWall = (expiresAtMs - nowWallMs).coerceAtLeast(0L)
            val byElapsed = (TrialConstants.TRIAL_DURATION_MS - record.maxAccumulatedElapsedMs).coerceAtLeast(0L)
            minOf(byWall, byElapsed)
        }
        val expired = record.expiredLocked || record.tamperLocked || remainingMs <= 0L
        val remainingDays = if (expired) {
            0
        } else {
            ceil(remainingMs.toDouble() / TrialConstants.DAY_MS.toDouble())
                .toInt()
                .coerceIn(1, TrialConstants.TRIAL_DURATION_DAYS)
        }
        return TrialState(
            installTimeMs = record.firstInstallMs,
            expiresAtMs = expiresAtMs,
            remainingMs = if (expired) 0L else remainingMs,
            remainingDays = remainingDays,
            isExpired = expired,
            isTampered = record.tamperLocked,
            lastVerifiedAtMs = nowWallMs,
        )
    }
}
