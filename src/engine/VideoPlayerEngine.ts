import shaka from 'shaka-player';
import Hls from 'hls.js';
import mpegts from 'mpegts.js';
import type { AddonStreamSource } from '../types/sonix';
import { registerStreamProxy } from '../services/sonixApi';

export type VideoPlaybackPhase =
  | 'idle'
  | 'loading'
  | 'playing'
  | 'paused'
  | 'buffering'
  | 'error';

export type ActivePlaybackBackend = 'shaka' | 'hlsjs' | 'mpegts' | 'native';

export interface VideoSnapshot {
  phase: VideoPlaybackPhase;
  currentTimeSec: number;
  durationSec: number;
  isLive: boolean;
  liveOffsetMs: number;
  isMutedByExternalAudio: boolean;
  volume: number;
  viaProxy: boolean;
  errorMessage: string | null;
  resolutionLabel: string;
  activeEngine?: ActivePlaybackBackend;
}

type StreamTransportFormat = 'dash' | 'hls' | 'mpegts' | 'flv' | 'mp4' | 'unknown';

let shakaPolyfillsInstalled = false;
function ensureShakaPolyfills(): void {
  if (shakaPolyfillsInstalled || typeof window === 'undefined') return;
  try {
    shaka.polyfill.installAll();
    shakaPolyfillsInstalled = true;
  } catch {
    // ignore polyfill failures on restricted environments
  }
}

function detectStreamFormat(source: AddonStreamSource): StreamTransportFormat {
  const ext = (source.detectedExtension || '').trim().toLowerCase();
  const cleanPath = source.url.split('?')[0].toLowerCase();
  const fullLower = source.url.toLowerCase();

  if (ext === 'mpd' || cleanPath.endsWith('.mpd') || fullLower.includes('.mpd?')) {
    return 'dash';
  }
  if (ext === 'flv' || cleanPath.endsWith('.flv')) {
    return 'flv';
  }
  if (ext === 'ts' || cleanPath.endsWith('.ts')) {
    return 'mpegts';
  }
  if (
    ext === 'm3u8' ||
    cleanPath.endsWith('.m3u8') ||
    cleanPath.includes('/hls/') ||
    cleanPath.includes('/manifest') ||
    fullLower.includes('.m3u8?')
  ) {
    return 'hls';
  }
  if (ext === 'mp4' || cleanPath.endsWith('.mp4') || cleanPath.endsWith('.webm')) {
    return 'mp4';
  }
  return 'unknown';
}

export class VideoPlayerEngine {
  private video: HTMLVideoElement | null = null;
  private shakaPlayer: shaka.Player | null = null;
  private hls: Hls | null = null;
  private mpegtsPlayer: mpegts.Player | null = null;

  private onSnapshot: (snap: VideoSnapshot) => void;
  private currentSource: AddonStreamSource | null = null;
  private mutedByExternal = false;
  private userVolume = 1;
  private usingProxy = false;
  private proxyToken = '';
  private proxyOriginUrl = '';
  private proxyFallbackAttempted = false;
  private hlsJsFallbackAttempted = false;
  private activeEngine: ActivePlaybackBackend = 'shaka';
  private disposed = false;
  private phase: VideoPlaybackPhase = 'idle';
  private errorMessage: string | null = null;
  private resolutionLabel = '';
  private loadSeq = 0;

  constructor(onSnapshot: (snap: VideoSnapshot) => void) {
    this.onSnapshot = onSnapshot;
    ensureShakaPolyfills();
  }

  attachElement(el: HTMLVideoElement | null): void {
    if (this.video === el) return;
    this.detachElementEvents();
    this.video = el;
    if (el) {
      el.playsInline = true;
      el.muted = this.mutedByExternal;
      el.volume = this.mutedByExternal ? 0 : this.userVolume;
      el.addEventListener('playing', this.handlePlaying);
      el.addEventListener('pause', this.handlePause);
      el.addEventListener('waiting', this.handleWaiting);
      el.addEventListener('timeupdate', this.handleTimeUpdate);
      el.addEventListener('loadedmetadata', this.handleMetadata);
      el.addEventListener('error', this.handleNativeError);
    }
  }

