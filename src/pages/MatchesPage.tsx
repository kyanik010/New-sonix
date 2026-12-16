import React, { useMemo, useState } from 'react';
import { Puzzle, Radio, Trophy, Tv } from 'lucide-react';
import type { NavTab, SportsChannelItem } from '../types/sonix';
import { ChannelTile } from '../components/ChannelTile';
import arenaBackdropImg from '../assets/images/arena_channel_backdrop_1797456402478.jpg';

interface MatchesPageProps {
  channels: SportsChannelItem[];
  favoriteKeys: Set<string>;
  onPlayChannel: (item: SportsChannelItem) => void;
  onToggleFavorite: (key: string) => void;
  onNavigateTab: (tab: NavTab) => void;
}

export const MatchesPage: React.FC<MatchesPageProps> = ({
  channels,
  favoriteKeys,
  onPlayChannel,
  onToggleFavorite,
  onNavigateTab,
}) => {
  const [addonFilter, setAddonFilter] = useState<string>('ALL');

  const matchEvents = useMemo(
    () => channels.filter((c) => c.isMatchEvent),
    [channels],
  );

  const broadcastHighlights = useMemo(
    () =>
      channels.filter(
        (c) =>
          c.isMatchEvent ||
          c.brand === 'BEIN_SPORTS' ||
          c.brand === 'ALWAN',
      ),
    [channels],
  );

  const activeList = matchEvents.length > 0 ? matchEvents : broadcastHighlights;

  const addonNames = useMemo(() => {
    const set = new Set<string>();
    activeList.forEach((c) => set.add(c.addonName));
    return Array.from(set);
  }, [activeList]);

  const visibleItems = useMemo(() => {
    if (addonFilter === 'ALL') return activeList;
    return activeList.filter((c) => c.addonName === addonFilter);
  }, [activeList, addonFilter]);

  return (
    <div className="space-y-6 pb-8">
      {/* Matchday Editorial Broadcast Header */}
      <section className="relative overflow-hidden rounded-xl border border-white/10 bg-[#0A1424] p-5 md:p-7">
        <img
          src={arenaBackdropImg}
          alt=""
          aria-hidden="true"
          className="pointer-events-none absolute inset-0 h-full w-full object-cover opacity-30"
        />
        <div
          aria-hidden="true"
          className="pointer-events-none absolute inset-0 bg-gradient-to-l from-[#060D1A]/95 via-[#060D1A]/80 to-[#060D1A]/40"
        />

        <div className="relative z-10 flex flex-wrap items-end justify-between gap-4">
          <div className="space-y-1.5">
            <div className="flex items-center gap-2 text-xs font-extrabold text-red-400">
              <Radio className="h-3.5 w-3.5" />
              <span>البث الرياضي المباشر</span>
            </div>
            <h1 className="text-2xl font-extrabold text-white md:text-3xl">
              المباريات والقنوات الناقلة
            </h1>
            <p className="max-w-2xl text-xs text-slate-300 md:text-sm">
              {matchEvents.length > 0
                ? 'المباريات والأحداث المباشرة المتاحة حالياً من إضافات Stremio المثبتة.'
                : 'القنوات الرياضية الرئيسية الناقلة للمباريات مباشرة عبر إضافات Stremio.'}
            </p>
          </div>

          {addonNames.length > 1 && (
            <div className="flex flex-wrap items-center gap-1.5 rounded-lg bg-[#060D1A]/90 p-1">
              <button
                type="button"
                onClick={() => setAddonFilter('ALL')}
                className={`tv-focus min-h-[36px] rounded-md px-3.5 text-xs font-bold whitespace-nowrap transition-colors ${
                  addonFilter === 'ALL'
                    ? 'accent-bg text-slate-950'
                    : 'text-slate-300 hover:text-white'
                }`}
              >
                كل المصادر
              </button>
              {addonNames.map((name) => (
                <button
                  key={name}
                  type="button"
                  onClick={() => setAddonFilter(name)}
                  className={`tv-focus min-h-[36px] rounded-md px-3.5 text-xs font-bold whitespace-nowrap transition-colors ${
                    addonFilter === name
                      ? 'accent-bg text-slate-950'
                      : 'text-slate-300 hover:text-white'
                  }`}
                >
                  {name}
                </button>
              ))}
            </div>
          )}
        </div>
      </section>

      {visibleItems.length > 0 ? (
        <div className="broadcast-surface overflow-hidden rounded-xl lg:grid lg:grid-cols-2 lg:divide-x lg:divide-x-reverse lg:divide-white/8">
          {visibleItems.map((item) => (
            <ChannelTile
              key={item.key}
              item={item}
              variant="row"
              isFavorite={favoriteKeys.has(item.key)}
              onPlay={onPlayChannel}
              onToggleFavorite={onToggleFavorite}
            />
          ))}
        </div>
      ) : (
        <div className="broadcast-surface rounded-xl p-10 text-center">
          <Trophy className="mx-auto mb-3 h-9 w-9 text-slate-400" />
          <h2 className="text-base font-extrabold text-white">
            لا توجد مباريات أو قنوات ناقلة متاحة حالياً
          </h2>
          <p className="mx-auto mt-1 max-w-md text-xs text-slate-400 md:text-sm">
            أضف إضافة Stremio تدعم القنوات الرياضية أو تأكد من تفعيل SONIX ADDONS من صفحة الإضافات.
          </p>
          <div className="mt-5 flex flex-wrap justify-center gap-3">
            <button
              type="button"
              onClick={() => onNavigateTab('addons')}
              className="tv-focus accent-bg flex min-h-[42px] items-center gap-2 rounded-lg px-5 text-xs font-extrabold text-slate-950"
            >
              <Puzzle className="h-4 w-4" />
              <span>فتح الإضافات</span>
            </button>
            <button
              type="button"
              onClick={() => onNavigateTab('channels')}
              className="tv-focus flex min-h-[42px] items-center gap-2 rounded-lg border border-white/15 bg-white/5 px-5 text-xs font-bold text-white"
            >
              <Tv className="h-4 w-4" />
              <span>عرض جميع القنوات</span>
            </button>
          </div>
        </div>
      )}
    </div>
  );
};
