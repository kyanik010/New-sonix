import React from 'react';
import { Palette, RotateCcw, Sliders, Trash2 } from 'lucide-react';
import type { SonixPreferences } from '../types/sonix';
import { formatOffsetAr } from '../engine/syncPolicy';

interface SettingsPageProps {
  prefs: SonixPreferences;
  onUpdatePrefs: (patch: Partial<SonixPreferences>) => void;
  onClearHistory: () => void;
}

const THEMES: Array<{
  id: SonixPreferences['themeId'];
  name: string;
  swatch: string;
}> = [
  { id: 'emerald-pitch', name: 'أخضر الملاعب (الافتراضي)', swatch: '#10B981' },
  { id: 'midnight-stadium', name: 'أزرق الليل', swatch: '#38BDF8' },
  { id: 'gold-champions', name: 'ذهبي البطولات', swatch: '#E2B857' },
];

export const SettingsPage: React.FC<SettingsPageProps> = ({
  prefs,
  onUpdatePrefs,
  onClearHistory,
}) => {
  return (
    <div className="mx-auto max-w-3xl space-y-6 pb-8">
      <div className="border-b border-white/8 pb-4">
        <h1 className="text-2xl font-extrabold text-white md:text-3xl">
          إعدادات المنصة والتشغيل
        </h1>
        <p className="mt-1 text-xs text-slate-400 md:text-sm">
          تخصيص مظهر منصة SONIX SPORTS وتفضيلات البث المباشر والتعليق الصوتي.
        </p>
      </div>

      {/* Theme Selection */}
      <section className="broadcast-surface space-y-4 rounded-xl p-5">
        <div className="flex items-center gap-2 text-sm font-extrabold text-white">
          <Palette className="h-4 w-4 accent-text" />
          <span>مظهر الواجهة الرياضية</span>
        </div>

        <div className="grid gap-3 sm:grid-cols-3">
          {THEMES.map((t) => {
            const active = prefs.themeId === t.id;
            return (
              <button
                key={t.id}
                type="button"
                onClick={() => onUpdatePrefs({ themeId: t.id })}
                className={`tv-focus flex min-h-[50px] items-center gap-3 rounded-lg border px-3.5 py-2 text-right transition-colors ${
                  active
                    ? 'accent-soft border text-white'
                    : 'border-white/10 bg-[#060D1A] text-slate-300 hover:text-white'
                }`}
              >
                <span
                  className="h-4 w-4 shrink-0 rounded-full ring-2 ring-white/20"
                  style={{ backgroundColor: t.swatch }}
                />
                <span className="text-xs font-bold">{t.name}</span>
              </button>
            );
          })}
        </div>
      </section>

      {/* Sports Catalog & Audio Preferences */}
      <section className="broadcast-surface divide-y divide-white/8 overflow-hidden rounded-xl">
        <div className="flex items-center gap-2 px-5 py-4 text-sm font-extrabold text-white">
          <Sliders className="h-4 w-4 accent-text" />
          <span>تفضيلات القنوات والتعليق الصوتي</span>
        </div>

        <label className="flex cursor-pointer items-center justify-between gap-4 px-5 py-4">
          <div>
            <div className="text-sm font-bold text-white">تصفية القنوات الرياضية فقط</div>
            <div className="text-xs text-slate-400">
              التركيز على القنوات والمباريات الرياضية وإخفاء القنوات غير الرياضية
            </div>
          </div>
          <input
            type="checkbox"
            checked={prefs.showSportsOnly}
            onChange={(e) => onUpdatePrefs({ showSportsOnly: e.target.checked })}
            className="tv-focus h-5 w-5 accent-emerald-400"
          />
        </label>

        <label className="flex cursor-pointer items-center justify-between gap-4 px-5 py-4">
          <div>
            <div className="text-sm font-bold text-white">
              تفعيل تعزيز صوت التعليق الخارجي (+5dB)
            </div>
            <div className="text-xs text-slate-400">
              رفع وضوح صوت المعلق فوق أصوات الجماهير عند تفعيل التعليق الخارجي
            </div>
          </div>
          <input
            type="checkbox"
            checked={prefs.loudnessBoostEnabled}
            onChange={(e) => onUpdatePrefs({ loudnessBoostEnabled: e.target.checked })}
            className="tv-focus h-5 w-5 accent-emerald-400"
          />
        </label>

        <div className="flex flex-wrap items-center justify-between gap-3 px-5 py-4">
          <div>
            <div className="text-sm font-bold text-white">المزامنة الافتراضية للتعليق</div>
            <div className="text-xs tabular-nums accent-text">
              {formatOffsetAr(prefs.syncOffsetMs)}
            </div>
          </div>
          <button
            type="button"
            onClick={() => onUpdatePrefs({ syncOffsetMs: 0 })}
            className="tv-focus flex min-h-[38px] items-center gap-1.5 rounded-lg border border-white/12 bg-[#060D1A] px-3.5 text-xs font-bold text-white hover:bg-white/10"
          >
            <RotateCcw className="h-3.5 w-3.5" />
            <span>إعادة التصفير (0.0 ث)</span>
          </button>
        </div>
      </section>

      {/* Cache & History */}
      <section className="broadcast-surface flex flex-wrap items-center justify-between gap-4 rounded-xl p-5">
        <div>
          <h2 className="text-sm font-extrabold text-white">سجل المشاهدة والذاكرة المؤقتة</h2>
          <p className="mt-0.5 text-xs text-slate-400">
            مسح قائمة القنوات المشاهدة مؤخراً دون حذف إضافات Stremio المثبتة.
          </p>
        </div>
        <button
          type="button"
          onClick={onClearHistory}
          className="tv-focus flex min-h-[40px] items-center gap-2 rounded-lg border border-rose-500/30 bg-rose-500/15 px-4 text-xs font-bold text-rose-200 hover:bg-rose-500/25"
        >
          <Trash2 className="h-4 w-4" />
          <span>مسح السجل</span>
        </button>
      </section>
    </div>
  );
};
