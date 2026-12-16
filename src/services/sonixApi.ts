import type {
  AddonSource,
  AddonStreamSource,
  ExternalAudioChannel,
  SonixAddonControlState,
  SportsChannelItem,
  StremioAddon,
  StremioCatalogMeta,
} from '../types/sonix';
import {
  DEFAULT_SONIX_MANIFEST_URL,
  FALLBACK_SONIX_MANIFEST_URL,
  SONIX_ADDONS_ID,
  buildAudioAddonChannels,
  isAudioAddon,
  isSportsChannelOrEvent,
  isSportsTvAddon,
  selectArabiaTvCatalog,
  toAudioCandidatesFromStreams,
  toSportsChannelItem,
} from './addonPolicy';

async function postJson<T>(url: string, body: unknown): Promise<T> {
  const res = await fetch(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body),
  });
  const data = (await res.json().catch(() => ({}))) as T & { error?: string };
  if (!res.ok) {
    throw new Error(data.error || `خطأ في الاتصال بالخادم (HTTP ${res.status})`);
  }
  return data;
}

export async function fetchManifest(
  url: string,
  source: AddonSource = 'CUSTOM',
): Promise<StremioAddon> {
  const data = await postJson<{ addon: StremioAddon }>('/api/addons/manifest', { url, source });
  return data.addon;
}

export async function fetchManifestWithSonixFallback(
  addon: StremioAddon,
): Promise<StremioAddon> {
  try {
    return await fetchManifest(addon.url, addon.source);
  } catch (err) {
    if (
      addon.id.toLowerCase() === SONIX_ADDONS_ID &&
      addon.url.trim().toLowerCase() === DEFAULT_SONIX_MANIFEST_URL.toLowerCase()
    ) {
      const fallback = await fetchManifest(FALLBACK_SONIX_MANIFEST_URL, 'DEFAULT');
      return {
        ...fallback,
        name: addon.name || fallback.name,
        description: addon.description || fallback.description,
      };
    }
    throw err;
  }
}

export async function fetchMarketAddons(): Promise<{
  official: StremioAddon[];
  community: StremioAddon[];
  warningMessage: string | null;
}> {
  return postJson('/api/addons/market', {});
}

export async function fetchCatalogMetas(params: {
  manifestUrl: string;
  catalogId: string;
  type?: string;
  extraQuery?: string;
}): Promise<StremioCatalogMeta[]> {
  const data = await postJson<{ metas: StremioCatalogMeta[] }>('/api/addons/catalog', params);
  return data.metas || [];
}

export async function fetchChannelStreams(params: {
  addon: StremioAddon;
  type: string;
  itemId: string;
  mode?: 'video' | 'audio';
  probeAudio?: boolean;
}): Promise<AddonStreamSource[]> {
  const data = await postJson<{ streams: AddonStreamSource[] }>('/api/addons/streams', {
    manifestUrl: params.addon.url,
    addonId: params.addon.id,
    addonName: params.addon.name,
    types: params.addon.types,
    resources: params.addon.resources,
    type: params.type,
    itemId: params.itemId,
    mode: params.mode ?? 'video',
    probeAudio: params.probeAudio ?? true,
  });
  return data.streams || [];
}

export async function registerStreamProxy(
  url: string,
  headers: Record<string, string> = {},
): Promise<{ token: string; proxyUrl: string }> {
  return postJson('/api/stream/register', { url, headers });
}

export async function syncSonixPanelControl(
  deviceUid: string,
): Promise<SonixAddonControlState | null> {
  try {
    const res = await postJson<{
      configured: boolean;
      data?: {
        sonix_addons?: {
          manifest_url?: string;
          is_enabled?: boolean;
          is_cleared?: boolean;
          channel_order?: string[];
          revision?: number;
          updated_at?: string;
        };
      };
    }>('/api/sonix/sync', { deviceUid });
    const sa = res.data?.sonix_addons;
    if (!res.configured || !sa) return null;
    return {
      manifestUrl: String(sa.manifest_url ?? ''),
      isEnabled: Boolean(sa.is_enabled ?? true),
      isCleared: Boolean(sa.is_cleared ?? false),
      channelOrder: Array.isArray(sa.channel_order) ? sa.channel_order.map(String) : [],
      revision: Number(sa.revision ?? 0),
      updatedAt: sa.updated_at ? String(sa.updated_at) : undefined,
    };
  } catch {
    return null;
  }
}

