import React, { useState } from 'react';
import {
  AlertCircle,
  Check,
  Globe,
  Headphones,
  Loader2,
  Plus,
  Power,
  Puzzle,
  RefreshCw,
  Trash2,
} from 'lucide-react';
import type { StremioAddon } from '../types/sonix';
import { SONIX_ADDONS_ID, isAudioAddon } from '../services/addonPolicy';

interface AddonsPageProps {
  addons: StremioAddon[];
  marketOfficial: StremioAddon[];
  marketCommunity: StremioAddon[];
  marketLoading: boolean;
  marketWarning: string | null;
  onLoadMarket: () => void;
  onInstallFromUrl: (url: string) => Promise<void>;
  onInstallAddonObject: (addon: StremioAddon) => Promise<void>;
  onToggleAddon: (idOrKey: string) => void;
  onRefreshAddon: (addon: StremioAddon) => Promise<void>;
  onRemoveAddon: (idOrKey: string) => void;
}

type AddonTab = 'installed' | 'official' | 'community' | 'manual';

export const AddonsPage: React.FC<AddonsPageProps> = ({
  addons,
  marketOfficial,
  marketCommunity,
  marketLoading,
  marketWarning,
  onLoadMarket,
  onInstallFromUrl,
  onInstallAddonObject,
  onToggleAddon,
  onRefreshAddon,
  onRemoveAddon,
}) => {
  const [tab, setTab] = useState<AddonTab>('installed');
  const [manualUrl, setManualUrl] = useState('');
  const [busyId, setBusyId] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<{ type: 'ok' | 'err'; text: string } | null>(null);

  const installedIds = new Set(addons.map((a) => a.id.toLowerCase()));

  const handleManualSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!manualUrl.trim()) return;
    setBusyId('manual');
    setFeedback(null);
    try {
      await onInstallFromUrl(manualUrl.trim());
      setManualUrl('');
      setFeedback({ type: 'ok', text: 'تم تثبيت الإضافة بنجاح وتحديث الكتالوجات.' });
      setTab('installed');
    } catch (err) {
      setFeedback({
        type: 'err',
        text: err instanceof Error ? err.message : 'تعذر تثبيت الإضافة من الرابط.',
      });
    } finally {
      setBusyId(null);
    }
  };

  const handleSwitchTab = (next: AddonTab) => {
    setTab(next);
    if ((next === 'official' || next === 'community') && marketOfficial.length === 0 && !marketLoading) {
      onLoadMarket();
    }
  };

  const renderMarketList = (list: StremioAddon[]) => {
    if (marketLoading) {
      return (
        <div className="flex flex-col items-center justify-center gap-3 py-14">
          <Loader2 className="h-7 w-7 animate-spin accent-text" />
          <p className="text-sm font-semibold text-slate-300">
            جارٍ تحميل إضافات Stremio الرياضية والتلفزيونية...
          </p>
        </div>
      );
    }
    if (list.length === 0) {
      return (
        <div className="broadcast-surface rounded-xl p-8 text-center text-sm text-slate-400">
          لا توجد إضافات متاحة حالياً في هذا القسم.
        </div>
      );
    }
    return (
      <div className="broadcast-surface divide-y divide-white/8 overflow-hidden rounded-xl">
        {list.map((item) => {
          const isInstalled = installedIds.has(item.id.toLowerCase());
          const isBusy = busyId === item.id;
          return (
            <div
              key={`${item.id}::${item.url}`}
              className="flex flex-col justify-between gap-3 p-4 sm:flex-row sm:items-center"
            >
              <div className="min-w-0 flex-1 space-y-1">
                <div className="flex items-center gap-2">
                  <h3 className="truncate text-sm font-extrabold text-white">{item.name}</h3>
                  {item.version && (
                    <span className="text-[11px] font-bold tabular-nums text-slate-400">
                      v{item.version}
                    </span>
                  )}
                </div>
                <p className="line-clamp-2 text-xs text-slate-400">
                  {item.description || item.url}
                </p>
                <div className="text-[11px] text-slate-500">
                  {item.types.join(', ')} · {item.resources.join(', ')}
                </div>
              </div>

              <button
                type="button"
                disabled={isInstalled || isBusy}
                onClick={async () => {
                  setBusyId(item.id);
                  setFeedback(null);
                  try {
                    await onInstallAddonObject(item);
                    setFeedback({ type: 'ok', text: `تم تثبيت ${item.name}` });
                  } catch (err) {
                    setFeedback({
                      type: 'err',
                      text: err instanceof Error ? err.message : 'فشل تثبيت الإضافة',
                    });
                  } finally {
                    setBusyId(null);
                  }
                }}
                className={`tv-focus flex min-h-[40px] shrink-0 items-center justify-center gap-1.5 rounded-lg px-4 text-xs font-extrabold whitespace-nowrap ${
                  isInstalled
                    ? 'border border-emerald-500/30 bg-emerald-500/10 text-emerald-300'
                    : 'accent-bg text-slate-950'
                }`}
              >
                {isBusy ? (
                  <Loader2 className="h-4 w-4 animate-spin" />
                ) : isInstalled ? (
                  <>
                    <Check className="h-4 w-4" />
                    <span>مثبتة</span>
                  </>
                ) : (
                  <>
                    <Plus className="h-4 w-4" />
                    <span>تثبيت الإضافة</span>
                  </>
                )}
              </button>
            </div>
          );
        })}
      </div>
    );
  };

  return (
    <div className="space-y-6 pb-8">
      <div className="border-b border-white/8 pb-4">
        <h1 className="text-2xl font-extrabold text-white md:text-3xl">
          إضافات Stremio و SONIX ADDONS
        </h1>
        <p className="mt-1 text-xs text-slate-400 md:text-sm">
          إدارة إضافات القنوات الرياضية المباشرة وإضافات التعليق الصوتي الخارجي (Audio Addons).
        </p>
      </div>

      {feedback && (
        <div
          className={`flex items-center gap-2 rounded-xl border px-4 py-3 text-xs font-bold ${
            feedback.type === 'ok'
              ? 'border-emerald-500/30 bg-emerald-500/10 text-emerald-200'
              : 'border-rose-500/30 bg-rose-500/10 text-rose-200'
          }`}
        >
          <AlertCircle className="h-4 w-4 shrink-0" />
          <span>{feedback.text}</span>
        </div>
      )}

      {marketWarning && (tab === 'official' || tab === 'community') && (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 px-4 py-2.5 text-xs text-amber-200">
          {marketWarning}
        </div>
      )}

      <div className="no-scrollbar flex items-center gap-1.5 overflow-x-auto pb-1">
        {(
          [
            { id: 'installed', label: `المثبتة (${addons.length})` },
            { id: 'official', label: 'السوق الرسمي' },
            { id: 'community', label: 'إضافات المجتمع' },
            { id: 'manual', label: 'تثبيت عبر رابط' },
          ] as const
        ).map((t) => (
          <button
            key={t.id}
            type="button"
            onClick={() => handleSwitchTab(t.id)}
            className={`tv-focus min-h-[38px] shrink-0 rounded-lg border px-4 text-xs font-bold whitespace-nowrap transition-colors ${
              tab === t.id
                ? 'accent-bg border-transparent text-slate-950'
                : 'border-white/10 bg-[#0A1424] text-slate-300 hover:border-white/25 hover:text-white'
            }`}
          >
            {t.label}
          </button>
        ))}
      </div>

      {tab === 'installed' && (
        <div className="broadcast-surface divide-y divide-white/8 overflow-hidden rounded-xl">
          {addons.map((addon) => {
            const addonKey = `${addon.id}::${addon.url}`;
            const isDefaultSonix =
              addon.source === 'DEFAULT' && addon.id.toLowerCase() === SONIX_ADDONS_ID;
            const supportsAudio = isAudioAddon(addon);
            const isBusy = busyId === addonKey;
            return (
              <div
                key={addonKey}
                className="flex flex-col justify-between gap-4 p-4 md:flex-row md:items-center"
              >
                <div className="min-w-0 flex-1 space-y-1">
                  <div className="flex flex-wrap items-center gap-2">
                    <Puzzle className="h-4 w-4 shrink-0 accent-text" />
                    <h3 className="text-sm font-extrabold text-white">{addon.name}</h3>
                    {addon.version && (
                      <span className="text-[11px] font-bold tabular-nums text-slate-400">
                        v{addon.version}
                      </span>
                    )}
                  </div>

                  <p className="text-xs text-slate-400">
                    {addon.description || 'إضافة بث مباشر Stremio'}
                  </p>

                  <div className="flex flex-wrap items-center gap-x-2 text-[11px] font-semibold text-slate-400">
                    {isDefaultSonix && <span className="accent-text">مثبتة تلقائياً</span>}
                    {isDefaultSonix && supportsAudio && <span aria-hidden="true">·</span>}
                    {supportsAudio && (
                      <span className="inline-flex items-center gap-1 text-emerald-300">
                        <Headphones className="h-3 w-3" />
                        <span>تدعم Audio Addons</span>
                      </span>
                    )}
                    <span aria-hidden="true">·</span>
                    <span className="tabular-nums">الكتالوجات: {addon.catalogs.length}</span>
                  </div>
                </div>

                <div className="flex shrink-0 items-center gap-2">
                  <button
                    type="button"
                    onClick={() => onToggleAddon(addonKey)}
                    className={`tv-focus flex min-h-[38px] items-center justify-center gap-1.5 rounded-lg border px-3.5 text-xs font-bold whitespace-nowrap ${
                      addon.enabled
                        ? 'border-emerald-500/35 bg-emerald-500/12 text-emerald-200'
                        : 'border-white/10 bg-[#060D1A] text-slate-400'
                    }`}
                  >
                    <Power className="h-3.5 w-3.5" />
                    <span>{addon.enabled ? 'مفعّلة' : 'معطّلة'}</span>
                  </button>

                  <button
                    type="button"
                    disabled={isBusy}
                    onClick={async () => {
                      setBusyId(addonKey);
                      setFeedback(null);
                      try {
                        await onRefreshAddon(addon);
                        setFeedback({ type: 'ok', text: `تم تحديث ${addon.name}` });
                      } catch (err) {
                        setFeedback({
                          type: 'err',
                          text: err instanceof Error ? err.message : 'تعذر التحديث',
                        });
                      } finally {
                        setBusyId(null);
                      }
                    }}
                    className="tv-focus flex h-[38px] w-[38px] items-center justify-center rounded-lg border border-white/10 bg-[#060D1A] text-slate-200 hover:bg-white/10"
                    aria-label="تحديث الإضافة"
                  >
                    <RefreshCw className={`h-4 w-4 ${isBusy ? 'animate-spin' : ''}`} />
                  </button>

                  {!isDefaultSonix && (
                    <button
                      type="button"
                      onClick={() => onRemoveAddon(addonKey)}
                      className="tv-focus flex h-[38px] w-[38px] items-center justify-center rounded-lg border border-rose-500/25 bg-rose-500/10 text-rose-300 hover:bg-rose-500/20"
                      aria-label="حذف الإضافة"
                    >
                      <Trash2 className="h-4 w-4" />
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}

      {tab === 'official' && renderMarketList(marketOfficial)}
      {tab === 'community' && renderMarketList(marketCommunity)}

      {tab === 'manual' && (
        <form
          onSubmit={handleManualSubmit}
          className="broadcast-surface max-w-xl space-y-4 rounded-xl p-5"
        >
          <div className="flex items-center gap-2 text-sm font-extrabold text-white">
            <Globe className="h-4 w-4 accent-text" />
            <span>تثبيت إضافة Stremio عبر رابط Manifest</span>
          </div>
          <p className="text-xs text-slate-400">
            أدخل رابط الإضافة بصيغة <code className="text-slate-200">manifest.json</code> ليتم فحصه وتفعيله فوراً.
          </p>
          <input
            type="url"
            dir="ltr"
            required
            value={manualUrl}
            onChange={(e) => setManualUrl(e.target.value)}
            placeholder="https://.../manifest.json"
            className="tv-focus h-11 w-full rounded-lg border border-white/12 bg-[#060D1A] px-3.5 text-sm text-white placeholder-slate-500 focus:border-[var(--sonix-accent)] focus:outline-none"
          />
          <button
            type="submit"
            disabled={busyId === 'manual'}
            className="tv-focus accent-bg flex min-h-[42px] items-center justify-center gap-2 rounded-lg px-6 text-xs font-extrabold text-slate-950 disabled:opacity-60"
          >
            {busyId === 'manual' ? (
              <Loader2 className="h-4 w-4 animate-spin" />
            ) : (
              <Plus className="h-4 w-4" />
            )}
            <span>تثبيت الإضافة</span>
          </button>
        </form>
      )}
    </div>
  );
};