  private detachElementEvents(): void {
    if (!this.video) return;
    this.video.removeEventListener('playing', this.handlePlaying);
    this.video.removeEventListener('pause', this.handlePause);
    this.video.removeEventListener('waiting', this.handleWaiting);
    this.video.removeEventListener('timeupdate', this.handleTimeUpdate);
    this.video.removeEventListener('loadedmetadata', this.handleMetadata);
    this.video.removeEventListener('error', this.handleNativeError);
  }

  async loadSource(
    source: AddonStreamSource,
    options: { forceProxy?: boolean; preferredBackend?: ActivePlaybackBackend } = {},
  ): Promise<void> {
    if (this.disposed || !this.video) return;
    const seq = ++this.loadSeq;
    const isFreshSource = !options.preferredBackend && !options.forceProxy;

    this.currentSource = source;
    this.errorMessage = null;
    this.resolutionLabel = '';
    this.phase = 'loading';
    if (isFreshSource) {
      this.proxyFallbackAttempted = false;
      this.hlsJsFallbackAttempted = false;
    } else if (options.forceProxy) {
      this.proxyFallbackAttempted = true;
    }
    this.emitSnapshot();

    await this.destroyActiveEngines();
    if (seq !== this.loadSeq || this.disposed || !this.video) return;

    const hasCustomHeaders = Object.keys(source.headers || {}).length > 0;
    const needsProxy =
      Boolean(options.forceProxy) ||
      Boolean(source.notWebReady) ||
      hasCustomHeaders ||
      source.url.trim().toLowerCase().startsWith('http://');

    let targetUrl = source.url.trim();
    this.usingProxy = false;
    this.proxyToken = '';
    this.proxyOriginUrl = source.url.trim();

    if (needsProxy) {
      try {
        const reg = await registerStreamProxy(source.url, source.headers || {});
        if (seq !== this.loadSeq || this.disposed) return;
        targetUrl = reg.proxyUrl;
        this.proxyToken = reg.token;
        this.usingProxy = true;
      } catch (err) {
        if (seq !== this.loadSeq || this.disposed) return;
        this.phase = 'error';
        this.errorMessage =
          err instanceof Error ? err.message : 'تعذر تهيئة مسار بث الفيديو.';
        this.emitSnapshot();
        return;
      }
    }

    if (seq !== this.loadSeq || this.disposed || !this.video) return;

    const format = detectStreamFormat(source);
    const backend = this.chooseBackend(format, options.preferredBackend);
    this.activeEngine = backend;

    if (backend === 'mpegts') {
      this.startMpegTs(targetUrl, format === 'flv' ? 'flv' : 'mpegts', seq);
      return;
    }

    if (backend === 'shaka') {
      await this.startShaka(targetUrl, format, seq);
      return;
    }

    if (backend === 'hlsjs') {
      this.startHlsJs(targetUrl, seq);
      return;
    }

    this.startNativeVideo(targetUrl, seq);
  }

  private chooseBackend(
    format: StreamTransportFormat,
    override?: ActivePlaybackBackend,
  ): ActivePlaybackBackend {
    if (override) return override;

    if ((format === 'mpegts' || format === 'flv') && mpegts.isSupported()) {
      return 'mpegts';
    }

    if (format === 'mp4') {
      return 'native';
    }

    // Native Apple Safari / iOS / WebKit HLS when MSE is unavailable
    const hasMse =
      typeof window !== 'undefined' &&
      ('MediaSource' in window || 'ManagedMediaSource' in window);
    if (!hasMse) {
      return 'native';
    }

    if ((format === 'dash' || format === 'hls' || format === 'unknown') && shaka.Player.isBrowserSupported()) {
      return 'shaka';
    }

    if (Hls.isSupported()) {
      return 'hlsjs';
    }

    return 'native';
  }

