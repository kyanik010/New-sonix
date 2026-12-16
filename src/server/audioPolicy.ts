export type AddonStreamSourceKind =
  | 'Clean'
  | 'V2'
  | 'Play3'
  | 'Direct'
  | 'NoFreeze'
  | 'Proxy';

export interface RawStreamItem {
  name: string;
  title: string;
  url: string;
  headers: Record<string, string>;
  notWebReady?: boolean;
}

export const SONIX_ADDONS_ID = 'org.stremio.vavoo.clean';

const EXCLUDED_LEGACY_IDS = new Set(['sonix.audio']);

const BLOCKED_URL_MARKERS = [
  '/v2/',
  '/live2/play3/',
  '/play3/',
  '/proxy/',
  '(v2)',
  '[v2]',
  '(play3)',
  '[play3]',
  '(proxy)',
  '[proxy]',
];

const ALLOWED_KINDS = new Set<AddonStreamSourceKind>(['Clean', 'NoFreeze']);

export function isExcludedLegacyAddon(id?: string, name?: string): boolean {
  const cleanId = (id ?? '').trim().toLowerCase();
  const cleanName = (name ?? '').trim().toLowerCase();
  return EXCLUDED_LEGACY_IDS.has(cleanId) || cleanName === 'sonix audio';
}

export function isAudioAddonManifest(addon: {
  id: string;
  name: string;
  types?: string[];
  resources?: string[];
}): boolean {
  if (isExcludedLegacyAddon(addon.id, addon.name)) return false;
  if (addon.id.toLowerCase() === SONIX_ADDONS_ID) return true;
  if (addon.id.toLowerCase() === 'com.linvo.cinemeta') return false;
  const resources = (addon.resources ?? []).map((r) => r.toLowerCase());
  const types = (addon.types ?? []).map((t) => t.toLowerCase());
  if (addon.name.toLowerCase().includes('sonix addons') && resources.includes('stream')) {
    return true;
  }
  return types.includes('tv') && resources.includes('catalog') && resources.includes('stream');
}

export function classifySourceKind(item: Pick<RawStreamItem, 'name' | 'title' | 'url'>): AddonStreamSourceKind {
  const n = (item.name ?? '').trim().toLowerCase();
  const t = (item.title ?? '').trim().toLowerCase();
  const u = (item.url ?? '').trim().toLowerCase();

  if (
    n === 'proxy' ||
    n.includes('(proxy)') ||
    n.includes('[proxy]') ||
    t.includes('(proxy)') ||
    t.includes('[proxy]') ||
    u.includes('/proxy/')
  ) {
    return 'Proxy';
  }
  if (
    n === 'v2' ||
    n.includes('(v2)') ||
    n.includes('[v2]') ||
    t.includes('(v2)') ||
    t.includes('[v2]') ||
    t.includes('al yawm (v2)') ||
    u.includes('/v2/')
  ) {
    return 'V2';
  }
  if (
    n === 'play3' ||
    n.includes('(play3)') ||
    n.includes('[play3]') ||
    t.includes('(play3)') ||
    t.includes('[play3]') ||
    t.includes('al yawm (play3)') ||
    u.includes('/live2/play3/') ||
    u.includes('/play3/')
  ) {
    return 'Play3';
  }
  if (
    n === 'nofreeze' ||
    n === 'no-freeze' ||
    n === 'no freeze' ||
    n.includes('(nofreeze)') ||
    n.includes('no-freeze') ||
    t.includes('no-freeze') ||
    t.includes('(nofreeze)') ||
    t.includes('[nofreeze]') ||
    t.includes('nofreeze') ||
    u.includes('/live/audio/nofreeze/') ||
    u.includes('/live/manifest.m3u8')
  ) {
    return 'NoFreeze';
  }
  if (
    n === 'clean' ||
    n.includes('(clean)') ||
    n.includes('[clean]') ||
    t.includes('(clean)') ||
    t.includes('[clean]') ||
    t.includes('clean audio') ||
    u.includes('/live/audio/clean/') ||
    u.includes('/clean/') ||
    (n === 'vavoo' && u.includes('/hls/'))
  ) {
    return 'Clean';
  }
  return 'Direct';
}

function hasBlockedTokens(url: string, name: string, title: string): boolean {
  const lowerUrl = url.toLowerCase();
  if (BLOCKED_URL_MARKERS.some((m) => lowerUrl.includes(m))) return true;
  const lowerName = name.toLowerCase().trim();
  const lowerTitle = title.toLowerCase();
  return (
    lowerName === 'v2' ||
    lowerName === 'play3' ||
    lowerName === 'proxy' ||
    lowerTitle.includes('(v2)') ||
    lowerTitle.includes('[v2]') ||
    lowerTitle.includes('(play3)') ||
    lowerTitle.includes('[play3]') ||
    lowerTitle.includes('(proxy)') ||
    lowerTitle.includes('[proxy]')
  );
}

export function isAllowedAudioAddonStream(item: RawStreamItem): boolean {
  const kind = classifySourceKind(item);
  return ALLOWED_KINDS.has(kind) && !hasBlockedTokens(item.url, item.name, item.title);
}

export function filterAllowedAudioAddonStreams(items: RawStreamItem[]): Array<RawStreamItem & { kind: AddonStreamSourceKind }> {
  return items
    .map((item) => ({ ...item, kind: classifySourceKind(item) }))
    .filter((item) => ALLOWED_KINDS.has(item.kind) && !hasBlockedTokens(item.url, item.name, item.title));
}

export const NO_ALLOWED_AUDIO_SOURCES_ERROR_AR =
  'لا توجد مصادر Clean أو No-Freeze صالحة لقناة الصوت المحددة حالياً.';
