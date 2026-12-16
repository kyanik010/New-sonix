import { normalizeHeaders, safeFetchWithRedirects } from './headerPolicy.ts';
import {
  SONIX_ADDONS_ID,
  classifySourceKind,
  filterAllowedAudioAddonStreams,
  isAudioAddonManifest,
  isExcludedLegacyAddon,
  type AddonStreamSourceKind,
  type RawStreamItem,
} from './audioPolicy.ts';

export interface StremioCatalogDescriptor {
  type: string;
  id: string;
  name: string;
  extraNames: string[];
  searchRequired: boolean;
}

export interface StremioAddonManifest {
  id: string;
  name: string;
  version: string;
  description: string;
  logo?: string;
  url: string;
  types: string[];
  resources: string[];
  enabled: boolean;
  source: 'DEFAULT' | 'OFFICIAL' | 'COMMUNITY' | 'CUSTOM';
  configurationRequired: boolean;
  configureUrl: string;
  hasSearchCatalog: boolean;
  catalogs: StremioCatalogDescriptor[];
}

export interface StremioCatalogMeta {
  id: string;
  type: string;
  name: string;
  genres: string[];
  poster?: string;
  logo?: string;
  background?: string;
  description?: string;
}

export interface NormalizedStreamResult extends RawStreamItem {
  kind: AddonStreamSourceKind;
  isPlayableProbe?: boolean;
  ttfbMs?: number;
  detectedExtension?: string;
}

export const ADDON_ENDPOINTS = {
  officialCatalogUrl: 'https://api.strem.io/addonscollection.json',
  communityCatalogPrimaryUrl:
    'https://stremio-addons.net/api/v0/addons?sort_by=stars&order=desc&limit=100&page=1',
  communityCatalogFallbackUrl:
    'https://stremio-addons.com/addon_catalog/all/community.json',
};

export function normalizeManifestUrl(url: string): string {
  const trimmed = url.trim();
  if (/\/manifest\.json(?:\?.*)?$/i.test(trimmed)) {
    return trimmed;
  }
  return `${trimmed.replace(/\/+$/, '')}/manifest.json`;
}

export function addonBaseUrl(manifestUrl: string): string {
  return manifestUrl
    .trim()
    .replace(/\/manifest\.json(?:\?.*)?$/i, '')
    .replace(/\/+$/, '');
}

function extractStringList(arr: unknown, mapper: (v: unknown) => string): string[] {
  if (!Array.isArray(arr)) return [];
  const seen = new Set<string>();
  const out: string[] = [];
  for (const item of arr) {
    if (item === null || item === undefined) continue;
    const str = mapper(item).trim();
    if (str && !seen.has(str)) {
      seen.add(str);
      out.push(str);
    }
  }
  return out;
}

function extractCatalogDescriptors(manifest: Record<string, unknown>): StremioCatalogDescriptor[] {
  const catalogs = manifest.catalogs;
  if (!Array.isArray(catalogs)) return [];
  const out: StremioCatalogDescriptor[] = [];

  for (const entry of catalogs) {
    if (!entry || typeof entry !== 'object') continue;
    const cat = entry as Record<string, unknown>;
    const type = String(cat.type ?? '').trim();
    const id = String(cat.id ?? '').trim();
    if (!type || !id) continue;
    const name = String(cat.name ?? '').trim();
    const extraNames: string[] = [];
    let searchRequired = false;

    if (Array.isArray(cat.extra)) {
      for (const ex of cat.extra) {
        if (!ex || typeof ex !== 'object') continue;
        const exObj = ex as Record<string, unknown>;
        const eName = String(exObj.name ?? '').trim();
        if (eName) {
          if (!extraNames.includes(eName)) extraNames.push(eName);
          if (eName === 'search' && exObj.isRequired === true) {
            searchRequired = true;
          }
        }
      }
    }

    if (Array.isArray(cat.extraSupported)) {
      for (const ex of cat.extraSupported) {
        const eName = String(ex ?? '').trim();
        if (eName && !extraNames.includes(eName)) extraNames.push(eName);
      }
    }

    if (Array.isArray(cat.extraRequired)) {
      for (const ex of cat.extraRequired) {
        if (String(ex ?? '').trim() === 'search') {
          searchRequired = true;
        }
      }
    }

    out.push({ type, id, name, extraNames, searchRequired });
  }
  return out;
}

