export const MIN_OFFSET_MS = -10_000;
export const MAX_OFFSET_MS = 10_000;
export const STEP_FINE_MS = 100;
export const STEP_COARSE_MS = 500;
export const VOD_DRIFT_RESYNC_THRESHOLD_MS = 350;
export const VOD_SEEK_COOLDOWN_MS = 1_500;
export const MAX_RETRY_ATTEMPTS = 6;
export const STARTUP_WATCHDOG_MS = 8_000;
export const REBUFFER_WATCHDOG_MS = 15_000;
export const MAX_ADDON_STREAM_RENEWALS = 2;
export const STABILITY_RESET_MS = 30_000;

export function clampOffsetMs(offsetMs: number): number {
  return Math.max(MIN_OFFSET_MS, Math.min(MAX_OFFSET_MS, Math.round(offsetMs)));
}

export function formatOffsetAr(offsetMs: number): string {
  const clamped = clampOffsetMs(offsetMs);
  if (clamped === 0) return 'متزامن (0.0 ث)';
  const seconds = (Math.abs(clamped) / 1000).toFixed(1);
  return clamped > 0 ? `تأخير الصوت +${seconds} ث` : `تقديم الصوت -${seconds} ث`;
}

export function targetVodPositionMs(
  videoPositionMs: number,
  offsetMs: number,
  audioDurationMs: number,
): number {
  const target = Math.max(0, Math.max(0, videoPositionMs) - clampOffsetMs(offsetMs));
  return audioDurationMs > 0 ? Math.min(audioDurationMs, target) : target;
}

export function shouldResyncVod(
  videoPositionMs: number,
  audioPositionMs: number,
  offsetMs: number,
  audioDurationMs: number,
  lastSeekElapsedMs: number,
): boolean {
  if (lastSeekElapsedMs < VOD_SEEK_COOLDOWN_MS) return false;
  const target = targetVodPositionMs(videoPositionMs, offsetMs, audioDurationMs);
  return Math.abs(audioPositionMs - target) > VOD_DRIFT_RESYNC_THRESHOLD_MS;
}

export function livePlaybackSpeed(
  videoLiveOffsetMs: number,
  audioLiveOffsetMs: number,
  desiredOffsetMs: number,
  toleranceMs = 180,
): number {
  if (videoLiveOffsetMs < 0 || audioLiveOffsetMs < 0) return 1.0;
  const drift = audioLiveOffsetMs - videoLiveOffsetMs - clampOffsetMs(desiredOffsetMs);
  if (drift > toleranceMs) return 1.02;
  if (drift < -toleranceMs) return 0.98;
  return 1.0;
}

export interface LiveOffsetAdjustment {
  seekTargetMs?: number;
  holdDelayMs: number;
  newAppliedOffsetMs: number;
}

export function computeLiveDeltaAdjustment(params: {
  desiredOffsetMs: number;
  alreadyAppliedOffsetMs: number;
  currentAudioPositionMs: number;
  isSeekable: boolean;
  seekableStartMs: number;
  seekableEndMs: number;
}): LiveOffsetAdjustment {
  const clampedDesired = clampOffsetMs(params.desiredOffsetMs);
  const clampedApplied = clampOffsetMs(params.alreadyAppliedOffsetMs);
  const delta = clampedDesired - clampedApplied;
  if (delta === 0) {
    return { holdDelayMs: 0, newAppliedOffsetMs: clampedApplied };
  }

  if (params.isSeekable && params.seekableEndMs > params.seekableStartMs) {
    const candidate = params.currentAudioPositionMs - delta;
    if (candidate >= params.seekableStartMs && candidate <= params.seekableEndMs) {
      return {
        seekTargetMs: candidate,
        holdDelayMs: 0,
        newAppliedOffsetMs: clampedDesired,
      };
    }
  }

  if (delta > 0) {
    const boundedHold = Math.min(5000, delta);
    return {
      holdDelayMs: boundedHold,
      newAppliedOffsetMs: clampOffsetMs(clampedApplied + boundedHold),
    };
  }

  return { holdDelayMs: 0, newAppliedOffsetMs: clampedApplied };
}

export function backoffDelayMs(attempt: number): number {
  switch (attempt) {
    case 1:
      return 1_000;
    case 2:
      return 2_000;
    case 3:
      return 4_000;
    case 4:
      return 8_000;
    case 5:
      return 16_000;
    default:
      return 30_000;
  }
}
