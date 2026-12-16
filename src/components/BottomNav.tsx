import React from 'react';
import { Home, Puzzle, Settings, Trophy, Tv } from 'lucide-react';
import type { NavTab } from '../types/sonix';

interface BottomNavProps {
  activeTab: NavTab;
  onSelectTab: (tab: NavTab) => void;
}

const ITEMS: Array<{ id: NavTab; label: string; icon: React.ComponentType<{ className?: string }> }> = [
  { id: 'home', label: 'البث', icon: Home },
  { id: 'matches', label: 'المباريات', icon: Trophy },
  { id: 'channels', label: 'القنوات', icon: Tv },
  { id: 'addons', label: 'الإضافات', icon: Puzzle },
  { id: 'settings', label: 'الإعدادات', icon: Settings },
];

export const BottomNav: React.FC<BottomNavProps> = ({ activeTab, onSelectTab }) => {
  return (
    <nav
      aria-label="شريط التنقل السفلي"
      className="fixed inset-x-0 bottom-0 z-40 border-t border-white/10 bg-[#060D1A]/95 backdrop-blur-md md:hidden"
    >
      <div className="mx-auto grid h-14 max-w-lg grid-cols-5">
        {ITEMS.map((item) => {
          const Icon = item.icon;
          const active = activeTab === item.id;
          return (
            <button
              key={item.id}
              type="button"
              onClick={() => onSelectTab(item.id)}
              className={`tv-focus relative flex flex-col items-center justify-center gap-1 transition-colors ${
                active ? 'accent-text' : 'text-slate-400 hover:text-slate-200'
              }`}
            >
              {active && (
                <span
                  aria-hidden="true"
                  className="accent-bg absolute top-0 h-[2px] w-8 rounded-full"
                />
              )}
              <Icon className="h-[18px] w-[18px]" />
              <span className="text-[10px] font-semibold leading-none whitespace-nowrap">
                {item.label}
              </span>
            </button>
          );
        })}
      </div>
    </nav>
  );
};