export function normalizeAddonObject(
  raw: Record<string, unknown>,
  source: StremioAddonManifest['source'],
  explicitUrl?: string,
): StremioAddonManifest | null {
  const manifest =
    raw.manifest && typeof raw.manifest === 'object'
      ? (raw.manifest as Record<string, unknown>)
      : raw;
  const transport =
    raw.transport && typeof raw.transport === 'object'
      ? (raw.transport as Record<string, unknown>)
      : null;

  const rawUrl =
    explicitUrl ||
    String(
      raw.manifestUrl ??
        raw.transportUrl ??
        raw.manifest_url ??
        transport?.url ??
        raw.url ??
        '',
    ).trim();

  if (!/^https?:\/\//i.test(rawUrl)) return null;
  const normalizedUrl = normalizeManifestUrl(rawUrl);

  const name = String(raw.name ?? manifest.name ?? raw.title ?? '').trim();
  if (!name) return null;

  const id = String(raw.id ?? manifest.id ?? normalizedUrl).trim();
  if (isExcludedLegacyAddon(id, name)) return null;

  const version = String(raw.version ?? manifest.version ?? '').trim();
  const description = String(raw.description ?? manifest.description ?? '').trim();
  const logo = String(manifest.logo ?? raw.logo ?? '').trim() || undefined;

  const resources = extractStringList(manifest.resources, (item) => {
    if (typeof item === 'string') return item;
    if (item && typeof item === 'object') return String((item as Record<string, unknown>).name ?? '');
    return '';
  });

  const rawTypes = extractStringList(manifest.types, (item) => String(item ?? ''));
  const types = rawTypes.length > 0 ? rawTypes : ['tv'];

  const behaviorHints =
    manifest.behaviorHints && typeof manifest.behaviorHints === 'object'
      ? (manifest.behaviorHints as Record<string, unknown>)
      : null;

  const configRequired =
    raw.configurationRequired === true ||
    behaviorHints?.configurationRequired === true ||
    normalizedUrl.includes('/[config]/');

  const explicitConfigureUrl = String(raw.configureUrl ?? manifest.configureUrl ?? '').trim();
  const configureUrl =
    configRequired && !explicitConfigureUrl
      ? `${addonBaseUrl(normalizedUrl.replace('/[config]', ''))}/configure`
      : explicitConfigureUrl;

  const catalogs = extractCatalogDescriptors(manifest);
  const hasSearchCatalog = catalogs.some((c) => c.extraNames.includes('search'));

  return {
    id,
    name,
    version,
    description,
    logo,
    url: normalizedUrl,
    types,
    resources,
    enabled: raw.enabled === undefined ? true : Boolean(raw.enabled),
    source,
    configurationRequired: configRequired,
    configureUrl,
    hasSearchCatalog,
    catalogs,
  };
}

async function fetchJsonText(url: string, timeoutMs = 15000): Promise<string> {
  const { response } = await safeFetchWithRedirects(url, {
    timeoutMs,
    acceptHeader: 'application/json, text/plain, */*',
  });
  if (!response.ok) {
    throw new Error(`تعذر الاتصال بخادم الإضافة (HTTP ${response.status})`);
  }
  const text = await response.text();
  if (text.length > 10 * 1024 * 1024) {
    throw new Error('حجم استجابة الإضافة يتجاوز الحد المسموح');
  }
  return text;
}

export async function fetchAndNormalizeManifest(
  manifestUrl: string,
  source: StremioAddonManifest['source'] = 'CUSTOM',
): Promise<StremioAddonManifest> {
  const normalizedUrl = normalizeManifestUrl(manifestUrl);
  const text = await fetchJsonText(normalizedUrl, 12000);
  const parsed = JSON.parse(text) as Record<string, unknown>;
  const addon = normalizeAddonObject(parsed, source, normalizedUrl);
  if (!addon) {
    throw new Error('ملف تعريف الإضافة غير مكتمل أو لا يحتوي على معرّف واسم صالحين.');
  }
  return addon;
}

function parseAddonCatalogList(
  payload: string,
  source: StremioAddonManifest['source'],
): StremioAddonManifest[] {
  const parsed = JSON.parse(payload.trim()) as unknown;
  let arr: unknown[] = [];
  if (Array.isArray(parsed)) {
    arr = parsed;
  } else if (parsed && typeof parsed === 'object') {
    const obj = parsed as Record<string, unknown>;
    for (const key of ['addons', 'data', 'results', 'items']) {
      if (Array.isArray(obj[key])) {
        arr = obj[key] as unknown[];
        break;
      }
    }
  }

  const seenIds = new Set<string>();
  const out: StremioAddonManifest[] = [];
  for (const item of arr) {
    if (!item || typeof item !== 'object') continue;
    const normalized = normalizeAddonObject(item as Record<string, unknown>, source);
    if (!normalized) continue;
    const key = normalized.id.toLowerCase();
    if (!seenIds.has(key)) {
      seenIds.add(key);
      out.push(normalized);
    }
  }
  return out;
}

export async function fetchMarketCatalogs(): Promise<{
  official: StremioAddonManifest[];
  community: StremioAddonManifest[];
  warningMessage: string | null;
}> {
  let official: StremioAddonManifest[] = [];
  let warningMessage: string | null = null;

  try {
    const officialPayload = await fetchJsonText(ADDON_ENDPOINTS.officialCatalogUrl, 12000);
    official = parseAddonCatalogList(officialPayload, 'OFFICIAL');
  } catch {
    warningMessage = 'تعذر تحميل السوق الرسمي للإضافات حالياً.';
  }

  let community: StremioAddonManifest[] = [];
  try {
    const primaryPayload = await fetchJsonText(ADDON_ENDPOINTS.communityCatalogPrimaryUrl, 12000);
    community = parseAddonCatalogList(primaryPayload, 'COMMUNITY');
  } catch {
    try {
      const fallbackPayload = await fetchJsonText(ADDON_ENDPOINTS.communityCatalogFallbackUrl, 12000);
      community = parseAddonCatalogList(fallbackPayload, 'COMMUNITY');
    } catch {
      warningMessage = warningMessage
        ? 'تعذر تحميل أسواق الإضافات الرسمية والمجتمعية حالياً.'
        : 'تعذر تحميل إضافات المجتمع حالياً؛ تم عرض السوق الرسمي فقط.';
    }
  }

  // Keep market strictly limited to TV / Sports Stremio addons
  const isTvOrSportsCompatible = (a: StremioAddonManifest) =>
    a.types.some((t) => ['tv', 'channel', 'sports'].includes(t.toLowerCase())) &&
    a.resources.some((r) => ['catalog', 'stream'].includes(r.toLowerCase()));

  return {
    official: official.filter(isTvOrSportsCompatible),
    community: community.filter(isTvOrSportsCompatible),
    warningMessage,
  };
}

export async function fetchAddonCatalog(
  manifestUrl: string,
  catalogId: string,
  type = 'tv',
  extraQuery?: string,
): Promise<StremioCatalogMeta[]> {
  const base = addonBaseUrl(manifestUrl);
  const encodedType = encodeURIComponent(type);
  const encodedCatalog = encodeURIComponent(catalogId);
  const extraSuffix = extraQuery?.trim() ? `/${extraQuery.trim()}` : '';
  const url = `${base}/catalog/${encodedType}/${encodedCatalog}${extraSuffix}.json`;
  const payload = await fetchJsonText(url, 15000);
  const root = JSON.parse(payload) as { metas?: Array<Record<string, unknown>> };
  const metas = Array.isArray(root.metas) ? root.metas : [];

  const out: StremioCatalogMeta[] = [];
  for (const obj of metas) {
    const id = String(obj.id ?? '').trim();
    const name = String(obj.name ?? obj.title ?? '').trim();
    if (!id || !name) continue;
    const metaType = String(obj.type ?? type).trim() || type;
    const genres = extractStringList(obj.genres ?? obj.genre, (v) => String(v ?? ''));
    const poster = String(obj.poster ?? '').trim() || undefined;
    const logo = String(obj.logo ?? '').trim() || undefined;
    const background = String(obj.background ?? '').trim() || undefined;
    const description = String(obj.description ?? '').trim() || undefined;
    out.push({ id, type: metaType, name, genres, poster, logo, background, description });
  }
  return out;
}

export async function fetchAddonMeta(
  manifestUrl: string,
  type: string,
  itemId: string,
): Promise<StremioCatalogMeta | null> {
  const base = addonBaseUrl(manifestUrl);
  const url = `${base}/meta/${encodeURIComponent(type)}/${encodeURIComponent(itemId)}.json`;
  const payload = await fetchJsonText(url, 10000);
  const root = JSON.parse(payload) as { meta?: Record<string, unknown> };
  const obj = root.meta;
  if (!obj) return null;
  const id = String(obj.id ?? itemId).trim();
  const name = String(obj.name ?? obj.title ?? '').trim();
  if (!id || !name) return null;
  return {
    id,
    type: String(obj.type ?? type).trim() || type,
    name,
    genres: extractStringList(obj.genres ?? obj.genre, (v) => String(v ?? '')),
    poster: String(obj.poster ?? '').trim() || undefined,
    logo: String(obj.logo ?? '').trim() || undefined,
    background: String(obj.background ?? '').trim() || undefined,
    description: String(obj.description ?? '').trim() || undefined,
  };
}

function extractHeadersFromStreamObj(obj: Record<string, unknown>): Record<string, string> {
  const rawMap: Record<string, string> = {};
  const copyMap = (src: unknown) => {
    if (!src || typeof src !== 'object' || Array.isArray(src)) return;
    for (const [k, v] of Object.entries(src as Record<string, unknown>)) {
      if (v === null || v === undefined || typeof v === 'object') continue;
      const val = String(v).trim();
      if (val && val.toLowerCase() !== 'null') {
        rawMap[k] = val;
      }
    }
  };
  const hints =
    obj.behaviorHints && typeof obj.behaviorHints === 'object'
      ? (obj.behaviorHints as Record<string, unknown>)
      : null;
  const proxyHeaders =
    hints?.proxyHeaders && typeof hints.proxyHeaders === 'object'
      ? (hints.proxyHeaders as Record<string, unknown>)
      : null;

  copyMap(hints?.headers);
  copyMap(obj.headers);
  if (proxyHeaders && !proxyHeaders.request) {
    copyMap(proxyHeaders);
  }
  copyMap(proxyHeaders?.request);
  return normalizeHeaders(rawMap);
}

function inferExtension(url: string): string {
  try {
    const pathname = new URL(url).pathname.toLowerCase();
    if (pathname.endsWith('.m3u8')) return 'm3u8';
    if (pathname.endsWith('.mpd')) return 'mpd';
    if (pathname.endsWith('.ts')) return 'ts';
    if (pathname.endsWith('.flv')) return 'flv';
    if (pathname.endsWith('.mp3')) return 'mp3';
    if (pathname.endsWith('.aac')) return 'aac';
    if (pathname.endsWith('.mp4')) return 'mp4';
    if (pathname.includes('/hls/') || pathname.includes('/manifest')) return 'm3u8';
  } catch {
    // ignore
  }
  return '';
}

async function quickProbeStream(
  item: RawStreamItem & { kind: AddonStreamSourceKind },
): Promise<NormalizedStreamResult> {
  const baseOrder = item.kind === 'Clean' ? 0 : item.kind === 'NoFreeze' ? 1 : 2;
  try {
    const { response, finalUrl, ttfbMs } = await safeFetchWithRedirects(item.url, {
      originUrl: item.url,
      headers: item.headers,
      timeoutMs: 3200,
    });

    if (!response.ok) {
      await response.body?.cancel();
      return {
        ...item,
        isPlayableProbe: false,
        ttfbMs: Number.MAX_SAFE_INTEGER,
        detectedExtension: inferExtension(finalUrl),
      };
    }

    const ct = (response.headers.get('content-type') ?? '').toLowerCase();
    const reader = response.body?.getReader();
    let sampleText = '';
    let byteCount = 0;
    if (reader) {
      const chunks: Uint8Array[] = [];
      while (byteCount < 8192) {
        const { done, value } = await reader.read();
        if (done || !value) break;
        chunks.push(value);
        byteCount += value.length;
      }
      await reader.cancel().catch(() => {});
      const merged = new Uint8Array(byteCount);
      let offset = 0;
      for (const c of chunks) {
        merged.set(c, offset);
        offset += c.length;
      }
      sampleText = new TextDecoder('utf-8', { fatal: false }).decode(merged).trimStart();
    }

    const looksHtmlOrJson =
      ct.includes('text/html') ||
      ct.includes('application/json') ||
      sampleText.startsWith('<!DOCTYPE') ||
      sampleText.startsWith('<html') ||
      sampleText.startsWith('{');

    if (byteCount === 0 || looksHtmlOrJson) {
      return {
        ...item,
        isPlayableProbe: false,
        ttfbMs: Number.MAX_SAFE_INTEGER,
        detectedExtension: inferExtension(finalUrl),
      };
    }

    const isHls = sampleText.startsWith('#EXTM3U');
    const isDash = sampleText.includes('<MPD') || ct.includes('dash+xml');
    const detectedExt = isHls
      ? 'm3u8'
      : isDash
        ? 'mpd'
        : inferExtension(finalUrl) || (ct.includes('mp2t') ? 'ts' : ct.includes('x-flv') ? 'flv' : '');

    return {
      ...item,
      isPlayableProbe: true,
      ttfbMs: ttfbMs + baseOrder * 50,
      detectedExtension: detectedExt,
    };
  } catch {
    return {
      ...item,
      isPlayableProbe: undefined,
      ttfbMs: 9000 + baseOrder * 100,
      detectedExtension: inferExtension(item.url),
    };
  }
}

export async function fetchAddonStreams(params: {
  manifestUrl: string;
  addonId?: string;
  addonName?: string;
  types?: string[];
  resources?: string[];
  type: string;
  itemId: string;
  mode?: 'video' | 'audio';
  probeAudio?: boolean;
}): Promise<NormalizedStreamResult[]> {
  const base = addonBaseUrl(params.manifestUrl);
  const url = `${base}/stream/${encodeURIComponent(params.type)}/${encodeURIComponent(params.itemId)}.json`;
  const payload = await fetchJsonText(url, 10000);
  const root = JSON.parse(payload) as { streams?: Array<Record<string, unknown>> };
  const rows = Array.isArray(root.streams) ? root.streams : [];

  const parsedItems: RawStreamItem[] = [];
  for (const obj of rows) {
    const streamUrl = String(obj.url ?? '').trim();
    if (!/^https?:\/\//i.test(streamUrl)) continue;
    const name = String(obj.name ?? '').trim();
    const title = String(obj.title ?? obj.description ?? '').trim();
    const hints =
      obj.behaviorHints && typeof obj.behaviorHints === 'object'
        ? (obj.behaviorHints as Record<string, unknown>)
        : null;
    parsedItems.push({
      name,
      title,
      url: streamUrl,
      headers: extractHeadersFromStreamObj(obj),
      notWebReady: hints?.notWebReady === true,
    });
  }

  const isAudioMode =
    params.mode === 'audio' ||
    isAudioAddonManifest({
      id: params.addonId ?? '',
      name: params.addonName ?? '',
      types: params.types,
      resources: params.resources,
    });

  if (params.mode === 'audio') {
    const allowed = filterAllowedAudioAddonStreams(parsedItems);
    if (allowed.length === 0) return [];
    if (params.probeAudio !== false) {
      const probed: NormalizedStreamResult[] = await Promise.all(
        allowed.slice(0, 8).map(quickProbeStream),
      );
      const remaining: NormalizedStreamResult[] = allowed.slice(8).map((item) => ({
        ...item,
        isPlayableProbe: undefined,
        ttfbMs: Number.MAX_SAFE_INTEGER,
        detectedExtension: inferExtension(item.url),
      }));
      const combined: NormalizedStreamResult[] = [...probed, ...remaining];
      combined.sort((a, b) => {
        const aScore = a.isPlayableProbe === true ? 0 : a.isPlayableProbe === undefined ? 1 : 2;
        const bScore = b.isPlayableProbe === true ? 0 : b.isPlayableProbe === undefined ? 1 : 2;
        if (aScore !== bScore) return aScore - bScore;
        const aKind = a.kind === 'Clean' ? 0 : 1;
        const bKind = b.kind === 'Clean' ? 0 : 1;
        if (aKind !== bKind) return aKind - bKind;
        return (a.ttfbMs ?? 99999) - (b.ttfbMs ?? 99999);
      });
      // Keep confirmed/unconfirmed ahead of failed probes, or return all Clean/NoFreeze so player can still rotate
      const viable = combined.filter((c) => c.isPlayableProbe !== false);
      return viable.length > 0 ? viable : combined;
    }
    return allowed.map((item) => ({
      ...item,
      detectedExtension: inferExtension(item.url),
    }));
  }

  // Video mode: prioritize Clean & NoFreeze first if SONIX ADDONS, while still keeping all valid HTTP video streams
  const tagged = parsedItems.map((item) => ({
    ...item,
    kind: classifySourceKind(item),
    detectedExtension: inferExtension(item.url),
  }));

  if (isAudioMode && params.addonId?.toLowerCase() === SONIX_ADDONS_ID) {
    const order: Record<AddonStreamSourceKind, number> = {
      Clean: 0,
      NoFreeze: 1,
      Direct: 2,
      V2: 3,
      Play3: 4,
      Proxy: 5,
    };
    tagged.sort((a, b) => order[a.kind] - order[b.kind]);
  }
  return tagged;
}