  private async startShaka(
    targetUrl: string,
    format: StreamTransportFormat,
    seq: number,
  ): Promise<void> {
    if (!this.video || seq !== this.loadSeq || this.disposed) return;

    const player = new shaka.Player();
    this.shakaPlayer = player;

    player.configure({
      mediaSource: {
        transmuxWorkerUrl: '/workers/shaka-player.transmuxer-worker.js',
      },
      streaming: {
        lowLatencyMode: true,
        rebufferingGoal: 1.5,
        bufferingGoal: 16,
        bufferBehind: 25,
        allowMediaSourceRecoveries: true,
        gapDetectionThreshold: 0.3,
        stallEnabled: true,
        stallThreshold: 1.0,
        stallSkip: 0.1,
        fallbackToNativeHlsOnMseError: true,
        retryParameters: {
          maxAttempts: 4,
          baseDelay: 500,
          backoffFactor: 1.5,
          fuzzFactor: 0.2,
          timeout: 15000,
        },
      },
      manifest: {
        retryParameters: {
          maxAttempts: 3,
          baseDelay: 500,
          backoffFactor: 1.5,
          fuzzFactor: 0.2,
          timeout: 12000,
        },
      },
    });

    if (this.usingProxy && this.proxyToken) {
      const token = this.proxyToken;
      const originBase = this.proxyOriginUrl;
      const netEngine = player.getNetworkingEngine();
      netEngine?.registerRequestFilter((_type, request) => {
        if (!request.uris || request.uris.length === 0) return;
        request.uris = request.uris.map((uri) => {
          if (uri.includes('/api/stream/proxy')) return uri;
          try {
            const parsed = new URL(uri, window.location.origin);
            // If Shaka resolved a relative segment against window.location.origin, map back onto upstream originBase
            const upstreamUrl =
              parsed.origin === window.location.origin
                ? new URL(`${parsed.pathname.replace(/^\/+/, '')}${parsed.search}`, originBase).toString()
                : parsed.toString();
            return `${window.location.origin}/api/stream/proxy?t=${encodeURIComponent(token)}&u=${encodeURIComponent(upstreamUrl)}`;
          } catch {
            return uri;
          }
        });
      });
    }

    const updateShakaQuality = () => {
      if (seq !== this.loadSeq || this.disposed) return;
      try {
        const tracks = player.getVariantTracks();
        const active = tracks.find((t) => t.active);
        if (active?.height) {
          this.resolutionLabel = `${active.height}p`;
          this.emitSnapshot();
        }
      } catch {
        // ignore
      }
    };

    player.addEventListener('trackschanged', updateShakaQuality);
    player.addEventListener('adaptation', updateShakaQuality);
    player.addEventListener('buffering', (evt) => {
      if (seq !== this.loadSeq || this.disposed) return;
      const isBuf = Boolean((evt as unknown as { buffering?: boolean }).buffering);
      if (isBuf && this.phase !== 'error') {
        this.phase = 'buffering';
        this.emitSnapshot();
      }
    });

    player.addEventListener('error', (evt) => {
      if (seq !== this.loadSeq || this.disposed) return;
      const detail = (evt as unknown as { detail?: shaka.util.Error }).detail;
      if (detail && detail.severity === shaka.util.Error.Severity.RECOVERABLE) return;
      void this.handleShakaFailure(detail, format, seq);
    });

    try {
      await player.attach(this.video);
      if (seq !== this.loadSeq || this.disposed || !this.video) return;

      const mimeHint =
        format === 'dash'
          ? 'application/dash+xml'
          : format === 'hls'
            ? 'application/x-mpegURL'
            : undefined;

      await player.load(targetUrl, null, mimeHint);
      if (seq !== this.loadSeq || this.disposed || !this.video) return;

      updateShakaQuality();
      this.video.muted = this.mutedByExternal;
      this.video.volume = this.mutedByExternal ? 0 : this.userVolume;
      this.video.play().catch(() => {
        if (this.video && !this.mutedByExternal && seq === this.loadSeq) {
          this.phase = 'paused';
          this.emitSnapshot();
        }
      });
    } catch (err) {
      if (seq !== this.loadSeq || this.disposed) return;
      await this.handleShakaFailure(err as shaka.util.Error, format, seq);
    }
  }

