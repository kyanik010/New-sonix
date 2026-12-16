import Hls from 'hls.js';
import type {
  ExternalAudioChannel,
  ExternalAudioStatus,
  ExternalAudioStreamCandidate,
} from '../types/sonix';
import { isAllowedAudioCandidate } from '../services/addonPolicy';
import { registerStreamProxy } from '../services/sonixApi';
import {
  MAX_ADDON_STREAM_RENEWALS,
  MAX_RETRY_ATTEMPTS,
  REBUFFER_WATCHDOG_MS,
  STABILITY_RESET_MS,
  STARTUP_WATCHDOG_MS,
  backoffDelayMs,
  clampOffsetMs,
  computeLiveDeltaAdjustment,
  livePlaybackSpeed,
  shouldResyncVod,
  targetVodPositionMs,
} from './syncPolicy';
import type { VideoPlayerEngine } from './VideoPlayerEngine';

export interface ExternalAudioSnapshot {
  activeChannel: ExternalAudioChannel | null;
  status: ExternalAudioStatus;
  statusMessage: string | null;
  errorMessage: string | null;
  retryAttempt: number;
  maxRetries: number;
  volumePercent: number;
  loudnessBoostEnabled: boolean;
  syncOffsetMs: number;
  activeSourceLabel: string;
  audioVerified: boolean;
  boostActive: boolean;
}

export class ExternalAudioEngine {
  private audio: HTMLAudioElement;
  private hls: Hls | null = null;
  private audioCtx: AudioContext | null = null;
  private gainNode: GainNode | null = null;
  private mediaSource: MediaElementAudioSourceNode | null = null;
  private gainConnected = false;

  private videoEngine: VideoPlayerEngine;
  private onSnapshot: (snap: ExternalAudioSnapshot) => void;
  private onRenewChannel: ((channel: ExternalAudioChannel) => Promise<ExternalAudioChannel>) | null = null;

  private activeChannel: ExternalAudioChannel | null = null;
  private candidates: ExternalAudioStreamCandidate[] = [];
  private candidateIndex = 0;
  private status: ExternalAudioStatus = 'IDLE';
  private statusMessage: string | null = null;
  private errorMessage: string | null = null;
  private retryAttempt = 0;
  private addonRenewalCount = 0;
  private volumePercent = 100;
  private loudnessBoostEnabled = true;
  private syncOffsetMs = 0;
  private appliedLiveOffsetMs = 0;
  private audioVerified = false;
  private boostActive = false;
  private loadSeq = 0;
  private activeSinceMs: number | null = null;
  private lastVodSeekAtMs = 0;
  private holdResumeTimer: ReturnType<typeof setTimeout> | null = null;
  private startupTimer: ReturnType<typeof setTimeout> | null = null;
  private rebufferTimer: ReturnType<typeof setTimeout> | null = null;
  private retryTimer: ReturnType<typeof setTimeout> | null = null;
  private syncInterval: ReturnType<typeof setInterval> | null = null;
  private holdActive = false;
  private disposed = false;

  constructor(params: {
    videoEngine: VideoPlayerEngine;
    initialVolumePercent: number;
    initialLoudnessBoost: boolean;
    initialOffsetMs: number;
    onRenewChannel?: (channel: ExternalAudioChannel) => Promise<ExternalAudioChannel>;
    onSnapshot: (snap: ExternalAudioSnapshot) => void;
  }) {
    this.videoEngine = params.videoEngine;
    this.volumePercent = Math.max(0, Math.min(100, params.initialVolumePercent));
    this.loudnessBoostEnabled = params.initialLoudnessBoost;
    this.syncOffsetMs = clampOffsetMs(params.initialOffsetMs);
    this.onRenewChannel = params.onRenewChannel ?? null;
    this.onSnapshot = params.onSnapshot;

    this.audio = new Audio();
    this.audio.preload = 'auto';
    this.audio.crossOrigin = 'anonymous';
    this.audio.addEventListener('playing', this.handlePlaying);
    this.audio.addEventListener('waiting', this.handleWaiting);
    this.audio.addEventListener('canplay', this.handleCanPlay);
    this.audio.addEventListener('ended', this.handleEnded);
    this.audio.addEventListener('error', this.handleAudioElementError);

    this.syncInterval = setInterval(this.tickSync, 250);
  }

