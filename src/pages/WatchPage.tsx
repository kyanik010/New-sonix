import React, { useEffect, useRef, useState } from 'react';
import {
  AlertCircle,
  ArrowRight,
  ChevronLeft,
  ChevronRight,
  Headphones,
  Heart,
  Loader2,
  Maximize2,
  Minimize2,
  Pause,
  Play,
  RefreshCw,
  Volume2,
  VolumeX,
} from 'lucide-react';
import type {
  AddonStreamSource,
  AudioBrandFilter,
  ExternalAudioChannel,
  ExternalAudioStatus,
  SportsChannelItem,
} from '../types/sonix';
import type { VideoSnapshot } from '../engine/VideoPlayerEngine';
import { formatOffsetAr } from '../engine/syncPolicy';
import {
  BroadcastControlDeck,
  type BroadcastDockTab,
} from '../components/BroadcastControlDeck';
import arenaBackdropImg from '../assets/images/arena_channel_backdrop_1797456402478.jpg';

interface WatchPageProps {
  channel: SportsChannelItem;
  isFavorite: boolean;
  streams: AddonStreamSource[];
  activeStreamIndex: number;
  isLoadingStreams: boolean;
  streamError: string | null;
  videoSnapshot: VideoSnapshot;
  externalAudio: {
    activeChannel: ExternalAudioChannel | null;
    status: ExternalAudioStatus;
    statusMessage: string | null;
    errorMessage: string | null;
    syncOffsetMs: number;
    activeSourceLabel: string;
    volumePercent: number;
    loudnessBoostEnabled: boolean;
    boostActive: boolean;
  };
  audioAddonState: {
    addonName: string | null;
    addonInstalled: boolean;
    addonEnabled: boolean;
    isLoadingCatalog: boolean;
    catalogError: string | null;
    channels: ExternalAudioChannel[];
    searchQuery: string;
    brandFilter: AudioBrandFilter;
  };
  relatedChannels: SportsChannelItem[];
  onAttachVideoRef: (el: HTMLVideoElement | null) => void;
  onSelectStream: (index: number) => void;
  onReloadStreams: () => void;
  onTogglePlayPause: () => void;
  onVideoVolumeChange: (vol01: number) => void;
  onEnsureAudioCatalogLoaded: () => void;
  onRefreshAudioCatalog: () => void;
  onAudioSearchChange: (q: string) => void;
  onBrandFilterChange: (f: AudioBrandFilter) => void;
  onSelectAudioChannel: (ch: ExternalAudioChannel) => void;
  onDetachExternalAudio: () => void;
  onRetryExternalAudio: () => void;
  onAudioVolumeChange: (vol: number) => void;
  onToggleAudioBoost: (enabled: boolean) => void;
  onQuickOffsetChange: (offsetMs: number) => void;
  onToggleFavorite: (key: string) => void;
  onPlayRelated: (item: SportsChannelItem) => void;
  onBack: () => void;
}