  private async handleShakaFailure(
    err: shaka.util.Error | unknown,
    format: StreamTransportFormat,
    seq: number,
  ): Promise<void> {
    if (seq !== this.loadSeq || this.disposed || !this.currentSource) return;

    // 1. If direct playback failed (likely CORS/403/headers), switch to proxy first
    if (!this.usingProxy && !this.proxyFallbackAttempted) {
      this.proxyFallbackAttempted = true;
      await this.loadSource(this.currentSource, { forceProxy: true });
      return;
    }

    // 2. For HLS or unknown live TS streams, fall back to HLS.js (lenient live MPEG-TS parser)
    if (format !== 'dash' && !this.hlsJsFallbackAttempted && Hls.isSupported()) {
      this.hlsJsFallbackAttempted = true;
      await this.loadSource(this.currentSource, {
        forceProxy: this.usingProxy,
        preferredBackend: 'hlsjs',
      });
      return;
    }

    const code = (err as { code?: number })?.code;
    this.phase = 'error';
    this.errorMessage = code
      ? `تعذر تشغيل البث عبر المحرك (رمز ${code})؛ جرّب مصدراً آخر من القائمة.`
      : 'تعذر تحميل بث الفيديو في المتصفح؛ جرّب مصدراً آخر أو التبديل لبروكسي الخادم.';
    this.emitSnapshot();
  }

  private startHlsJs(targetUrl: string, seq: number): void {
    if (!this.video || seq !== this.loadSeq || this.disposed) return;

    const hls = new Hls({
      enableWorker: true,
      lowLatencyMode: true,
      backBufferLength: 30,
      maxBufferLength: 24,
      liveSyncDurationCount: 3,
      manifestLoadingMaxRetry: 4,
      fragLoadingMaxRetry: 4,
      levelLoadingMaxRetry: 4,
    });
    this.hls = hls;

    hls.on(Hls.Events.MANIFEST_PARSED, (_evt, data) => {
      if (seq !== this.loadSeq || !this.video) return;
      const firstLevel = data.levels?.[0];
      if (firstLevel?.height) {
        this.resolutionLabel = `${firstLevel.height}p`;
      }
      this.video.muted = this.mutedByExternal;
      this.video.volume = this.mutedByExternal ? 0 : this.userVolume;
      this.video.play().catch(() => {
        if (this.video && !this.mutedByExternal) {
          this.phase = 'paused';
          this.emitSnapshot();
        }
      });
    });

    hls.on(Hls.Events.LEVEL_SWITCHED, (_evt, data) => {
      const level = hls.levels?.[data.level];
      if (level?.height) {
        this.resolutionLabel = `${level.height}p`;
        this.emitSnapshot();
      }
    });

    hls.on(Hls.Events.ERROR, (_evt, data) => {
      if (seq !== this.loadSeq || this.disposed || !data.fatal) return;

      if (!this.usingProxy && !this.proxyFallbackAttempted && this.currentSource) {
        this.proxyFallbackAttempted = true;
        void this.loadSource(this.currentSource, {
          forceProxy: true,
          preferredBackend: 'hlsjs',
        });
        return;
      }

      if (data.type === Hls.ErrorTypes.MEDIA_ERROR) {
        hls.recoverMediaError();
        return;
      }

      // If HLS.js fails because stream is actually raw continuous MPEG-TS (not #EXTM3U), try mpegts.js
      if (
        data.details === Hls.ErrorDetails.MANIFEST_PARSING_ERROR &&
        mpegts.isSupported() &&
        this.currentSource
      ) {
        void this.loadSource(this.currentSource, {
          forceProxy: this.usingProxy,
          preferredBackend: 'mpegts',
        });
        return;
      }

      this.phase = 'error';
      this.errorMessage = data.response?.code
        ? `تعذر تشغيل البث من الخادم (HTTP ${data.response.code})`
        : 'تعذر تحميل بث الفيديو في المتصفح (قد يكون الترميز أو الخادم غير مدعوم).';
      this.emitSnapshot();
    });

    hls.loadSource(targetUrl);
    hls.attachMedia(this.video);
  }