  async attachChannel(channel: ExternalAudioChannel): Promise<void> {
    if (this.disposed) return;
    this.clearTimers();
    const seq = ++this.loadSeq;

    const allCandidates: ExternalAudioStreamCandidate[] = [
      ...(channel.streamUrl
        ? [
            {
              url: channel.streamUrl,
              httpHeaders: channel.httpHeaders || {},
              containerExtension: channel.containerExtension || '',
              sourceLabel: channel.activeSourceLabel || 'Clean',
            },
          ]
        : []),
      ...(channel.fallbackCandidates || []),
    ].filter(isAllowedAudioCandidate);

    if (allCandidates.length === 0) {
      this.activeChannel = channel;
      this.candidates = [];
      this.status = 'ERROR';
      this.errorMessage = 'لا توجد مصادر Clean أو No-Freeze صالحة لقناة الصوت المحددة حالياً.';
      this.statusMessage = null;
      this.videoEngine.setMutedByExternalAudio(false);
      this.emitSnapshot();
      return;
    }

    this.activeChannel = channel;
    this.candidates = allCandidates;
    this.candidateIndex = 0;
    this.retryAttempt = 0;
    this.addonRenewalCount = 0;
    this.appliedLiveOffsetMs = this.syncOffsetMs;
    this.audioVerified = false;
    this.activeSinceMs = null;
    this.status = 'CONNECTING';
    this.errorMessage = null;
    this.statusMessage = `جارٍ الاتصال بـ ${channel.name}...`;
    // Keep original video audio active while external audio connects!
    this.videoEngine.setMutedByExternalAudio(false);
    this.emitSnapshot();

    await this.playCandidateAtIndex(0, seq);
  }

  private async playCandidateAtIndex(
    index: number,
    seq: number,
    forceProxy = false,
  ): Promise<void> {
    if (this.disposed || seq !== this.loadSeq) return;
    const candidate = this.candidates[index];
    if (!candidate || !isAllowedAudioCandidate(candidate)) {
      this.handleCandidateFailure('لا يوجد مصدر Clean أو No-Freeze متاح.', seq);
      return;
    }

    this.candidateIndex = index;
    this.destroyCurrentAudioPlayback();
    this.audioVerified = false;
    this.status = this.retryAttempt > 0 ? 'RECOVERING' : 'CONNECTING';
    this.statusMessage =
      this.retryAttempt > 0
        ? `إعادة المحاولة (${this.retryAttempt}/${MAX_RETRY_ATTEMPTS}) • ${candidate.sourceLabel}`
        : `تجهيز مصدر ${candidate.sourceLabel}...`;
    this.emitSnapshot();

    this.armStartupWatchdog(seq);

    const hasCustomHeaders = Object.keys(candidate.httpHeaders || {}).length > 0;
    const isHttpOnly = candidate.url.trim().toLowerCase().startsWith('http://');
    const useProxy = forceProxy || hasCustomHeaders || isHttpOnly;

    let targetUrl = candidate.url;
    if (useProxy) {
      try {
        const reg = await registerStreamProxy(candidate.url, candidate.httpHeaders || {});
        if (seq !== this.loadSeq || this.disposed) return;
        targetUrl = reg.proxyUrl;
      } catch {
        this.handleCandidateFailure('تعذر تهيئة مسار الصوت الخارجي.', seq);
        return;
      }
    }

    if (seq !== this.loadSeq || this.disposed) return;

    this.setupWebAudioGainIfSupported();
    this.applyVolumeAndBoost();

    const lowerPath = candidate.url.split('?')[0].toLowerCase();
    const isHls =
      candidate.containerExtension === 'm3u8' ||
      lowerPath.endsWith('.m3u8') ||
      lowerPath.includes('/hls/') ||
      lowerPath.includes('/manifest');

    if (isHls && Hls.isSupported()) {
      const hls = new Hls({
        enableWorker: true,
        lowLatencyMode: true,
        backBufferLength: 15,
        maxBufferLength: 20,
        liveSyncDurationCount: 3,
      });
      this.hls = hls;

      hls.on(Hls.Events.MANIFEST_PARSED, () => {
        if (seq !== this.loadSeq || this.disposed) return;
        this.audio.play().catch(() => {
          this.handleCandidateFailure('تعذر بدء تشغيل الصوت الخارجي تلقائياً.', seq);
        });
      });

      hls.on(Hls.Events.AUDIO_TRACK_LOADED, () => {
        if (hls.audioTracks && hls.audioTracks.length > 0) {
          this.audioVerified = true;
        }
      });

      hls.on(Hls.Events.ERROR, (_evt, data) => {
        if (seq !== this.loadSeq || this.disposed || !data.fatal) return;
        if (!useProxy && data.type === Hls.ErrorTypes.NETWORK_ERROR) {
          void this.playCandidateAtIndex(index, seq, true);
          return;
        }
        if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
          hls.recoverMediaError();
          return;
        }
        const msg = data.response?.code
          ? `فشل مصدر الصوت (HTTP ${data.response.code})`
          : 'تعذر تحميل بث الصوت الخارجي.';
        this.handleCandidateFailure(msg, seq);
      });

      hls.loadSource(targetUrl);
      hls.attachMedia(this.audio);
      return;
    }

