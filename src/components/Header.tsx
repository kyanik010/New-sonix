import React, { useState } from 'react';
import { RefreshCw, Search, X } from 'lucide-react';
import type { NavTab } from '../types/sonix';
import { SonixLogo } from './SonixLogo';

interface HeaderProps {
  activeTab: NavTab;
  onSelectTab: (tab: NavTab) => void;
  searchQuery: string;
  onSearchChange: (q: string) => void;
  isSyncing: boolean;
  onRefresh: () => void;
}

const DESKTOP_NAV: Array<{ id: NavTab; label: string }> = [
  { id: 'home', label: 'البث المباشر' },
  { id: 'matches', label: 'المباريات' },
  { id: 'channels', label: 'القنوات' },
  { id: 'addons', label: 'الإضافات' },
  { id: 'settings', label: 'الإعدادات' },
];

export const Header: React.FC<HeaderProps> = ({
  activeTab,
  onSelectTab,
  searchQuery,
  onSearchChange,
  isSyncing,
  onRefresh,
}) => {
  const [mobileSearchOpen, setMobileSearchOpen] = useState(false);

  return (
    <header className="sticky top-0 z-40 border-b border-white/8 bg-[#060D1A]/95 backdrop-blur-md">
      <div className="mx-auto flex h-14 max-w-[1600px] items-center justify-between gap-6 px-4 md:h-16 md:px-6">
        {/* Zone 1: Brand Wordmark */}
        <button
          type="button"
          onClick={() => onSelectTab('home')}
          className="tv-focus flex min-h-[40px] shrink-0 items-center rounded-md text-right"
          aria-label="العودة إلى البث المباشر"
        >
          <SonixLogo />
        </button>

        {/* Zone 2: Clean Typographic Nav Links */}
        <nav className="hidden items-center gap-6 md:flex" aria-label="التنقل الرئيسي">
          {DESKTOP_NAV.map((item) => {
            const isActive = activeTab === item.id;
            return (
              <button
                key={item.id}
                type="button"
                onClick={() => onSelectTab(item.id)}
                className={`tv-focus relative flex h-16 shrink-0 items-center whitespace-nowrap px-1 text-sm font-semibold transition-colors ${
                  isActive ? 'text-white' : 'text-slate-400 hover:text-slate-100'
                }`}
              >
                <span>{item.label}</span>
                {isActive && (
                  <span
                    aria-hidden="true"
                    className="accent-bg absolute inset-x-0 bottom-0 h-[2px]"
                  />
                )}
              </button>
            );
          })}
        </nav>

        {/* Zone 3: Channel Search & Sync */}
        <div className="flex shrink-0 items-center gap-2">
          <div className="relative hidden w-56 lg:block xl:w-64">
            <Search className="pointer-events-none absolute top-1/2 right-3 h-4 w-4 -translate-y-1/2 text-slate-400" />
            <input
              type="search"
              value={searchQuery}
              onChange={(e) => onSearchChange(e.target.value)}
              placeholder="بحث في القنوات..."
              className="tv-focus h-9 w-full rounded-lg border border-white/10 bg-[#0A1424] pr-9 pl-7 text-xs text-white placeholder-slate-400 transition-colors focus:border-[var(--sonix-accent)] focus:outline-none"
            />
            {searchQuery && (
              <button
                type="button"
                onClick={() => onSearchChange('')}
                className="tv-focus absolute top-1/2 left-2 -translate-y-1/2 rounded text-slate-400 hover:text-white"
                aria-label="مسح البحث"
              >
                <X className="h-3.5 w-3.5" />
              </button>
            )}
          </div>

          <button
            type="button"
            onClick={() => setMobileSearchOpen((v) => !v)}
            className="tv-focus flex h-10 w-10 items-center justify-center rounded-lg border border-white/10 bg-[#0A1424] text-slate-200 transition-colors hover:bg-white/10 lg:hidden"
            aria-label="بحث عن قناة"
          >
            {mobileSearchOpen ? <X className="h-4 w-4" /> : <Search className="h-4 w-4" />}
          </button>

          <button
            type="button"
            onClick={onRefresh}
            disabled={isSyncing}
            className="tv-focus flex h-10 min-w-[40px] items-center justify-center gap-2 rounded-lg border border-white/10 bg-[#0A1424] px-3 text-xs font-semibold whitespace-nowrap text-slate-200 transition-colors hover:border-white/20 hover:bg-white/10 disabled:opacity-55"
            title="تحديث القنوات والإضافات"
            aria-label="تحديث القنوات"
          >
            <RefreshCw className={`h-3.5 w-3.5 ${isSyncing ? 'animate-spin accent-text' : ''}`} />
            <span className="hidden sm:inline">تحديث البث</span>
          </button>
        </div>
      </div>

      {mobileSearchOpen && (
        <div className="border-t border-white/8 bg-[#081120] px-4 py-2.5 lg:hidden">
          <div className="relative">
            <Search className="pointer-events-none absolute top-1/2 right-3 h-4 w-4 -translate-y-1/2 text-slate-400" />
            <input
              type="search"
              autoFocus
              value={searchQuery}
              onChange={(e) => onSearchChange(e.target.value)}
              placeholder="ابحث عن قناة رياضية أو مباراة..."
              className="tv-focus h-10 w-full rounded-lg border border-white/12 bg-[#060D1A] pr-9 pl-9 text-sm text-white placeholder-slate-400 focus:border-[var(--sonix-accent)] focus:outline-none"
            />
            {searchQuery && (
              <button
                type="button"
                onClick={() => onSearchChange('')}
                className="tv-focus absolute top-1/2 left-2.5 -translate-y-1/2 rounded p-1 text-slate-400 hover:text-white"
                aria-label="مسح النص"
              >
                <X className="h-4 w-4" />
              </button>
            )}
          </div>
        </div>
      )}
    </header>
  );
};