  private startMpegTs(
    targetUrl: string,
    type: 'mpegts' | 'flv',
    seq: number,
  ): void {
    if (!this.video || seq !== this.loadSeq || this.disposed) return;

    const absUrl = targetUrl.startsWith('/')
      ? `${window.location.origin}${targetUrl}`
      : targetUrl;

    const player = mpegts.createPlayer(
      {
        type,
        isLive: true,
        url: absUrl,
      },
      {
        enableWorker: true,
        liveBufferLatencyChasing: true,
        liveBufferLatencyMaxLatency: 3.5,
        liveBufferLatencyMinRemain: 0.8,
      },
    );
    this.mpegtsPlayer = player;

    player.on(mpegts.Events.ERROR, (_errType, _errDetail, info) => {
      if (seq !== this.loadSeq || this.disposed) return;
      if (!this.usingProxy && !this.proxyFallbackAttempted && this.currentSource) {
        this.proxyFallbackAttempted = true;
        void this.loadSource(this.currentSource, {
          forceProxy: true,
          preferredBackend: 'mpegts',
        });
        return;
      }
      this.phase = 'error';
      this.errorMessage = info?.msg
        ? `تعذر تشغيل بث MPEG-TS: ${info.msg}`
        : 'تعذر تشغيل بث MPEG-TS المباشر في المتصفح.';
      this.emitSnapshot();
    });

    player.attachMediaElement(this.video);
    player.load();
    this.video.muted = this.mutedByExternal;
    this.video.volume = this.mutedByExternal ? 0 : this.userVolume;
    Promise.resolve(player.play()).catch(() => {
      if (this.video && !this.mutedByExternal && seq === this.loadSeq) {
        this.phase = 'paused';
        this.emitSnapshot();
      }
    });
  }

  private startNativeVideo(targetUrl: string, seq: number): void {
    if (!this.video || seq !== this.loadSeq || this.disposed) return;
    this.video.src = targetUrl;
    this.video.load();
    this.video.muted = this.mutedByExternal;
    this.video.volume = this.mutedByExternal ? 0 : this.userVolume;
    this.video.play().catch(() => {
      if (this.video && seq === this.loadSeq) {
        this.phase = 'paused';
        this.emitSnapshot();
      }
    });
  }

  setMutedByExternalAudio(muted: boolean): void {
    this.mutedByExternal = muted;
    if (this.video) {
      this.video.muted = muted;
      this.video.volume = muted ? 0 : this.userVolume;
    }
    this.emitSnapshot();
  }

  setUserVolume(vol01: number): void {
    this.userVolume = Math.max(0, Math.min(1, vol01));
    if (this.video && !this.mutedByExternal) {
      this.video.volume = this.userVolume;
    }
    this.emitSnapshot();
  }

  togglePlayPause(): void {
    if (!this.video) return;
    if (this.video.paused) {
      this.video.play().catch(() => {});
    } else {
      this.video.pause();
    }
  }

  seekToSec(sec: number): void {
    if (!this.video || !Number.isFinite(this.video.duration)) return;
    this.video.currentTime = Math.max(0, Math.min(this.video.duration, sec));
  }

  getVideoElement(): HTMLVideoElement | null {
    return this.video;
  }

  getSyncMetrics(): {
    isPlaying: boolean;
    isPaused: boolean;
    currentTimeMs: number;
    durationMs: number;
    isLive: boolean;
    liveOffsetMs: number;
  } {
    const v = this.video;
    if (!v) {
      return {
        isPlaying: false,
        isPaused: true,
        currentTimeMs: 0,
        durationMs: 0,
        isLive: true,
        liveOffsetMs: -1,
      };
    }

    if (this.shakaPlayer) {
      try {
        const isLive = this.shakaPlayer.isLive();
        const seekRange = this.shakaPlayer.seekRange();
        const hasValidRange = Number.isFinite(seekRange.end) && seekRange.end > seekRange.start;
        const durationSec = isLive ? Infinity : v.duration;
        const liveOffsetMs =
          isLive && hasValidRange
            ? Math.max(0, Math.round((seekRange.end - v.currentTime) * 1000))
            : -1;
        return {
          isPlaying: !v.paused && !v.ended && v.readyState >= 2,
          isPaused: v.paused,
          currentTimeMs: Math.round((v.currentTime || 0) * 1000),
          durationMs:
            !isLive && Number.isFinite(durationSec) && durationSec > 0
              ? Math.round(durationSec * 1000)
              : 0,
          isLive,
          liveOffsetMs,
        };
      } catch {
        // fall through to HTMLMediaElement metrics
      }
    }

    const durationSec = v.duration;
    const isFiniteDur =
      Number.isFinite(durationSec) && durationSec > 0 && durationSec < 86400 * 7;
    const isLive =
      !isFiniteDur || (v.seekable?.length ?? 0) === 0 || durationSec === Infinity;
    let liveOffsetMs = -1;
    if (isLive && v.seekable && v.seekable.length > 0) {
      const endSec = v.seekable.end(v.seekable.length - 1);
      liveOffsetMs = Math.max(0, Math.round((endSec - v.currentTime) * 1000));
    }
    return {
      isPlaying: !v.paused && !v.ended && v.readyState >= 2,
      isPaused: v.paused,
      currentTimeMs: Math.round((v.currentTime || 0) * 1000),
      durationMs: isFiniteDur ? Math.round(durationSec * 1000) : 0,
      isLive,
      liveOffsetMs,
    };
  }

