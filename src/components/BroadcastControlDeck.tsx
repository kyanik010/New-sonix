import React, { useMemo, useState } from 'react';
import {
  AlertCircle,
  Check,
  CheckCircle2,
  Headphones,
  Loader2,
  Play,
  Radio,
  RefreshCw,
  RotateCcw,
  Search,
  Tv,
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
import { formatOffsetAr } from '../engine/syncPolicy';
import { normalizeText } from '../services/addonPolicy';

export type BroadcastDockTab = 'audio' | 'streams' | 'channels';

interface BroadcastControlDeckProps {
  activeTab: BroadcastDockTab;
  onChangeTab: (tab: BroadcastDockTab) => void;

  // Video streams tab
  streams: AddonStreamSource[];
  activeStreamIndex: number;
  isLoadingStreams: boolean;
  onSelectStream: (index: number) => void;
  onReloadStreams: () => void;

  // Quick channel zapping tab
  currentChannelKey: string;
  relatedChannels: SportsChannelItem[];
  onPlayChannel: (item: SportsChannelItem) => void;

  // Integrated Audio Addons tab
  addonName: string | null;
  addonInstalled: boolean;
  addonEnabled: boolean;
  isLoadingAudioCatalog: boolean;
  audioCatalogError: string | null;
  audioChannels: ExternalAudioChannel[];
  activeAudioChannel: ExternalAudioChannel | null;
  audioStatus: ExternalAudioStatus;
  audioStatusMessage: string | null;
  audioErrorMessage: string | null;
  activeSourceLabel: string;
  volumePercent: number;
  loudnessBoostEnabled: boolean;
  boostActive: boolean;
  syncOffsetMs: number;
  audioSearchQuery: string;
  brandFilter: AudioBrandFilter;
  onAudioSearchChange: (q: string) => void;
  onBrandFilterChange: (f: AudioBrandFilter) => void;
  onRefreshAudioCatalog: () => void;
  onSelectAudioChannel: (ch: ExternalAudioChannel) => void;
  onDetachAudio: () => void;
  onRetryAudio: () => void;
  onVolumeChange: (vol: number) => void;
  onToggleBoost: (enabled: boolean) => void;
  onOffsetChange: (offsetMs: number) => void;
}

export const BroadcastControlDeck: React.FC<BroadcastControlDeckProps> = ({
  activeTab,
  onChangeTab,
  streams,
  activeStreamIndex,
  isLoadingStreams,
  onSelectStream,
  onReloadStreams,
  currentChannelKey,
  relatedChannels,
  onPlayChannel,
  addonName,
  addonInstalled,
  addonEnabled,
  isLoadingAudioCatalog,
  audioCatalogError,
  audioChannels,
  activeAudioChannel,
  audioStatus,
  audioStatusMessage,
  audioErrorMessage,
  activeSourceLabel,
  volumePercent,
  loudnessBoostEnabled,
  boostActive,
  syncOffsetMs,
  audioSearchQuery,
  brandFilter,
  onAudioSearchChange,
  onBrandFilterChange,
  onRefreshAudioCatalog,
  onSelectAudioChannel,
  onDetachAudio,
  onRetryAudio,
  onVolumeChange,
  onToggleBoost,
  onOffsetChange,
}) => {
  const [channelFilter, setChannelFilter] = useState('');

  const filteredAudio = useMemo(() => {
    const q = normalizeText(audioSearchQuery);
    return audioChannels.filter((ch) => {
      if (brandFilter !== 'ALL' && ch.brand !== brandFilter) return false;
      if (!q) return true;
      const haystack = normalizeText(
        `${ch.name} ${ch.categoryName} ${ch.number} ${ch.qualityLabel} ${
          ch.brand === 'BEIN_SPORTS' ? 'bein sports بي ان سبورت بين' : 'alwan الوان'
        }`,
      );
      return haystack.includes(q);
    });
  }, [audioChannels, brandFilter, audioSearchQuery]);

  const filteredZapper = useMemo(() => {
    const q = normalizeText(channelFilter);
    if (!q) return relatedChannels;
    return relatedChannels.filter((c) =>
      normalizeText(`${c.name} ${c.catalogName}`).includes(q),
    );
  }, [relatedChannels, channelFilter]);

  const isAudioAttached = Boolean(activeAudioChannel && audioStatus !== 'IDLE');

  return (
    <aside
      aria-label="لوحة التحكم والتعليق الصوتي"
      className="flex flex-col overflow-hidden rounded-xl border border-white/10 bg-[#0A1424] lg:h-[620px]"
    >
      {/* Unified Dock Switcher */}
      <div className="grid grid-cols-3 border-b border-white/10 bg-[#07101E]">
        <button
          type="button"
          onClick={() => onChangeTab('audio')}
          className={`tv-focus relative flex min-h-[48px] items-center justify-center gap-1.5 px-2 text-xs font-bold whitespace-nowrap transition-colors ${
            activeTab === 'audio' ? 'text-white' : 'text-slate-400 hover:text-slate-200'
          }`}
        >
          <Headphones className={`h-3.5 w-3.5 ${activeTab === 'audio' ? 'accent-text' : ''}`} />
          <span>التعليق الصوتي</span>
          {activeTab === 'audio' && (
            <span aria-hidden="true" className="accent-bg absolute inset-x-0 bottom-0 h-[2px]" />
          )}
        </button>

        <button
          type="button"
          onClick={() => onChangeTab('streams')}
          className={`tv-focus relative flex min-h-[48px] items-center justify-center gap-1.5 px-2 text-xs font-bold whitespace-nowrap transition-colors ${
            activeTab === 'streams' ? 'text-white' : 'text-slate-400 hover:text-slate-200'
          }`}
        >
          <Radio className={`h-3.5 w-3.5 ${activeTab === 'streams' ? 'accent-text' : ''}`} />
          <span>المصادر ({streams.length})</span>
          {activeTab === 'streams' && (
            <span aria-hidden="true" className="accent-bg absolute inset-x-0 bottom-0 h-[2px]" />
          )}
        </button>

        <button
          type="button"
          onClick={() => onChangeTab('channels')}
          className={`tv-focus relative flex min-h-[48px] items-center justify-center gap-1.5 px-2 text-xs font-bold whitespace-nowrap transition-colors ${
            activeTab === 'channels' ? 'text-white' : 'text-slate-400 hover:text-slate-200'
          }`}
        >
          <Tv className={`h-3.5 w-3.5 ${activeTab === 'channels' ? 'accent-text' : ''}`} />
          <span>القنوات</span>
          {activeTab === 'channels' && (
            <span aria-hidden="true" className="accent-bg absolute inset-x-0 bottom-0 h-[2px]" />
          )}
        </button>
      </div>

      {/* TAB 1: Integrated Commentary Audio (Audio Addons) */}
      {activeTab === 'audio' && (
        <div className="flex min-h-0 flex-1 flex-col">
          {/* Active External Audio Mixer */}
          {isAudioAttached && (
            <div className="space-y-3 border-b border-white/10 bg-[#0D1A2E] p-3.5">
              <div className="flex items-start justify-between gap-2">
                <div className="min-w-0 flex-1">
                  <div className="flex items-center gap-2">
                    {audioStatus === 'ACTIVE' ? (
                      <CheckCircle2 className="h-4 w-4 shrink-0 accent-text" />
                    ) : audioStatus === 'ERROR' ? (
                      <AlertCircle className="h-4 w-4 shrink-0 text-rose-400" />
                    ) : (
                      <Loader2 className="h-4 w-4 shrink-0 animate-spin text-amber-400" />
                    )}
                    <span className="truncate text-xs font-extrabold text-white">
                      {activeAudioChannel?.name}
                    </span>
                    {activeSourceLabel && (
                      <span className="shrink-0 text-[11px] font-bold accent-text">
                        {activeSourceLabel}
                      </span>
                    )}
                  </div>
                  {(audioErrorMessage || audioStatusMessage) && (
                    <p
                      className={`mt-0.5 truncate text-[11px] ${
                        audioErrorMessage ? 'text-rose-300' : 'text-slate-300'
                      }`}
                    >
                      {audioErrorMessage || audioStatusMessage}
                    </p>
                  )}
                </div>

                <div className="flex shrink-0 items-center gap-1.5">
                  {audioStatus === 'ERROR' && (
                    <button
                      type="button"
                      onClick={onRetryAudio}
                      className="tv-focus min-h-[34px] rounded-md border border-amber-400/35 bg-amber-500/15 px-2.5 text-[11px] font-bold text-amber-200"
                    >
                      إعادة
                    </button>
                  )}
                  <button
                    type="button"
                    onClick={onDetachAudio}
                    className="tv-focus flex min-h-[34px] items-center gap-1 rounded-md border border-rose-500/30 bg-rose-500/15 px-2.5 text-[11px] font-bold text-rose-200 hover:bg-rose-500/25"
                    title="إيقاف التعليق الخارجي والعودة لصوت القناة"
                  >
                    <VolumeX className="h-3.5 w-3.5" />
                    <span>إيقاف</span>
                  </button>
                </div>
              </div>

              {/* Volume & Boost */}
              <div className="flex items-center gap-2">
                <div className="flex flex-1 items-center gap-2 rounded-lg bg-[#060D1A] px-2.5 py-1.5">
                  <Volume2 className="h-3.5 w-3.5 shrink-0 text-slate-300" />
                  <input
                    type="range"
                    min={0}
                    max={100}
                    value={volumePercent}
                    onChange={(e) => onVolumeChange(Number(e.target.value))}
                    className="h-1.5 w-full cursor-pointer accent-emerald-400"
                    aria-label="مستوى صوت المعلق"
                  />
                  <span className="w-8 text-left text-[11px] font-bold tabular-nums text-slate-200">
                    {volumePercent}%
                  </span>
                </div>

                <button
                  type="button"
                  onClick={() => onToggleBoost(!loudnessBoostEnabled)}
                  className={`tv-focus min-h-[34px] shrink-0 rounded-lg border px-2.5 text-[11px] font-bold whitespace-nowrap transition-colors ${
                    loudnessBoostEnabled
                      ? 'accent-soft text-white'
                      : 'border-white/10 bg-[#060D1A] text-slate-400'
                  }`}
                >
                  +5dB{loudnessBoostEnabled && !boostActive ? ' قياسي' : ''}
                </button>
              </div>

              {/* Precision Audio Sync Controls */}
              <div className="space-y-1.5">
                <div className="flex items-center justify-between text-[11px]">
                  <span className="text-slate-400">مزامنة التعليق مع الصورة</span>
                  <span className="font-extrabold tabular-nums accent-text">
                    {formatOffsetAr(syncOffsetMs)}
                  </span>
                </div>
                <div className="grid grid-cols-5 gap-1">
                  <button
                    type="button"
                    onClick={() => onOffsetChange(syncOffsetMs - 500)}
                    className="tv-focus min-h-[34px] rounded-md border border-white/10 bg-[#060D1A] text-[11px] font-bold tabular-nums text-slate-200 hover:bg-white/10"
                  >
                    -0.5ث
                  </button>
                  <button
                    type="button"
                    onClick={() => onOffsetChange(syncOffsetMs - 100)}
                    className="tv-focus min-h-[34px] rounded-md border border-white/10 bg-[#060D1A] text-[11px] font-bold tabular-nums text-slate-200 hover:bg-white/10"
                  >
                    -0.1ث
                  </button>
                  <button
                    type="button"
                    onClick={() => onOffsetChange(0)}
                    className="tv-focus flex min-h-[34px] items-center justify-center gap-1 rounded-md border border-white/10 bg-[#060D1A] text-[11px] font-bold text-slate-200 hover:bg-white/10"
                    title="تصفير المزامنة"
                  >
                    <RotateCcw className="h-3 w-3" />
                    <span>ضبط</span>
                  </button>
                  <button
                    type="button"
                    onClick={() => onOffsetChange(syncOffsetMs + 100)}
                    className="tv-focus min-h-[34px] rounded-md border border-white/10 bg-[#060D1A] text-[11px] font-bold tabular-nums text-slate-200 hover:bg-white/10"
                  >
                    +0.1ث
                  </button>
                  <button
                    type="button"
                    onClick={() => onOffsetChange(syncOffsetMs + 500)}
                    className="tv-focus min-h-[34px] rounded-md border border-white/10 bg-[#060D1A] text-[11px] font-bold tabular-nums text-slate-200 hover:bg-white/10"
                  >
                    +0.5ث
                  </button>
                </div>
              </div>
            </div>
          )}

          {/* Brand Segmented Filter + Search + Refresh */}
          <div className="space-y-2 border-b border-white/8 p-3">
            <div className="flex items-center justify-between gap-2">
              <span className="truncate text-[11px] font-semibold text-slate-400">
                {addonName
                  ? `${addonName} · Clean / NoFreeze`
                  : 'إضافة Audio Addons'}
              </span>
              <button
                type="button"
                onClick={onRefreshAudioCatalog}
                disabled={isLoadingAudioCatalog}
                className="tv-focus flex h-8 items-center gap-1 rounded-md px-2 text-[11px] font-bold accent-text hover:bg-white/5 disabled:opacity-50"
              >
                <RefreshCw className={`h-3 w-3 ${isLoadingAudioCatalog ? 'animate-spin' : ''}`} />
                <span>تحديث</span>
              </button>
            </div>

            <div className="grid grid-cols-3 gap-1 rounded-lg bg-[#060D1A] p-1">
              {(
                [
                  { id: 'ALL', label: 'الكل' },
                  { id: 'BEIN_SPORTS', label: 'beIN SPORTS' },
                  { id: 'ALWAN', label: 'ALWAN' },
                ] as const
              ).map((tab) => (
                <button
                  key={tab.id}
                  type="button"
                  onClick={() => onBrandFilterChange(tab.id)}
                  className={`tv-focus min-h-[32px] rounded-md text-[11px] font-bold whitespace-nowrap transition-colors ${
                    brandFilter === tab.id
                      ? 'accent-bg text-slate-950'
                      : 'text-slate-300 hover:text-white'
                  }`}
                >
                  {tab.label}
                </button>
              ))}
            </div>

            <div className="relative">
              <Search className="pointer-events-none absolute top-1/2 right-2.5 h-3.5 w-3.5 -translate-y-1/2 text-slate-400" />
              <input
                type="search"
                value={audioSearchQuery}
                onChange={(e) => onAudioSearchChange(e.target.value)}
                placeholder="ابحث عن قناة تعليق..."
                className="tv-focus h-9 w-full rounded-lg border border-white/10 bg-[#060D1A] pr-8 pl-3 text-xs text-white placeholder-slate-400 focus:border-[var(--sonix-accent)] focus:outline-none"
              />
            </div>
          </div>

          {/* Commentary Channels List */}
          <div className="flex-1 overflow-y-auto">
            {isLoadingAudioCatalog && audioChannels.length === 0 ? (
              <div className="flex flex-col items-center justify-center gap-2 py-12 text-center">
                <Loader2 className="h-6 w-6 animate-spin accent-text" />
                <p className="text-xs font-semibold text-slate-300">
                  جارٍ تحميل قنوات التعليق من Audio Addons...
                </p>
              </div>
            ) : audioCatalogError && audioChannels.length === 0 ? (
              <div className="p-5 text-center">
                <AlertCircle className="mx-auto mb-2 h-6 w-6 text-rose-400" />
                <p className="text-xs font-semibold text-rose-200">{audioCatalogError}</p>
                {(!addonInstalled || !addonEnabled) && (
                  <p className="mt-1 text-[11px] text-slate-400">
                    فعّل إضافة SONIX ADDONS أو Audio Addon من صفحة الإضافات.
                  </p>
                )}
              </div>
            ) : filteredAudio.length === 0 ? (
              <div className="py-10 text-center text-xs text-slate-400">
                لا توجد قنوات صوت مطابقة للبحث.
              </div>
            ) : (
              <div className="divide-y divide-white/6">
                {filteredAudio.map((ch) => {
                  const isSelected = activeAudioChannel?.id === ch.id;
                  return (
                    <button
                      key={ch.id}
                      type="button"
                      onClick={() => onSelectAudioChannel(ch)}
                      className={`tv-focus flex min-h-[54px] w-full items-center justify-between gap-3 px-3.5 py-2.5 text-right transition-colors ${
                        isSelected
                          ? 'bg-[var(--sonix-accent-soft)] text-white'
                          : 'hover:bg-white/[0.04] text-slate-200'
                      }`}
                    >
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2">
                          <span className="truncate text-xs font-bold">{ch.name}</span>
                          {isSelected && <Check className="h-3.5 w-3.5 shrink-0 accent-text" />}
                        </div>
                        <div className="mt-0.5 text-[11px] text-slate-400">
                          {ch.brand === 'BEIN_SPORTS' ? 'beIN SPORTS' : 'ALWAN'}
                          {ch.qualityLabel ? ` · ${ch.qualityLabel}` : ''}
                        </div>
                      </div>
                      <span className="shrink-0 text-[11px] font-bold tabular-nums text-slate-400">
                        #{ch.number}
                      </span>
                    </button>
                  );
                })}
              </div>
            )}
          </div>
        </div>
      )}

      {/* TAB 2: Video Stream Sources */}
      {activeTab === 'streams' && (
        <div className="flex min-h-0 flex-1 flex-col">
          <div className="flex items-center justify-between border-b border-white/8 px-3.5 py-3">
            <span className="text-xs font-bold text-slate-300">
              السيرفرات المتاحة ({streams.length})
            </span>
            <button
              type="button"
              onClick={onReloadStreams}
              disabled={isLoadingStreams}
              className="tv-focus flex h-8 items-center gap-1.5 rounded-md px-2 text-xs font-bold accent-text hover:bg-white/5 disabled:opacity-50"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${isLoadingStreams ? 'animate-spin' : ''}`} />
              <span>تحديث</span>
            </button>
          </div>

          <div className="flex-1 overflow-y-auto">
            {isLoadingStreams ? (
              <div className="flex flex-col items-center justify-center gap-2 py-12">
                <Loader2 className="h-6 w-6 animate-spin accent-text" />
                <span className="text-xs text-slate-300">جارٍ استخراج روابط البث...</span>
              </div>
            ) : streams.length === 0 ? (
              <div className="p-6 text-center text-xs text-slate-400">
                لا توجد مصادر بث صالحة متاحة لهذه القناة حالياً.
              </div>
            ) : (
              <div className="divide-y divide-white/6">
                {streams.map((s, idx) => {
                  const selected = idx === activeStreamIndex;
                  return (
                    <button
                      key={`${s.url}-${idx}`}
                      type="button"
                      onClick={() => onSelectStream(idx)}
                      className={`tv-focus flex min-h-[58px] w-full items-center justify-between gap-3 px-3.5 py-3 text-right transition-colors ${
                        selected
                          ? 'bg-[var(--sonix-accent-soft)] text-white'
                          : 'text-slate-200 hover:bg-white/[0.04]'
                      }`}
                    >
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-2">
                          <span className="truncate text-xs font-extrabold">
                            {s.name || s.kind || `مصدر ${idx + 1}`}
                          </span>
                          {selected && <Check className="h-3.5 w-3.5 shrink-0 accent-text" />}
                        </div>
                        <div className="mt-0.5 truncate text-[11px] text-slate-400">
                          {s.title || s.detectedExtension?.toUpperCase() || 'HLS / Adaptive'}
                        </div>
                      </div>
                      <span className="shrink-0 text-[11px] font-extrabold accent-text">
                        {s.kind}
                      </span>
                    </button>
                  );
                })}
              </div>
            )}
          </div>
        </div>
      )}

      {/* TAB 3: Quick Channel Zapping */}
      {activeTab === 'channels' && (
        <div className="flex min-h-0 flex-1 flex-col">
          <div className="border-b border-white/8 p-3">
            <div className="relative">
              <Search className="pointer-events-none absolute top-1/2 right-2.5 h-3.5 w-3.5 -translate-y-1/2 text-slate-400" />
              <input
                type="search"
                value={channelFilter}
                onChange={(e) => setChannelFilter(e.target.value)}
                placeholder="تنقل سريع بين القنوات..."
                className="tv-focus h-9 w-full rounded-lg border border-white/10 bg-[#060D1A] pr-8 pl-3 text-xs text-white placeholder-slate-400 focus:border-[var(--sonix-accent)] focus:outline-none"
              />
            </div>
          </div>

          <div className="flex-1 divide-y divide-white/6 overflow-y-auto">
            {filteredZapper.map((ch) => {
              const active = ch.key === currentChannelKey;
              return (
                <button
                  key={ch.key}
                  type="button"
                  onClick={() => onPlayChannel(ch)}
                  className={`tv-focus flex min-h-[54px] w-full items-center justify-between gap-3 px-3.5 py-2.5 text-right transition-colors ${
                    active
                      ? 'bg-[var(--sonix-accent-soft)] text-white'
                      : 'text-slate-200 hover:bg-white/[0.04]'
                  }`}
                >
                  <div className="min-w-0 flex-1">
                    <div className="truncate text-xs font-bold">{ch.name}</div>
                    <div className="mt-0.5 truncate text-[11px] text-slate-400">
                      {ch.catalogName}
                      {ch.qualityLabel ? ` · ${ch.qualityLabel}` : ''}
                    </div>
                  </div>
                  <Play className="h-3.5 w-3.5 shrink-0 accent-text" />
                </button>
              );
            })}
          </div>
        </div>
      )}
    </aside>
  );
};
