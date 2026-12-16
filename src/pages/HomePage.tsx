import React, { useMemo, useState } from 'react';
import {
  ChevronLeft,
  Headphones,
  Loader2,
  Play,
  Puzzle,
  Radio,
  Star,
  Tv,
} from 'lucide-react';
import type { NavTab, SportsChannelItem } from '../types/sonix';
import { ChannelTile } from '../components/ChannelTile';
import stadiumStageImg from '../assets/images/stadium_broadcast_stage_1797456402161.jpg';

interface HomePageProps {
  channels: SportsChannelItem[];
  recentChannels: SportsChannelItem[];
  favoriteKeys: Set<string>;
  isLoading: boolean;
  error: string | null;
  onPlayChannel: (item: SportsChannelItem) => void;
  onToggleFavorite: (key: string) => void;
  onNavigateTab: (tab: NavTab) => void;
}

export const HomePage: React.FC<HomePageProps> = ({
  channels,
  recentChannels,
  favoriteKeys,
  isLoading,
  error,
  onPlayChannel,
  onToggleFavorite,
  onNavigateTab,
}) => {
  const [selectedCategory, setSelectedCategory] = useState<string>('ALL');
  const [featuredLogoFailed, setFeaturedLogoFailed] = useState(false);

  const categories = useMemo(() => {
    const map = new Map<string, number>();
    for (const ch of channels) {
      const cat = ch.catalogName || 'عام';
      map.set(cat, (map.get(cat) ?? 0) + 1);
    }
    return Array.from(map.entries()).map(([name, count]) => ({ name, count }));
  }, [channels]);

  const matchEvents = useMemo(
    () => channels.filter((c) => c.isMatchEvent),
    [channels],
  );

  const featuredChannel = useMemo(() => {
    return (
      matchEvents[0] ||
      channels.find((c) => c.brand === 'BEIN_SPORTS' && c.logo) ||
      channels.find((c) => c.brand === 'BEIN_SPORTS') ||
      channels[0] ||
      null
    );
  }, [channels, matchEvents]);

  const lineupChannels = useMemo(() => {
    if (!featuredChannel) return [];
    return channels.filter((c) => c.key !== featuredChannel.key).slice(0, 7);
  }, [channels, featuredChannel]);

  const railChannels = useMemo(() => {
    if (recentChannels.length > 0) return recentChannels.slice(0, 10);
    if (matchEvents.length > 0) return matchEvents.slice(0, 10);
    return channels.slice(0, 10);
  }, [recentChannels, matchEvents, channels]);

  const filteredDirectory = useMemo(() => {
    const base =
      selectedCategory === 'ALL'
        ? channels
        : channels.filter((c) => (c.catalogName || 'عام') === selectedCategory);
    return base.slice(0, 24);
  }, [channels, selectedCategory]);

  const favoriteChannels = useMemo(
    () => channels.filter((c) => favoriteKeys.has(c.key)),
    [channels, favoriteKeys],
  );

  const resumeChannel =
    recentChannels.length > 0 && recentChannels[0].key !== featuredChannel?.key
      ? recentChannels[0]
      : null;

  return (
    <div className="space-y-10 pb-8">
      {/* PRIMARY FOCAL ANCHOR: Cinema Broadcast Stage + Live Air Lineup */}
      <section className="grid gap-4 lg:grid-cols-[minmax(0,1fr)_360px] xl:grid-cols-[minmax(0,1fr)_390px] lg:items-stretch">
        {/* Dominant 16:9 Broadcast Theater Spotlight */}
        <div className="relative flex min-h-[320px] flex-col justify-end overflow-hidden rounded-xl border border-white/10 bg-[#060D1A] md:min-h-[420px]">
          <img
            src={featuredChannel?.poster || stadiumStageImg}
            alt={featuredChannel?.name || 'استوديو SONIX الرياضي'}
            referrerPolicy="no-referrer"
            className="absolute inset-0 h-full w-full object-cover opacity-70"
          />
          <div
            aria-hidden="true"
            className="absolute inset-0 bg-gradient-to-t from-[#060D1A] via-[#060D1A]/70 to-black/25"
          />
          <div
            aria-hidden="true"
            className="absolute inset-0 bg-gradient-to-l from-[#060D1A]/90 via-[#060D1A]/40 to-transparent"
          />

          {isLoading && channels.length === 0 ? (
            <div className="relative z-10 flex flex-1 flex-col items-center justify-center gap-3 p-8 text-center">
              <Loader2 className="h-9 w-9 animate-spin accent-text" />
              <p className="text-sm font-bold text-slate-200">
                جارٍ تجهيز البث المباشر من إضافات Stremio...
              </p>
            </div>
          ) : featuredChannel ? (
            <div className="relative z-10 flex flex-col justify-between gap-6 p-5 md:p-8">
              <div className="flex items-center justify-between gap-4">
                <div className="flex items-center gap-2 text-xs font-extrabold text-red-400">
                  <span className="h-2 w-2 rounded-full bg-red-500" aria-hidden="true" />
                  <span>بث رياضي مباشر</span>
                  <span aria-hidden="true" className="text-white/35">
                    ·
                  </span>
                  <span className="text-slate-200">{featuredChannel.addonName}</span>
                </div>

                {featuredChannel.logo && !featuredLogoFailed && (
                  <div className="flex h-12 w-20 items-center justify-center rounded-lg bg-[#060D1A]/85 p-1.5 ring-1 ring-white/15">
                    <img
                      src={featuredChannel.logo}
                      alt={featuredChannel.name}
                      referrerPolicy="no-referrer"
                      onError={() => setFeaturedLogoFailed(true)}
                      className="h-full w-full object-contain"
                    />
                  </div>
                )}
              </div>

              <div className="max-w-2xl space-y-3">
                <h1 className="text-2xl font-extrabold leading-tight text-white sm:text-3xl lg:text-4xl">
                  {featuredChannel.name}
                </h1>

                <div className="flex flex-wrap items-center gap-x-2.5 gap-y-1 text-xs font-semibold text-slate-300 md:text-sm">
                  <span>{featuredChannel.catalogName || 'القنوات الرياضية'}</span>
                  {featuredChannel.qualityLabel && (
                    <>
                      <span aria-hidden="true">·</span>
                      <span className="font-bold text-white tabular-nums">
                        {featuredChannel.qualityLabel}
                      </span>
                    </>
                  )}
                  <span aria-hidden="true">·</span>
                  <span className="inline-flex items-center gap-1 accent-text">
                    <Headphones className="h-3.5 w-3.5" />
                    <span>يدعم التعليق الصوتي المتزامن</span>
                  </span>
                </div>

                <div className="flex flex-wrap items-center gap-3 pt-2">
                  <button
                    type="button"
                    onClick={() => onPlayChannel(featuredChannel)}
                    className="tv-focus accent-bg flex min-h-[46px] items-center gap-2 rounded-lg px-6 text-sm font-extrabold whitespace-nowrap text-slate-950 transition-transform active:scale-[0.98]"
                  >
                    <Play className="h-4 w-4 fill-current" />
                    <span>شاهد البث المباشر</span>
                  </button>

                  {resumeChannel ? (
                    <button
                      type="button"
                      onClick={() => onPlayChannel(resumeChannel)}
                      className="tv-focus flex min-h-[46px] items-center gap-2 rounded-lg border border-white/20 bg-[#0A1424]/85 px-4 text-xs font-bold whitespace-nowrap text-white transition-colors hover:border-white/35"
                    >
                      <span>استئناف: {resumeChannel.name}</span>
                    </button>
                  ) : (
                    <button
                      type="button"
                      onClick={() => onNavigateTab('channels')}
                      className="tv-focus flex min-h-[46px] items-center gap-2 rounded-lg border border-white/20 bg-[#0A1424]/85 px-4 text-xs font-bold whitespace-nowrap text-white transition-colors hover:border-white/35"
                    >
                      <Tv className="h-4 w-4 text-slate-300" />
                      <span>دليل القنوات ({channels.length})</span>
                    </button>
                  )}
                </div>
              </div>
            </div>
          ) : (
            <div className="relative z-10 flex flex-1 flex-col items-center justify-center gap-3 p-8 text-center">
              <Radio className="h-9 w-9 text-slate-400" />
              <h1 className="text-xl font-extrabold text-white">
                لا توجد قنوات رياضية محمّلة حالياً
              </h1>
              <p className="max-w-lg text-sm text-slate-300">
                {error ||
                  'تأكد من تفعيل إضافة SONIX ADDONS أو أضف رابط Stremio رياضي من صفحة الإضافات.'}
              </p>
              <button
                type="button"
                onClick={() => onNavigateTab('addons')}
                className="tv-focus accent-bg mt-1 flex min-h-[44px] items-center gap-2 rounded-lg px-5 text-sm font-extrabold text-slate-950"
              >
                <Puzzle className="h-4 w-4" />
                <span>إدارة الإضافات</span>
              </button>
            </div>
          )}
        </div>

        {/* Side Live Broadcast Lineup ("على الهواء الآن") */}
        <aside className="broadcast-surface flex flex-col overflow-hidden rounded-xl">
          <div className="flex items-center justify-between border-b border-white/8 px-4 py-3">
            <div className="flex items-center gap-2">
              <Radio className="h-4 w-4 text-red-500" />
              <h2 className="text-sm font-extrabold text-white">على الهواء الآن</h2>
            </div>
            <button
              type="button"
              onClick={() => onNavigateTab('channels')}
              className="tv-focus rounded text-xs font-bold accent-text hover:underline"
            >
              الكل ({channels.length})
            </button>
          </div>

          <div className="flex-1 divide-y divide-white/6 overflow-y-auto">
            {lineupChannels.length === 0 ? (
              <div className="flex h-full min-h-[200px] items-center justify-center p-6 text-xs text-slate-400">
                {isLoading ? 'جارٍ تحميل قائمة القنوات...' : 'لا توجد قنوات إضافية حالياً'}
              </div>
            ) : (
              lineupChannels.map((ch) => (
                <button
                  key={`lineup-${ch.key}`}
                  type="button"
                  onClick={() => onPlayChannel(ch)}
                  className="tv-focus group flex min-h-[58px] w-full items-center justify-between gap-3 px-4 py-2.5 text-right transition-colors hover:bg-white/[0.04]"
                >
                  <div className="min-w-0 flex-1">
                    <div className="truncate text-xs font-bold text-white group-hover:text-[var(--sonix-accent)]">
                      {ch.name}
                    </div>
                    <div className="mt-0.5 flex items-center gap-1.5 truncate text-[11px] text-slate-400">
                      <span className="truncate">{ch.catalogName}</span>
                      {ch.qualityLabel && (
                        <>
                          <span aria-hidden="true">·</span>
                          <span className="font-semibold text-slate-300 tabular-nums">
                            {ch.qualityLabel}
                          </span>
                        </>
                      )}
                    </div>
                  </div>
                  <Play className="h-3.5 w-3.5 shrink-0 accent-text opacity-80 group-hover:opacity-100" />
                </button>
              ))
            )}
          </div>
        </aside>
      </section>

      {/* HORIZONTAL CINEMA RAIL: Recently Watched or Featured Matches */}
      {railChannels.length > 0 && (
        <section className="space-y-3">
          <div className="flex items-center justify-between">
            <h2 className="text-base font-extrabold text-white md:text-lg">
              {recentChannels.length > 0
                ? 'استكمل المشاهدة'
                : matchEvents.length > 0
                  ? 'المباريات المباشرة'
                  : 'بثوث رياضية مختارة'}
            </h2>
            <button
              type="button"
              onClick={() => onNavigateTab(matchEvents.length > 0 ? 'matches' : 'channels')}
              className="tv-focus flex items-center gap-1 rounded text-xs font-bold accent-text hover:underline"
            >
              <span>المزيد</span>
              <ChevronLeft className="h-4 w-4" />
            </button>
          </div>

          <div className="no-scrollbar flex snap-x snap-mandatory gap-3.5 overflow-x-auto pb-2">
            {railChannels.map((ch) => (
              <ChannelTile
                key={`rail-${ch.key}`}
                item={ch}
                variant="tile"
                isFavorite={favoriteKeys.has(ch.key)}
                onPlay={onPlayChannel}
                onToggleFavorite={onToggleFavorite}
              />
            ))}
          </div>
        </section>
      )}

      {/* FAVORITES STRIP (when user saved channels) */}
      {favoriteChannels.length > 0 && (
        <section className="space-y-3">
          <div className="flex items-center justify-between">
            <div className="flex items-center gap-2">
              <Star className="h-4 w-4 text-amber-400" />
              <h2 className="text-base font-extrabold text-white md:text-lg">القنوات المفضلة</h2>
            </div>
            <button
              type="button"
              onClick={() => onNavigateTab('channels')}
              className="tv-focus flex items-center gap-1 rounded text-xs font-bold accent-text hover:underline"
            >
              <span>عرض الكل</span>
              <ChevronLeft className="h-4 w-4" />
            </button>
          </div>
          <div className="no-scrollbar flex snap-x snap-mandatory gap-3.5 overflow-x-auto pb-2">
            {favoriteChannels.slice(0, 10).map((ch) => (
              <ChannelTile
                key={`fav-${ch.key}`}
                item={ch}
                variant="tile"
                isFavorite={true}
                onPlay={onPlayChannel}
                onToggleFavorite={onToggleFavorite}
              />
            ))}
          </div>
        </section>
      )}

      {/* STRUCTURED BROADCAST DIRECTORY (Clean 2-Column Rows, Zero Cloned Cards) */}
      <section className="space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <h2 className="text-base font-extrabold text-white md:text-lg">
            دليل القنوات الرياضية
          </h2>
          <button
            type="button"
            onClick={() => onNavigateTab('channels')}
            className="tv-focus flex items-center gap-1 rounded text-xs font-bold accent-text hover:underline"
          >
            <span>تصفح الدليل الكامل ({channels.length})</span>
            <ChevronLeft className="h-4 w-4" />
          </button>
        </div>

        {categories.length > 1 && (
          <div className="no-scrollbar flex items-center gap-1.5 overflow-x-auto border-b border-white/8 pb-2">
            <button
              type="button"
              onClick={() => setSelectedCategory('ALL')}
              className={`tv-focus min-h-[36px] shrink-0 rounded-lg px-3.5 text-xs font-bold whitespace-nowrap transition-colors ${
                selectedCategory === 'ALL'
                  ? 'accent-bg text-slate-950'
                  : 'text-slate-300 hover:bg-white/5 hover:text-white'
              }`}
            >
              الكل ({channels.length})
            </button>
            {categories.map((cat) => (
              <button
                key={cat.name}
                type="button"
                onClick={() => setSelectedCategory(cat.name)}
                className={`tv-focus min-h-[36px] shrink-0 rounded-lg px-3.5 text-xs font-bold whitespace-nowrap transition-colors ${
                  selectedCategory === cat.name
                    ? 'accent-bg text-slate-950'
                    : 'text-slate-300 hover:bg-white/5 hover:text-white'
                }`}
              >
                {cat.name} ({cat.count})
              </button>
            ))}
          </div>
        )}

        {filteredDirectory.length > 0 && (
          <div className="broadcast-surface overflow-hidden rounded-xl lg:grid lg:grid-cols-2 lg:divide-x lg:divide-x-reverse lg:divide-white/8">
            {filteredDirectory.map((ch) => (
              <ChannelTile
                key={`dir-${ch.key}`}
                item={ch}
                variant="row"
                isFavorite={favoriteKeys.has(ch.key)}
                onPlay={onPlayChannel}
                onToggleFavorite={onToggleFavorite}
              />
            ))}
          </div>
        )}
      </section>
    </div>
  );
};