export const WatchPage: React.FC<WatchPageProps> = ({
  channel,
  isFavorite,
  streams,
  activeStreamIndex,
  isLoadingStreams,
  streamError,
  videoSnapshot,
  externalAudio,
  audioAddonState,
  relatedChannels,
  onAttachVideoRef,
  onSelectStream,
  onReloadStreams,
  onTogglePlayPause,
  onVideoVolumeChange,
  onEnsureAudioCatalogLoaded,
  onRefreshAudioCatalog,
  onAudioSearchChange,
  onBrandFilterChange,
  onSelectAudioChannel,
  onDetachExternalAudio,
  onRetryExternalAudio,
  onAudioVolumeChange,
  onToggleAudioBoost,
  onQuickOffsetChange,
  onToggleFavorite,
  onPlayRelated,
  onBack,
}) => {
  const stageRef = useRef<HTMLDivElement | null>(null);
  const videoElRef = useRef<HTMLVideoElement | null>(null);
  const deckSectionRef = useRef<HTMLDivElement | null>(null);

  const [controlsVisible, setControlsVisible] = useState(true);
  const [isFullscreen, setIsFullscreen] = useState(false);
  const [dockTab, setDockTab] = useState<BroadcastDockTab>('audio');
  const [logoFailed, setLogoFailed] = useState(false);

  useEffect(() => {
    setLogoFailed(false);
  }, [channel.key]);

  useEffect(() => {
    onAttachVideoRef(videoElRef.current);
    return () => onAttachVideoRef(null);
  }, [onAttachVideoRef]);

  // Automatically hydrate Audio Addons list inside integrated commentary dock
  useEffect(() => {
    onEnsureAudioCatalogLoaded();
  }, [onEnsureAudioCatalogLoaded]);

  useEffect(() => {
    const onFsChange = () => {
      setIsFullscreen(Boolean(document.fullscreenElement));
    };
    document.addEventListener('fullscreenchange', onFsChange);
    return () => document.removeEventListener('fullscreenchange', onFsChange);
  }, []);

  const handleFullscreen = () => {
    const target = stageRef.current;
    if (!target) return;
    if (document.fullscreenElement) {
      void document.exitFullscreen().catch(() => {});
    } else {
      void target.requestFullscreen().catch(() => {});
    }
  };

  const zapChannel = (direction: -1 | 1) => {
    if (relatedChannels.length === 0) return;
    const idx = relatedChannels.findIndex((c) => c.key === channel.key);
    if (idx < 0) {
      onPlayRelated(relatedChannels[0]);
      return;
    }
    const nextIdx = (idx + direction + relatedChannels.length) % relatedChannels.length;
    onPlayRelated(relatedChannels[nextIdx]);
  };

  // TV Remote & Keyboard Controls
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const isInput =
        target?.tagName === 'INPUT' ||
        target?.tagName === 'TEXTAREA' ||
        target?.tagName === 'SELECT';
      if (isInput) return;

      if (e.key === 'f' || e.key === 'F') {
        e.preventDefault();
        handleFullscreen();
      } else if (e.key === 'k' || e.key === 'K' || e.key === 'MediaPlayPause') {
        e.preventDefault();
        onTogglePlayPause();
      } else if (e.key === 'm' || e.key === 'M') {
        e.preventDefault();
        onVideoVolumeChange(videoSnapshot.volume > 0 ? 0 : 1);
      } else if (e.key === 'PageUp' || e.key === 'ChannelUp') {
        e.preventDefault();
        zapChannel(-1);
      } else if (e.key === 'PageDown' || e.key === 'ChannelDown') {
        e.preventDefault();
        zapChannel(1);
      } else if (e.key === 'Escape' && !document.fullscreenElement) {
        onBack();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  });

  const isExternalAudioAttached =
    Boolean(externalAudio.activeChannel) && externalAudio.status !== 'IDLE';

  const engineLabel =
    videoSnapshot.activeEngine === 'shaka'
      ? 'Shaka Engine'
      : videoSnapshot.activeEngine === 'mpegts'
        ? 'MPEG-TS Engine'
        : videoSnapshot.activeEngine === 'hlsjs'
          ? 'HLS Engine'
          : 'Native';

  return (
    <div className="space-y-4 pb-8">
      {/* Studio Top Bar */}
      <div className="flex flex-wrap items-center justify-between gap-3 border-b border-white/8 pb-3">
        <div className="flex min-w-0 items-center gap-3">
          <button
            type="button"
            onClick={onBack}
            className="tv-focus flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-white/10 bg-[#0A1424] text-slate-200 transition-colors hover:border-white/25 hover:text-white"
            aria-label="العودة إلى الدليل"
          >
            <ArrowRight className="h-5 w-5" />
          </button>

          {channel.logo && !logoFailed && (
            <div className="hidden h-10 w-14 shrink-0 items-center justify-center rounded-lg border border-white/10 bg-[#0A1424] p-1 sm:flex">
              <img
                src={channel.logo}
                alt={channel.name}
                referrerPolicy="no-referrer"
                onError={() => setLogoFailed(true)}
                className="h-full w-full object-contain"
              />
            </div>
          )}

          <div className="min-w-0">
            <h1 className="truncate text-base font-extrabold text-white md:text-xl">
              {channel.name}
            </h1>
            <div className="flex items-center gap-2 text-xs text-slate-400">
              <span className="font-bold text-red-400">مباشر</span>
              <span aria-hidden="true">·</span>
              <span className="truncate">{channel.addonName}</span>
              <span aria-hidden="true">·</span>
              <span className="truncate">{channel.catalogName}</span>
              {videoSnapshot.resolutionLabel && (
                <>
                  <span aria-hidden="true">·</span>
                  <span className="font-bold text-slate-200 tabular-nums">
                    {videoSnapshot.resolutionLabel}
                  </span>
                </>
              )}
            </div>
          </div>
        </div>

        <div className="flex shrink-0 items-center gap-2">
          <button
            type="button"
            onClick={() => zapChannel(-1)}
            className="tv-focus hidden h-10 items-center gap-1 rounded-lg border border-white/10 bg-[#0A1424] px-2.5 text-xs font-semibold text-slate-300 hover:border-white/25 hover:text-white sm:flex"
            title="القناة السابقة (PageUp)"
          >
            <ChevronRight className="h-4 w-4" />
            <span>السابقة</span>
          </button>
          <button
            type="button"
            onClick={() => zapChannel(1)}
            className="tv-focus hidden h-10 items-center gap-1 rounded-lg border border-white/10 bg-[#0A1424] px-2.5 text-xs font-semibold text-slate-300 hover:border-white/25 hover:text-white sm:flex"
            title="القناة التالية (PageDown)"
          >
            <span>التالية</span>
            <ChevronLeft className="h-4 w-4" />
          </button>

          <button
            type="button"
            onClick={() => onToggleFavorite(channel.key)}
            className="tv-focus flex h-10 items-center gap-1.5 rounded-lg border border-white/10 bg-[#0A1424] px-3 text-xs font-bold text-slate-200 transition-colors hover:border-white/25"
            aria-label={isFavorite ? 'إزالة من المفضلة' : 'إضافة للمفضلة'}
          >
            <Heart className={`h-4 w-4 ${isFavorite ? 'fill-rose-500 text-rose-500' : ''}`} />
            <span className="hidden md:inline">{isFavorite ? 'في المفضلة' : 'مفضلة'}</span>
          </button>
        </div>
      </div>

      {/* Main Cinema Stage + Docked Commentary & Source Workspace */}
      <div className="grid gap-4 lg:grid-cols-[minmax(0,1fr)_390px] xl:grid-cols-[minmax(0,1fr)_420px] lg:items-start">
        {/* Left/Primary Column: Hero 16:9 Cinema Video Viewport + Quick Control Strip */}
        <div className="space-y-3">
          <div
            ref={stageRef}
            onMouseEnter={() => setControlsVisible(true)}
            onClick={() => setControlsVisible((v) => !v)}
            className="group relative aspect-video w-full overflow-hidden rounded-xl border border-white/12 bg-black shadow-2xl"
          >
            {/* Atmospheric Arena Fallback Behind Video */}
            {videoSnapshot.phase !== 'playing' && (
              <img
                src={channel.poster || arenaBackdropImg}
                alt=""
                aria-hidden="true"
                referrerPolicy="no-referrer"
                className="pointer-events-none absolute inset-0 h-full w-full object-cover opacity-35"
              />
            )}

            <video
              ref={videoElRef}
              playsInline
              className="relative z-10 h-full w-full object-contain"
            />

            {/* Loading / Buffering Overlay */}
            {(isLoadingStreams ||
              videoSnapshot.phase === 'loading' ||
              videoSnapshot.phase === 'buffering') && (
              <div className="pointer-events-none absolute inset-0 z-20 flex flex-col items-center justify-center gap-2.5 bg-black/55">
                <Loader2 className="h-10 w-10 animate-spin accent-text" />
                <span className="text-xs font-bold text-white">
                  {isLoadingStreams
                    ? 'جارٍ استخراج مصادر البث من الإضافة...'
                    : 'جارٍ بدء تشغيل البث المباشر...'}
                </span>
              </div>
            )}

            {/* Error Recovery Overlay */}
            {(streamError || videoSnapshot.phase === 'error') && (
              <div
                className="absolute inset-0 z-30 flex flex-col items-center justify-center gap-3 bg-[#060D1A]/92 p-6 text-center"
                onClick={(e) => e.stopPropagation()}
              >
                <AlertCircle className="h-10 w-10 text-rose-400" />
                <p className="max-w-md text-sm font-bold text-rose-200">
                  {streamError || videoSnapshot.errorMessage}
                </p>
                <div className="flex flex-wrap justify-center gap-2">
                  <button
                    type="button"
                    onClick={onReloadStreams}
                    className="tv-focus accent-bg flex min-h-[42px] items-center gap-2 rounded-lg px-4 text-xs font-extrabold text-slate-950"
                  >
                    <RefreshCw className="h-3.5 w-3.5" />
                    <span>إعادة جلب المصادر</span>
                  </button>
                  {streams.length > 1 && (
                    <button
                      type="button"
                      onClick={() => onSelectStream((activeStreamIndex + 1) % streams.length)}
                      className="tv-focus min-h-[42px] rounded-lg border border-white/15 bg-white/10 px-4 text-xs font-bold text-white hover:bg-white/15"
                    >
                      تشغيل المصدر التالي
                    </button>
                  )}
                </div>
              </div>
            )}

            {/* Top Broadcast Telemetry Strip */}
            <div className="pointer-events-none absolute inset-x-0 top-0 z-20 flex items-center justify-between bg-gradient-to-b from-black/75 via-black/30 to-transparent px-4 pt-3 pb-6">
              <div className="flex items-center gap-2 text-xs font-bold text-white">
                <span className="h-2 w-2 rounded-full bg-red-500" aria-hidden="true" />
                <span>مباشر</span>
                {videoSnapshot.resolutionLabel && (
                  <>
                    <span aria-hidden="true" className="text-white/40">
                      ·
                    </span>
                    <span className="accent-text tabular-nums">
                      {videoSnapshot.resolutionLabel}
                    </span>
                  </>
                )}
                <span aria-hidden="true" className="hidden text-white/40 sm:inline">
                  ·
                </span>
                <span className="hidden text-[11px] font-semibold text-slate-300 sm:inline">
                  {engineLabel}
                </span>
              </div>

              {isExternalAudioAttached && (
                <div className="flex items-center gap-1.5 text-xs font-bold text-emerald-300">
                  <Headphones className="h-3.5 w-3.5" />
                  <span className="max-w-[180px] truncate">
                    {externalAudio.activeChannel?.name}
                  </span>
                </div>
              )}
            </div>

            {/* Bottom Player Control Bar */}
            <div
              onClick={(e) => e.stopPropagation()}
              className={`absolute inset-x-0 bottom-0 z-20 flex items-center justify-between gap-3 bg-gradient-to-t from-black/90 via-black/55 to-transparent px-4 pt-8 pb-3 transition-opacity duration-200 ${
                controlsVisible || videoSnapshot.phase === 'paused'
                  ? 'opacity-100'
                  : 'opacity-0 group-hover:opacity-100'
              }`}
            >
              <div className="flex items-center gap-2.5">
                <button
                  type="button"
                  onClick={onTogglePlayPause}
                  className="tv-focus flex h-10 w-10 items-center justify-center rounded-lg bg-white/15 text-white transition-colors hover:bg-white/25"
                  aria-label={videoSnapshot.phase === 'playing' ? 'إيقاف مؤقت' : 'تشغيل'}
                >
                  {videoSnapshot.phase === 'playing' ? (
                    <Pause className="h-5 w-5" />
                  ) : (
                    <Play className="h-5 w-5 fill-current" />
                  )}
                </button>

                <div className="flex items-center gap-2 rounded-lg bg-black/45 px-2.5 py-1.5">
                  <button
                    type="button"
                    onClick={() => onVideoVolumeChange(videoSnapshot.volume > 0 ? 0 : 1)}
                    disabled={videoSnapshot.isMutedByExternalAudio}
                    className="tv-focus rounded text-slate-200 disabled:opacity-40"
                    aria-label="كتم صوت الفيديو"
                  >
                    {videoSnapshot.isMutedByExternalAudio || videoSnapshot.volume === 0 ? (
                      <VolumeX className="h-4 w-4 text-slate-300" />
                    ) : (
                      <Volume2 className="h-4 w-4 text-slate-200" />
                    )}
                  </button>
                  <input
                    type="range"
                    min={0}
                    max={100}
                    disabled={videoSnapshot.isMutedByExternalAudio}
                    value={Math.round(videoSnapshot.volume * 100)}
                    onChange={(e) => onVideoVolumeChange(Number(e.target.value) / 100)}
                    className="h-1.5 w-20 cursor-pointer accent-emerald-400 disabled:opacity-40"
                    aria-label="صوت البث الأصلي"
                  />
                </div>
              </div>

              <div className="flex items-center gap-2">
                <button
                  type="button"
                  onClick={() => {
                    setDockTab('audio');
                    deckSectionRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
                  }}
                  className="tv-focus flex h-10 items-center gap-1.5 rounded-lg border border-white/15 bg-black/55 px-3 text-xs font-bold whitespace-nowrap text-white hover:border-[var(--sonix-accent)]"
                >
                  <Headphones className="h-4 w-4 accent-text" />
                  <span className="hidden sm:inline">التعليق الصوتي</span>
                </button>

                <button
                  type="button"
                  onClick={handleFullscreen}
                  className="tv-focus flex h-10 w-10 items-center justify-center rounded-lg bg-white/15 text-white transition-colors hover:bg-white/25"
                  aria-label={isFullscreen ? 'إنهاء ملء الشاشة' : 'ملء الشاشة'}
                >
                  {isFullscreen ? (
                    <Minimize2 className="h-4 w-4" />
                  ) : (
                    <Maximize2 className="h-4 w-4" />
                  )}
                </button>
              </div>
            </div>
          </div>

          {/* Below-Player Live Stream Bar & Active Commentary Quick Sync */}
          <div className="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-white/8 bg-[#0A1424] px-4 py-3">
            <div className="flex flex-wrap items-center gap-2">
              <span className="text-xs font-bold text-slate-400">مصدر البث:</span>
              {streams.length === 0 && !isLoadingStreams ? (
                <span className="text-xs text-slate-400">لا توجد روابط متاحة</span>
              ) : (
                streams.slice(0, 5).map((s, idx) => {
                  const selected = idx === activeStreamIndex;
                  return (
                    <button
                      key={`${s.url}-${idx}`}
                      type="button"
                      onClick={() => onSelectStream(idx)}
                      className={`tv-focus min-h-[36px] rounded-lg border px-3 text-xs font-bold whitespace-nowrap transition-colors ${
                        selected
                          ? 'accent-bg border-transparent text-slate-950'
                          : 'border-white/10 bg-[#060D1A] text-slate-300 hover:border-white/25 hover:text-white'
                      }`}
                    >
                      {s.name || s.kind || `سيرفر ${idx + 1}`}
                    </button>
                  );
                })
              )}
            </div>

            {isExternalAudioAttached && (
              <div className="flex flex-wrap items-center gap-2">
                <span className="text-xs font-bold text-slate-300">
                  التعليق: <span className="accent-text">{externalAudio.activeChannel?.name}</span>{' '}
                  <span className="tabular-nums text-slate-400">
                    ({formatOffsetAr(externalAudio.syncOffsetMs)})
                  </span>
                </span>
                <button
                  type="button"
                  onClick={() => onQuickOffsetChange(externalAudio.syncOffsetMs - 500)}
                  className="tv-focus min-h-[34px] rounded-md border border-white/10 bg-[#060D1A] px-2.5 text-[11px] font-bold tabular-nums text-slate-200 hover:bg-white/10"
                >
                  -0.5ث
                </button>
                <button
                  type="button"
                  onClick={() => onQuickOffsetChange(externalAudio.syncOffsetMs + 500)}
                  className="tv-focus min-h-[34px] rounded-md border border-white/10 bg-[#060D1A] px-2.5 text-[11px] font-bold tabular-nums text-slate-200 hover:bg-white/10"
                >
                  +0.5ث
                </button>
                <button
                  type="button"
                  onClick={onDetachExternalAudio}
                  className="tv-focus min-h-[34px] rounded-md border border-rose-500/30 bg-rose-500/15 px-2.5 text-[11px] font-bold text-rose-200 hover:bg-rose-500/25"
                >
                  إيقاف التعليق
                </button>
              </div>
            )}
          </div>
        </div>

        {/* Right/Bottom Column: Integrated Broadcast & Commentary Control Deck */}
        <div ref={deckSectionRef}>
          <BroadcastControlDeck
            activeTab={dockTab}
            onChangeTab={setDockTab}
            streams={streams}
            activeStreamIndex={activeStreamIndex}
            isLoadingStreams={isLoadingStreams}
            onSelectStream={onSelectStream}
            onReloadStreams={onReloadStreams}
            currentChannelKey={channel.key}
            relatedChannels={relatedChannels}
            onPlayChannel={onPlayRelated}
            addonName={audioAddonState.addonName}
            addonInstalled={audioAddonState.addonInstalled}
            addonEnabled={audioAddonState.addonEnabled}
            isLoadingAudioCatalog={audioAddonState.isLoadingCatalog}
            audioCatalogError={audioAddonState.catalogError}
            audioChannels={audioAddonState.channels}
            activeAudioChannel={externalAudio.activeChannel}
            audioStatus={externalAudio.status}
            audioStatusMessage={externalAudio.statusMessage}
            audioErrorMessage={externalAudio.errorMessage}
            activeSourceLabel={externalAudio.activeSourceLabel}
            volumePercent={externalAudio.volumePercent}
            loudnessBoostEnabled={externalAudio.loudnessBoostEnabled}
            boostActive={externalAudio.boostActive}
            syncOffsetMs={externalAudio.syncOffsetMs}
            audioSearchQuery={audioAddonState.searchQuery}
            brandFilter={audioAddonState.brandFilter}
            onAudioSearchChange={onAudioSearchChange}
            onBrandFilterChange={onBrandFilterChange}
            onRefreshAudioCatalog={onRefreshAudioCatalog}
            onSelectAudioChannel={onSelectAudioChannel}
            onDetachAudio={onDetachExternalAudio}
            onRetryAudio={onRetryExternalAudio}
            onVolumeChange={onAudioVolumeChange}
            onToggleBoost={onToggleAudioBoost}
            onOffsetChange={onQuickOffsetChange}
          />
        </div>
      </div>
    </div>
  );
};