    this.audio.src = targetUrl;
    this.audio.load();
    this.audio.play().catch(() => {
      if (!useProxy) {
        void this.playCandidateAtIndex(index, seq, true);
        return;
      }
      this.handleCandidateFailure('تعذر تشغيل صيغة الصوت الخارجي في هذا المتصفح.', seq);
    });
  }

  private setupWebAudioGainIfSupported(): void {
    if (this.gainConnected) return;
    try {
      const AudioCtx = window.AudioContext || (window as unknown as { webkitAudioContext: typeof AudioContext }).webkitAudioContext;
      if (!AudioCtx) return;
      if (!this.audioCtx) {
        this.audioCtx = new AudioCtx();
      }
      if (this.audioCtx.state === 'suspended') {
        void this.audioCtx.resume().catch(() => {});
      }
      if (!this.mediaSource) {
        this.mediaSource = this.audioCtx.createMediaElementSource(this.audio);
      }
      if (!this.gainNode) {
        this.gainNode = this.audioCtx.createGain();
      }
      this.mediaSource.connect(this.gainNode);
      this.gainNode.connect(this.audioCtx.destination);
      this.gainConnected = true;
      this.boostActive = true;
    } catch {
      this.gainConnected = false;
      this.boostActive = false;
    }
  }

  private applyVolumeAndBoost(): void {
    const vol = Math.max(0, Math.min(1, this.volumePercent / 100));
    if (this.gainConnected && this.gainNode) {
      this.audio.volume = 1;
      const boostMultiplier = this.loudnessBoostEnabled ? 1.75 : 1.0; // +5dB ≈ 1.77x
      this.gainNode.gain.value = vol * boostMultiplier;
      this.boostActive = this.loudnessBoostEnabled;
    } else {
      this.audio.volume = vol;
      this.boostActive = false;
    }
  }

  setVolumePercent(percent: number): void {
    this.volumePercent = Math.max(0, Math.min(100, Math.round(percent)));
    this.applyVolumeAndBoost();
    this.emitSnapshot();
  }

  setLoudnessBoost(enabled: boolean): void {
    this.loudnessBoostEnabled = enabled;
    this.applyVolumeAndBoost();
    this.emitSnapshot();
  }

  setSyncOffsetMs(offsetMs: number): void {
    const clamped = clampOffsetMs(offsetMs);
    this.syncOffsetMs = clamped;
    this.applyOffsetAdjustmentIfActive();
    this.emitSnapshot();
  }

  private applyOffsetAdjustmentIfActive(): void {
    if (this.status !== 'ACTIVE' && this.status !== 'BUFFERING') return;
    const videoMetrics = this.videoEngine.getSyncMetrics();
    if (!videoMetrics.isLive && videoMetrics.durationMs > 0) {
      const targetSec =
        targetVodPositionMs(
          videoMetrics.currentTimeMs,
          this.syncOffsetMs,
          Number.isFinite(this.audio.duration) ? this.audio.duration * 1000 : 0,
        ) / 1000;
      if (Number.isFinite(targetSec)) {
        this.audio.currentTime = targetSec;
        this.lastVodSeekAtMs = Date.now();
      }
      return;
    }

    const seekable = this.audio.seekable;
    const isSeekable = Boolean(seekable && seekable.length > 0);
    const seekStartMs = isSeekable ? seekable.start(0) * 1000 : 0;
    const seekEndMs = isSeekable ? seekable.end(seekable.length - 1) * 1000 : 0;
    const adj = computeLiveDeltaAdjustment({
      desiredOffsetMs: this.syncOffsetMs,
      alreadyAppliedOffsetMs: this.appliedLiveOffsetMs,
      currentAudioPositionMs: (this.audio.currentTime || 0) * 1000,
      isSeekable,
      seekableStartMs: seekStartMs,
      seekableEndMs: seekEndMs,
    });

    this.appliedLiveOffsetMs = adj.newAppliedOffsetMs;
    if (adj.seekTargetMs !== undefined) {
      this.audio.currentTime = adj.seekTargetMs / 1000;
      return;
    }

    if (adj.holdDelayMs > 0 && !this.audio.paused) {
      this.holdActive = true;
      this.audio.pause();
      if (this.holdResumeTimer) clearTimeout(this.holdResumeTimer);
      this.holdResumeTimer = setTimeout(() => {
        this.holdActive = false;
        if (!this.disposed && this.activeChannel && this.videoEngine.getSyncMetrics().isPlaying) {
          this.audio.play().catch(() => {});
        }
      }, adj.holdDelayMs);
    }
  }

  detach(keepSnapshot = false): void {
    this.loadSeq++;
    this.clearTimers();
    this.destroyCurrentAudioPlayback();
    this.activeChannel = null;
    this.candidates = [];
    this.candidateIndex = 0;
    this.retryAttempt = 0;
    this.addonRenewalCount = 0;
    this.audioVerified = false;
    this.activeSinceMs = null;
    this.status = 'IDLE';
    this.statusMessage = null;
    this.errorMessage = null;
    // Always restore original video audio immediately!
    this.videoEngine.setMutedByExternalAudio(false);
    if (!keepSnapshot) this.emitSnapshot();
  }

  async retryNow(): Promise<void> {
    if (!this.activeChannel) return;
    await this.attachChannel(this.activeChannel);
  }

  private handlePlaying = () => {
    if (this.disposed || !this.activeChannel) return;
    this.clearWatchdogs();
    this.audioVerified = true;
    this.status = 'ACTIVE';
    this.errorMessage = null;
    const label = this.candidates[this.candidateIndex]?.sourceLabel || this.activeChannel.activeSourceLabel;
    this.statusMessage = `متصل • ${this.activeChannel.name}${label ? ` (${label})` : ''}`;
    if (!this.activeSinceMs) this.activeSinceMs = Date.now();
    // Mute primary video ONLY once external audio is actively playing!
    this.videoEngine.setMutedByExternalAudio(true);
    this.emitSnapshot();
  };

  private handleCanPlay = () => {
    if (this.audioCtx && this.audioCtx.state === 'suspended') {
      void this.audioCtx.resume().catch(() => {});
    }
  };

  private handleWaiting = () => {
    if (this.disposed || !this.activeChannel || this.holdActive) return;
    if (this.status === 'ACTIVE') {
      this.status = 'BUFFERING';
      this.statusMessage = 'جارٍ تخزين الصوت مؤقتاً...';
      this.armRebufferWatchdog(this.loadSeq);
      this.emitSnapshot();
    }
  };

  private handleEnded = () => {
    if (this.disposed || !this.activeChannel) return;
    this.handleCandidateFailure('انتهى تدفق الصوت من المصدر؛ جارٍ التبديل...', this.loadSeq);
  };

  private handleAudioElementError = () => {
    if (this.disposed || !this.activeChannel) return;
    this.handleCandidateFailure('تعذر تشغيل مصدر الصوت الخارجي.', this.loadSeq);
  };

  private handleCandidateFailure(reason: string, seq: number): void {
    if (this.disposed || seq !== this.loadSeq || !this.activeChannel) return;
    this.clearWatchdogs();
    this.activeSinceMs = null;
    // Restore original video audio immediately whenever external audio drops/fails!
    this.videoEngine.setMutedByExternalAudio(false);

    // 1. Rotate to next Clean/NoFreeze candidate
    const nextIdx = this.candidateIndex + 1;
    if (nextIdx < this.candidates.length) {
      void this.playCandidateAtIndex(nextIdx, seq);
      return;
    }

    // 2. Renew fresh stream URLs from addon
    if (this.onRenewChannel && this.addonRenewalCount < MAX_ADDON_STREAM_RENEWALS) {
      this.addonRenewalCount++;
      this.status = 'RECOVERING';
      this.statusMessage = 'تحديث رابط الصوت من الإضافة...';
      this.emitSnapshot();

      const ch = this.activeChannel;
      void this.onRenewChannel(ch)
        .then((renewed) => {
          if (this.disposed || seq !== this.loadSeq) return;
          const freshCandidates: ExternalAudioStreamCandidate[] = [
            ...(renewed.streamUrl
              ? [
                  {
                    url: renewed.streamUrl,
                    httpHeaders: renewed.httpHeaders || {},
                    containerExtension: renewed.containerExtension || '',
                    sourceLabel: renewed.activeSourceLabel || 'Clean',
                  },
                ]
              : []),
            ...(renewed.fallbackCandidates || []),
          ].filter(isAllowedAudioCandidate);

          if (freshCandidates.length > 0) {
            this.activeChannel = renewed;
            this.candidates = freshCandidates;
            void this.playCandidateAtIndex(0, seq);
          } else {
            this.scheduleBackoffRetry(reason, seq);
          }
        })
        .catch(() => {
          this.scheduleBackoffRetry(reason, seq);
        });
      return;
    }

    this.scheduleBackoffRetry(reason, seq);
  }

  private scheduleBackoffRetry(reason: string, seq: number): void {
    if (this.disposed || seq !== this.loadSeq || !this.activeChannel) return;
    if (this.retryAttempt >= MAX_RETRY_ATTEMPTS) {
      this.status = 'ERROR';
      this.errorMessage = reason;
      this.statusMessage = null;
      this.videoEngine.setMutedByExternalAudio(false);
      this.emitSnapshot();
      return;
    }

    this.retryAttempt++;
    const delayMs = backoffDelayMs(this.retryAttempt);
    this.status = 'RECOVERING';
    this.statusMessage = `انقطاع مؤقت — إعادة المحاولة (${this.retryAttempt}/${MAX_RETRY_ATTEMPTS})`;
    this.errorMessage = null;
    this.emitSnapshot();

    if (this.retryTimer) clearTimeout(this.retryTimer);
    this.retryTimer = setTimeout(() => {
      if (this.disposed || seq !== this.loadSeq || !this.activeChannel) return;
      void this.playCandidateAtIndex(0, seq);
    }, delayMs);
  }

  private tickSync = () => {
    if (this.disposed || !this.activeChannel) return;

    if (
      this.status === 'ACTIVE' &&
      this.activeSinceMs &&
      Date.now() - this.activeSinceMs >= STABILITY_RESET_MS &&
      this.retryAttempt > 0
    ) {
      this.retryAttempt = 0;
      this.addonRenewalCount = 0;
    }

    const vMetrics = this.videoEngine.getSyncMetrics();
    if (vMetrics.isPaused && !this.audio.paused && !this.holdActive) {
      this.audio.pause();
      return;
    }
    if (vMetrics.isPlaying && this.audio.paused && !this.holdActive && this.status === 'ACTIVE') {
      this.audio.play().catch(() => {});
    }

    if (this.status !== 'ACTIVE' || this.holdActive) return;

    if (!vMetrics.isLive && vMetrics.durationMs > 0 && Number.isFinite(this.audio.duration)) {
      const audioPosMs = (this.audio.currentTime || 0) * 1000;
      const audioDurMs = this.audio.duration * 1000;
      if (
        shouldResyncVod(
          vMetrics.currentTimeMs,
          audioPosMs,
          this.syncOffsetMs,
          audioDurMs,
          Date.now() - this.lastVodSeekAtMs,
        )
      ) {
        const targetMs = targetVodPositionMs(vMetrics.currentTimeMs, this.syncOffsetMs, audioDurMs);
        this.audio.currentTime = targetMs / 1000;
        this.lastVodSeekAtMs = Date.now();
      }
      if (this.audio.playbackRate !== 1) this.audio.playbackRate = 1;
      return;
    }

    // Live edge drift correction via gentle playbackRate
    if (vMetrics.liveOffsetMs >= 0 && this.audio.seekable && this.audio.seekable.length > 0) {
      const aEnd = this.audio.seekable.end(this.audio.seekable.length - 1);
      const audioLiveOffsetMs = Math.max(0, Math.round((aEnd - this.audio.currentTime) * 1000));
      const rate = livePlaybackSpeed(vMetrics.liveOffsetMs, audioLiveOffsetMs, this.syncOffsetMs);
      if (Math.abs(this.audio.playbackRate - rate) > 0.005) {
        this.audio.playbackRate = rate;
      }
    }
  };

  private armStartupWatchdog(seq: number): void {
    if (this.startupTimer) clearTimeout(this.startupTimer);
    this.startupTimer = setTimeout(() => {
      if (this.status === 'CONNECTING' || this.status === 'RECOVERING') {
        this.handleCandidateFailure('انتهت مهلة بدء تشغيل الصوت الخارجي.', seq);
      }
    }, STARTUP_WATCHDOG_MS);
  }

  private armRebufferWatchdog(seq: number): void {
    if (this.rebufferTimer) clearTimeout(this.rebufferTimer);
    this.rebufferTimer = setTimeout(() => {
      if (this.status === 'BUFFERING') {
        this.handleCandidateFailure('توقف تدفق الصوت الخارجي لفترة طويلة.', seq);
      }
    }, REBUFFER_WATCHDOG_MS);
  }

  private clearWatchdogs(): void {
    if (this.startupTimer) {
      clearTimeout(this.startupTimer);
      this.startupTimer = null;
    }
    if (this.rebufferTimer) {
      clearTimeout(this.rebufferTimer);
      this.rebufferTimer = null;
    }
  }

  private clearTimers(): void {
    this.clearWatchdogs();
    if (this.holdResumeTimer) {
      clearTimeout(this.holdResumeTimer);
      this.holdResumeTimer = null;
    }
    if (this.retryTimer) {
      clearTimeout(this.retryTimer);
      this.retryTimer = null;
    }
    this.holdActive = false;
  }

  private destroyCurrentAudioPlayback(): void {
    if (this.hls) {
      try {
        this.hls.destroy();
      } catch {
        // ignore
      }
      this.hls = null;
    }
    try {
      this.audio.pause();
      this.audio.removeAttribute('src');
      this.audio.load();
    } catch {
      // ignore
    }
  }

  private emitSnapshot(): void {
    if (this.disposed) return;
    const activeLabel =
      this.candidates[this.candidateIndex]?.sourceLabel ||
      this.activeChannel?.activeSourceLabel ||
      '';
    this.onSnapshot({
      activeChannel: this.activeChannel,
      status: this.status,
      statusMessage: this.statusMessage,
      errorMessage: this.errorMessage,
      retryAttempt: this.retryAttempt,
      maxRetries: MAX_RETRY_ATTEMPTS,
      volumePercent: this.volumePercent,
      loudnessBoostEnabled: this.loudnessBoostEnabled,
      syncOffsetMs: this.syncOffsetMs,
      activeSourceLabel: activeLabel,
      audioVerified: this.audioVerified,
      boostActive: this.boostActive,
    });
  }

  dispose(): void {
    this.disposed = true;
    this.detach(true);
    if (this.syncInterval) {
      clearInterval(this.syncInterval);
      this.syncInterval = null;
    }
    this.audio.removeEventListener('playing', this.handlePlaying);
    this.audio.removeEventListener('waiting', this.handleWaiting);
    this.audio.removeEventListener('canplay', this.handleCanPlay);
    this.audio.removeEventListener('ended', this.handleEnded);
    this.audio.removeEventListener('error', this.handleAudioElementError);
    if (this.audioCtx) {
      void this.audioCtx.close().catch(() => {});
      this.audioCtx = null;
    }
  }
}
