import type {
  SonixAddonControlState,
  SonixPreferences,
  SportsChannelItem,
  StremioAddon,
} from '../types/sonix';
import { ensureDefaultAddons } from './addonPolicy';

const KEYS = {
  ADDONS: 'sonix_web_addons_v1',
  CONTROL: 'sonix_web_control_v1',
  PREFS: 'sonix_web_prefs_v1',
  FAVORITES: 'sonix_web_favorites_v1',
  RECENT: 'sonix_web_recent_v1',
  DEVICE_UID: 'sonix_web_device_uid_v1',
};

export const DEFAULT_PREFS: SonixPreferences = {
  themeId: 'emerald-pitch',
  showSportsOnly: true,
  preferProxyForStreams: false,
  loudnessBoostEnabled: true,
  externalAudioVolume: 100,
  syncOffsetMs: 0,
};

function safeReadJson<T>(key: string, fallback: T): T {
  try {
    const raw = window.localStorage.getItem(key);
    if (!raw) return fallback;
    return JSON.parse(raw) as T;
  } catch {
    return fallback;
  }
}

function safeWriteJson(key: string, value: unknown): void {
  try {
    window.localStorage.setItem(key, JSON.stringify(value));
  } catch {
    // ignore storage quota errors
  }
}

export function getOrCreateDeviceUid(): string {
  try {
    const existing = window.localStorage.getItem(KEYS.DEVICE_UID);
    if (existing && existing.length >= 12) return existing;
    const generated =
      typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
        ? `web-${crypto.randomUUID()}`
        : `web-${Date.now()}-${Math.random().toString(36).slice(2, 12)}`;
    window.localStorage.setItem(KEYS.DEVICE_UID, generated);
    return generated;
  } catch {
    return `web-${Date.now()}-fallback`;
  }
}

export function loadControlState(): SonixAddonControlState | null {
  return safeReadJson<SonixAddonControlState | null>(KEYS.CONTROL, null);
}

export function saveControlState(state: SonixAddonControlState): void {
  safeWriteJson(KEYS.CONTROL, state);
}

export function loadInstalledAddons(): StremioAddon[] {
  const stored = safeReadJson<StremioAddon[]>(KEYS.ADDONS, []);
  const control = loadControlState();
  const normalized = ensureDefaultAddons(Array.isArray(stored) ? stored : [], control);
  saveInstalledAddons(normalized);
  return normalized;
}

export function saveInstalledAddons(addons: StremioAddon[]): StremioAddon[] {
  const control = loadControlState();
  const normalized = ensureDefaultAddons(addons, control);
  safeWriteJson(KEYS.ADDONS, normalized);
  return normalized;
}

export function loadPreferences(): SonixPreferences {
  const stored = safeReadJson<Partial<SonixPreferences>>(KEYS.PREFS, {});
  return {
    ...DEFAULT_PREFS,
    ...stored,
    externalAudioVolume: Math.max(0, Math.min(100, Number(stored.externalAudioVolume ?? 100))),
    syncOffsetMs: Math.max(-10000, Math.min(10000, Number(stored.syncOffsetMs ?? 0))),
  };
}

export function savePreferences(prefs: SonixPreferences): void {
  safeWriteJson(KEYS.PREFS, prefs);
}

export function loadFavoriteKeys(): string[] {
  const arr = safeReadJson<string[]>(KEYS.FAVORITES, []);
  return Array.isArray(arr) ? arr : [];
}

export function saveFavoriteKeys(keys: string[]): void {
  safeWriteJson(KEYS.FAVORITES, keys.slice(0, 200));
}

export function loadRecentChannels(): SportsChannelItem[] {
  const arr = safeReadJson<SportsChannelItem[]>(KEYS.RECENT, []);
  return Array.isArray(arr) ? arr : [];
}

export function pushRecentChannel(channel: SportsChannelItem): SportsChannelItem[] {
  const existing = loadRecentChannels().filter((c) => c.key !== channel.key);
  const next = [channel, ...existing].slice(0, 16);
  safeWriteJson(KEYS.RECENT, next);
  return next;
}

export function clearAllWebCache(): void {
  try {
    window.localStorage.removeItem(KEYS.RECENT);
    window.localStorage.removeItem(KEYS.CONTROL);
  } catch {
    // ignore
  }
}
