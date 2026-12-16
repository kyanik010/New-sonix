import React, { useState } from 'react';
import { Heart, Play } from 'lucide-react';
import type { SportsChannelItem } from '../types/sonix';
import arenaBackdropImg from '../assets/images/arena_channel_backdrop_1797456402478.jpg';

interface ChannelTileProps {
  item: SportsChannelItem;
  isFavorite: boolean;
  variant?: 'tile' | 'row';
  onPlay: (item: SportsChannelItem) => void;
  onToggleFavorite: (key: string) => void;
}

export const ChannelTile: React.FC<ChannelTileProps> = ({
  item,
  isFavorite,
  variant = 'row',
  onPlay,
  onToggleFavorite,
}) => {
  const [logoFailed, setLogoFailed] = useState(false);

  const initials = item.name
    .replace(/beIN\s*SPORTS?/i, 'bS')
    .replace(/\[.*?\]/g, '')
    .trim()
    .slice(0, 3)
    .toUpperCase();

  if (variant === 'tile') {
    return (
      <article className="group relative flex w-[272px] shrink-0 snap-start flex-col overflow-hidden rounded-xl border border-white/10 bg-[#0A1424] transition-colors hover:border-white/25 sm:w-[296px]">
        <button
          type="button"
          onClick={() => onPlay(item)}
          className="tv-focus relative flex aspect-video w-full items-center justify-center overflow-hidden bg-[#060D1A] text-right"
        >
          <img
            src={item.poster || arenaBackdropImg}
            alt=""
            aria-hidden="true"
            referrerPolicy="no-referrer"
            className="h-full w-full object-cover opacity-55 transition-transform duration-300 group-hover:scale-[1.03]"
          />
          <div
            aria-hidden="true"
            className="absolute inset-0 bg-gradient-to-t from-[#060D1A] via-[#060D1A]/35 to-black/30"
          />

          {/* Top live broadcast signal */}
          <div className="absolute top-2.5 right-2.5 flex items-center gap-1.5 text-[11px] font-bold text-white">
            <span className="h-1.5 w-1.5 rounded-full bg-red-500" aria-hidden="true" />
            <span>مباشر</span>
          </div>

          {item.qualityLabel && (
            <span className="absolute top-2.5 left-2.5 text-[11px] font-extrabold tracking-wide text-slate-200 tabular-nums">
              {item.qualityLabel}
            </span>
          )}

          {/* Centered Channel Emblem */}
          <div className="relative z-10 flex h-14 w-24 items-center justify-center rounded-lg bg-[#060D1A]/80 p-2 ring-1 ring-white/12">
            {item.logo && !logoFailed ? (
              <img
                src={item.logo}
                alt={item.name}
                loading="lazy"
                referrerPolicy="no-referrer"
                onError={() => setLogoFailed(true)}
                className="h-full w-full object-contain"
              />
            ) : (
              <span className="text-sm font-extrabold tracking-wider text-slate-200">
                {initials || 'TV'}
              </span>
            )}
          </div>

          {/* Hover Play Affordance */}
          <div className="absolute bottom-2.5 left-2.5 flex h-9 w-9 items-center justify-center rounded-lg bg-[var(--sonix-accent)] text-slate-950 opacity-90 transition-transform group-hover:scale-105">
            <Play className="h-4 w-4 fill-current" />
          </div>
        </button>

        <div className="flex items-center justify-between gap-2 px-3.5 py-3">
          <button
            type="button"
            onClick={() => onPlay(item)}
            className="tv-focus min-w-0 flex-1 rounded text-right"
          >
            <h3 className="truncate text-sm font-bold text-white group-hover:text-[var(--sonix-accent)]">
              {item.name}
            </h3>
            <div className="mt-0.5 flex items-center gap-1.5 truncate text-xs text-slate-400">
              <span className="truncate">{item.catalogName || item.addonName}</span>
              {item.tournament && (
                <>
                  <span aria-hidden="true">·</span>
                  <span className="truncate">{item.tournament}</span>
                </>
              )}
            </div>
          </button>

          <button
            type="button"
            onClick={() => onToggleFavorite(item.key)}
            className="tv-focus flex h-10 w-10 shrink-0 items-center justify-center rounded-lg text-slate-400 transition-colors hover:bg-white/6 hover:text-rose-400"
            aria-label={isFavorite ? 'إزالة من المفضلة' : 'إضافة إلى المفضلة'}
          >
            <Heart className={`h-4 w-4 ${isFavorite ? 'fill-rose-500 text-rose-500' : ''}`} />
          </button>
        </div>
      </article>
    );
  }

  return (
    <div className="group flex min-h-[64px] items-center justify-between gap-3 border-b border-white/8 px-3 py-2.5 transition-colors hover:bg-white/[0.03]">
      <button
        type="button"
        onClick={() => onPlay(item)}
        className="tv-focus flex min-w-0 flex-1 items-center gap-3.5 rounded-lg text-right"
      >
        <div className="flex h-12 w-14 shrink-0 items-center justify-center overflow-hidden rounded-lg border border-white/10 bg-[#060D1A] p-1.5">
          {item.logo && !logoFailed ? (
            <img
              src={item.logo}
              alt={item.name}
              loading="lazy"
              referrerPolicy="no-referrer"
              onError={() => setLogoFailed(true)}
              className="h-full w-full object-contain"
            />
          ) : (
            <span className="text-xs font-extrabold tracking-wider text-slate-300">
              {initials || 'TV'}
            </span>
          )}
        </div>

        <div className="min-w-0 flex-1">
          {item.isMatchEvent && item.matchTeams ? (
            <div className="flex items-center gap-2 truncate text-sm font-bold text-white group-hover:text-[var(--sonix-accent)]">
              <span className="truncate">{item.matchTeams.home}</span>
              <span className="shrink-0 text-[11px] font-extrabold accent-text">×</span>
              <span className="truncate">{item.matchTeams.away}</span>
            </div>
          ) : (
            <h3 className="truncate text-sm font-bold text-white transition-colors group-hover:text-[var(--sonix-accent)]">
              {item.name}
            </h3>
          )}

          <div className="mt-0.5 flex flex-wrap items-center gap-x-2 text-xs text-slate-400">
            <span className="font-semibold text-red-400">مباشر</span>
            <span aria-hidden="true">·</span>
            <span className="truncate">{item.catalogName || item.addonName}</span>
            {item.qualityLabel && (
              <>
                <span aria-hidden="true">·</span>
                <span className="font-semibold text-slate-300 tabular-nums">
                  {item.qualityLabel}
                </span>
              </>
            )}
          </div>
        </div>
      </button>

      <div className="flex shrink-0 items-center gap-1.5">
        <button
          type="button"
          onClick={() => onToggleFavorite(item.key)}
          className="tv-focus flex h-10 w-10 items-center justify-center rounded-lg text-slate-400 transition-colors hover:bg-white/6 hover:text-rose-400"
          aria-label={isFavorite ? 'إزالة من المفضلة' : 'إضافة إلى المفضلة'}
        >
          <Heart className={`h-4 w-4 ${isFavorite ? 'fill-rose-500 text-rose-500' : ''}`} />
        </button>

        <button
          type="button"
          onClick={() => onPlay(item)}
          className="tv-focus flex h-10 items-center gap-1.5 rounded-lg border border-white/12 bg-[#0E1A2E] px-3.5 text-xs font-bold whitespace-nowrap text-white transition-colors hover:border-[var(--sonix-accent)] hover:bg-[var(--sonix-accent)] hover:text-slate-950"
        >
          <Play className="h-3.5 w-3.5 fill-current" />
          <span>مشاهدة</span>
        </button>
      </div>
    </div>
  );
};