  private handlePlaying = () => {
    this.phase = 'playing';
    this.errorMessage = null;
    this.emitSnapshot();
  };

  private handlePause = () => {
    if (this.phase !== 'error' && this.phase !== 'idle') {
      this.phase = 'paused';
      this.emitSnapshot();
    }
  };

  private handleWaiting = () => {
    if (this.phase !== 'error') {
      this.phase = 'buffering';
      this.emitSnapshot();
    }
  };

  private handleTimeUpdate = () => {
    this.emitSnapshot();
  };

  private handleMetadata = () => {
    if (this.video?.videoHeight && !this.resolutionLabel) {
      this.resolutionLabel = `${this.video.videoHeight}p`;
    }
    this.emitSnapshot();
  };

  private handleNativeError = () => {
    if (this.shakaPlayer || this.hls || this.mpegtsPlayer) {
      // Handled by active engine error listener
      return;
    }
    if (!this.usingProxy && !this.proxyFallbackAttempted && this.currentSource) {
      this.proxyFallbackAttempted = true;
      void this.loadSource(this.currentSource, { forceProxy: true });
      return;
    }
    this.phase = 'error';
    this.errorMessage =
      'تعذر تشغيل بث الفيديو مباشرة في المتصفح؛ جرّب مصدراً آخر من القائمة.';
    this.emitSnapshot();
  };

  private emitSnapshot(): void {
    if (this.disposed) return;
    const metrics = this.getSyncMetrics();
    this.onSnapshot({
      phase: this.phase,
      currentTimeSec: metrics.currentTimeMs / 1000,
      durationSec: metrics.durationMs / 1000,
      isLive: metrics.isLive,
      liveOffsetMs: metrics.liveOffsetMs,
      isMutedByExternalAudio: this.mutedByExternal,
      volume: this.userVolume,
      viaProxy: this.usingProxy,
      errorMessage: this.errorMessage,
      resolutionLabel: this.resolutionLabel,
      activeEngine: this.activeEngine,
    });
  }

  private async destroyActiveEngines(): Promise<void> {
    if (this.shakaPlayer) {
      const p = this.shakaPlayer;
      this.shakaPlayer = null;
      try {
        await p.unload();
        await p.destroy();
      } catch {
        // ignore cleanup error
      }
    }
    if (this.hls) {
      try {
        this.hls.destroy();
      } catch {
        // ignore
      }
      this.hls = null;
    }
    if (this.mpegtsPlayer) {
      try {
        this.mpegtsPlayer.pause();
        this.mpegtsPlayer.unload();
        this.mpegtsPlayer.detachMediaElement();
        this.mpegtsPlayer.destroy();
      } catch {
        // ignore
      }
      this.mpegtsPlayer = null;
    }
    if (this.video) {
      try {
        this.video.removeAttribute('src');
        this.video.load();
      } catch {
        // ignore
      }
    }
  }

  dispose(): void {
    this.disposed = true;
    this.loadSeq++;
    void this.destroyActiveEngines();
    this.detachElementEvents();
    this.video = null;
  }
}