export async function loadAllSportsCatalogs(
  addons: StremioAddon[],
  options: { sportsOnly?: boolean } = {},
): Promise<{
  items: SportsChannelItem[];
  catalogErrors: string[];
  refreshedAddons: StremioAddon[];
}> {
  const sportsOnly = options.sportsOnly !== false;
  const activeAddons = addons.filter(
    (a) => a.enabled && a.url.trim() && !a.configurationRequired && isSportsTvAddon(a),
  );

  const refreshedAddons = [...addons];
  const allItems: SportsChannelItem[] = [];
  const seenKeys = new Set<string>();
  const catalogErrors: string[] = [];

  for (const addon of activeAddons) {
    let workingAddon = addon;
    try {
      if (!workingAddon.catalogs || workingAddon.catalogs.length === 0) {
        workingAddon = await fetchManifestWithSonixFallback(workingAddon);
        const idx = refreshedAddons.findIndex((a) => a.id === workingAddon.id);
        if (idx >= 0) {
          refreshedAddons[idx] = { ...workingAddon, enabled: addon.enabled };
        }
      }

      const tvCatalogs = workingAddon.catalogs.filter(
        (c) =>
          ['tv', 'channel', 'sports'].includes(c.type.toLowerCase()) &&
          !c.searchRequired,
      );

      // Prioritize Arabic / Sports catalogs first, plus first few available TV catalogs
      const prioritized = [...tvCatalogs].sort((a, b) => {
        const score = (id: string, name: string) => {
          const s = `${id} ${name}`.toLowerCase();
          if (s.includes('sport') || s.includes('رياض')) return 0;
          if (s.includes('arab') || s.endsWith('_ar') || s.includes('عرب')) return 1;
          return 2;
        };
        return score(a.id, a.name) - score(b.id, b.name);
      });

      const targetCatalogs = prioritized.slice(0, 6);
      const results = await Promise.allSettled(
        targetCatalogs.map(async (cat) => {
          const metas = await fetchCatalogMetas({
            manifestUrl: workingAddon.url,
            catalogId: cat.id,
            type: cat.type,
          });
          return { cat, metas };
        }),
      );

      for (const r of results) {
        if (r.status === 'fulfilled') {
          const { cat, metas } = r.value;
          for (const meta of metas) {
            if (sportsOnly && !isSportsChannelOrEvent(meta, cat.name)) {
              continue;
            }
            const item = toSportsChannelItem(workingAddon, cat, meta);
            if (!seenKeys.has(item.key)) {
              seenKeys.add(item.key);
              allItems.push(item);
            }
          }
        }
      }
    } catch (err) {
      catalogErrors.push(
        `${addon.name}: ${err instanceof Error ? err.message : 'تعذر تحميل الكتالوج'}`,
      );
    }
  }

  return {
    items: allItems,
    catalogErrors,
    refreshedAddons,
  };
}

export async function loadAudioAddonCatalog(
  addons: StremioAddon[],
  channelOrder: string[] = [],
): Promise<{
  addonInstalled: boolean;
  addonEnabled: boolean;
  addon: StremioAddon | null;
  channels: ExternalAudioChannel[];
  errorMessage: string | null;
}> {
  const candidate =
    addons.find(
      (a) =>
        a.enabled &&
        a.url.trim() &&
        isAudioAddon(a) &&
        (a.url.toLowerCase().includes('28f6c7afa502') ||
          a.url.toLowerCase().includes('audio')),
    ) ||
    addons.find((a) => a.id.toLowerCase() === SONIX_ADDONS_ID && a.url.trim()) ||
    addons.find(
      (a) =>
        a.enabled &&
        a.name.toLowerCase().includes('sonix addons') &&
        a.url.trim() &&
        isAudioAddon(a),
    ) ||
    addons.find((a) => a.enabled && a.url.trim() && isAudioAddon(a));

  if (!candidate) {
    return {
      addonInstalled: false,
      addonEnabled: false,
      addon: null,
      channels: [],
      errorMessage: 'إضافة Audio Addons غير مثبتة حالياً.',
    };
  }

  if (!candidate.enabled) {
    return {
      addonInstalled: true,
      addonEnabled: false,
      addon: candidate,
      channels: [],
      errorMessage: `إضافة ${candidate.name} معطّلة حالياً. فعّلها من صفحة الإضافات.`,
    };
  }

  if (candidate.configurationRequired || candidate.url.includes('/[config]/')) {
    return {
      addonInstalled: true,
      addonEnabled: true,
      addon: candidate,
      channels: [],
      errorMessage: `إضافة ${candidate.name} تتطلب إكمال التهيئة قبل استخدامها.`,
    };
  }

  try {
    const workingAddon =
      candidate.catalogs && candidate.catalogs.length > 0
        ? candidate
        : await fetchManifestWithSonixFallback(candidate);
    const arabiaCatalog = selectArabiaTvCatalog(workingAddon.catalogs);
    if (!arabiaCatalog) {
      throw new Error(`لم يتم العثور على كتالوج القنوات العربية داخل إضافة ${workingAddon.name}.`);
    }
    const metas = await fetchCatalogMetas({
      manifestUrl: workingAddon.url,
      catalogId: arabiaCatalog.id,
      type: arabiaCatalog.type,
    });
    const channels = buildAudioAddonChannels(
      workingAddon,
      arabiaCatalog.name || 'Arabia',
      metas,
      channelOrder,
    );
    if (channels.length === 0) {
      throw new Error(
        `لم يتم العثور على قنوات beIN SPORTS أو ALWAN داخل كتالوج ${workingAddon.name}.`,
      );
    }
    return {
      addonInstalled: true,
      addonEnabled: true,
      addon: workingAddon,
      channels,
      errorMessage: null,
    };
  } catch (err) {
    return {
      addonInstalled: true,
      addonEnabled: true,
      addon: candidate,
      channels: [],
      errorMessage:
        err instanceof Error
          ? err.message
          : `تعذر جلب كتالوج الصوتيات من ${candidate.name}`,
    };
  }
}

export async function resolveExternalAudioStreams(
  addon: StremioAddon,
  channel: ExternalAudioChannel,
): Promise<ExternalAudioChannel> {
  const streams = await fetchChannelStreams({
    addon,
    type: 'tv',
    itemId: channel.addonItemId,
    mode: 'audio',
    probeAudio: true,
  });

  const candidates = toAudioCandidatesFromStreams(streams);
  if (candidates.length === 0) {
    throw new Error('لا توجد مصادر Clean أو No-Freeze صالحة لقناة الصوت المحددة حالياً.');
  }

  const [primary, ...rest] = candidates;
  return {
    ...channel,
    streamUrl: primary.url,
    containerExtension: primary.containerExtension,
    httpHeaders: primary.httpHeaders,
    fallbackCandidates: rest,
    activeSourceLabel: primary.sourceLabel,
  };
}
