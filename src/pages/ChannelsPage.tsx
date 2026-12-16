import React, { useMemo, useState } from 'react';
import { Star, Tv } from 'lucide-react';
import type { SportsChannelItem } from '../types/sonix';
import { ChannelTile } from '../components/ChannelTile';

interface ChannelsPageProps {
  channels: SportsChannelItem[];
  favoriteKeys: Set<string>;
  onPlayChannel: (item: SportsChannelItem) => void;
  onToggleFavorite: (key: string) => void;
}

type ChannelGroupFilter = 'ALL' | 'FAVORITES' | 'BEIN_SPORTS' | 'ALWAN' | 'SPORTS_OTHER';

export const ChannelsPage: React.FC<ChannelsPageProps> = ({
  channels,
  favoriteKeys,
  onPlayChannel,
  onToggleFavorite,
}) => {
  const [groupFilter, setGroupFilter] = useState<ChannelGroupFilter>('ALL');
  const [catalogFilter, setCatalogFilter] = useState<string>('ALL');

  const catalogNames = useMemo(() => {
    const set = new Set<string>();
    channels.forEach((c) => {
      if (c.catalogName) set.add(c.catalogName);
    });
    return Array.from(set);
  }, [channels]);

  const filtered = useMemo(() => {
    return channels.filter((ch) => {
      if (groupFilter === 'FAVORITES' && !favoriteKeys.has(ch.key)) return false;
      if (
        (groupFilter === 'BEIN_SPORTS' ||
          groupFilter === 'ALWAN' ||
          groupFilter === 'SPORTS_OTHER') &&
        ch.brand !== groupFilter
      ) {
        return false;
      }
      if (catalogFilter !== 'ALL' && ch.catalogName !== catalogFilter) return false;
      return true;
    });
  }, [channels, groupFilter, catalogFilter, favoriteKeys]);

  const tabs: Array<{ id: ChannelGroupFilter; label: string }> = [
    { id: 'ALL', label: `الكل (${channels.length})` },
    { id: 'FAVORITES', label: `المفضلة (${channels.filter((c) => favoriteKeys.has(c.key)).length})` },
    { id: 'BEIN_SPORTS', label: 'beIN SPORTS' },
    { id: 'ALWAN', label: 'ALWAN' },
    { id: 'SPORTS_OTHER', label: 'قنوات أخرى' },
  ];

  return (
    <div className="space-y-6 pb-8">
      <div className="flex flex-wrap items-end justify-between gap-4 border-b border-white/8 pb-4">
        <div>
          <h1 className="text-2xl font-extrabold text-white md:text-3xl">
            دليل القنوات الرياضية
          </h1>
          <p className="mt-1 text-xs text-slate-400 md:text-sm">
            اختر أي قناة لفتح المشغل السينمائي والتحكم بالتعليق الصوتي ومصادر البث مباشرة.
          </p>
        </div>

        {catalogNames.length > 1 && (
          <select
            value={catalogFilter}
            onChange={(e) => setCatalogFilter(e.target.value)}
            className="tv-focus h-10 rounded-lg border border-white/12 bg-[#0A1424] px-3.5 text-xs font-bold text-white focus:border-[var(--sonix-accent)] focus:outline-none"
            aria-label="تصفية حسب الكتالوج"
          >
            <option value="ALL">جميع الكتالوجات</option>
            {catalogNames.map((name) => (
              <option key={name} value={name}>
                {name}
              </option>
            ))}
          </select>
        )}
      </div>

      <div className="no-scrollbar flex items-center gap-1.5 overflow-x-auto pb-1">
        {tabs.map((t) => (
          <button
            key={t.id}
            type="button"
            onClick={() => setGroupFilter(t.id)}
            className={`tv-focus flex min-h-[38px] shrink-0 items-center gap-1.5 rounded-lg border px-4 text-xs font-bold whitespace-nowrap transition-colors ${
              groupFilter === t.id
                ? 'accent-bg border-transparent text-slate-950'
                : 'border-white/10 bg-[#0A1424] text-slate-300 hover:border-white/25 hover:text-white'
            }`}
          >
            {t.id === 'FAVORITES' && <Star className="h-3.5 w-3.5" />}
            <span>{t.label}</span>
          </button>
        ))}
      </div>

      {filtered.length > 0 ? (
        <div className="broadcast-surface overflow-hidden rounded-xl lg:grid lg:grid-cols-2 lg:divide-x lg:divide-x-reverse lg:divide-white/8">
          {filtered.map((ch) => (
            <ChannelTile
              key={ch.key}
              item={ch}
              variant="row"
              isFavorite={favoriteKeys.has(ch.key)}
              onPlay={onPlayChannel}
              onToggleFavorite={onToggleFavorite}
            />
          ))}
        </div>
      ) : (
        <div className="broadcast-surface rounded-xl p-10 text-center text-slate-400">
          <Tv className="mx-auto mb-2.5 h-8 w-8 text-slate-500" />
          <p className="text-sm font-semibold">لا توجد قنوات مطابقة للتصفية الحالية.</p>
        </div>
      )}
    </div>
  );
};
