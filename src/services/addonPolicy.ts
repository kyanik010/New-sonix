import type {
  AddonStreamSource,
  ExternalAudioChannel,
  ExternalAudioStreamCandidate,
  SonixAddonControlState,
  SportsChannelBrand,
  SportsChannelItem,
  StremioAddon,
  StremioCatalogDescriptor,
  StremioCatalogMeta,
} from '../types/sonix';

export const SONIX_ADDONS_ID = 'org.stremio.vavoo.clean';
export const DEFAULT_SONIX_MANIFEST_URL =
  'https://sonix-addons-docker.baby-beamup.club/manifest.json';
export const FALLBACK_SONIX_MANIFEST_URL =
  'https://tvvoo.stremio-italia.eu/cfg-ar/manifest.json';

export const DEFAULT_SONIX_ADDON: StremioAddon = {
  id: SONIX_ADDONS_ID,
  name: 'SONIX ADDONS',
  version: '5.1.0',
  description: 'إضافة القنوات الرياضية والبث المباشر والتعليق الصوتي الخارجي',
  url: DEFAULT_SONIX_MANIFEST_URL,
  types: ['tv'],
  resources: ['catalog', 'meta', 'stream'],
  enabled: true,
  source: 'DEFAULT',
  configurationRequired: false,
  configureUrl: '',
  hasSearchCatalog: false,
  catalogs: [],
};

export function isExcludedLegacyAddon(id?: string, name?: string): boolean {
  const cleanId = (id ?? '').trim().toLowerCase();
  const cleanName = (name ?? '').trim().toLowerCase();
  return cleanId === 'sonix.audio' || cleanName === 'sonix audio';
}

export function isSportsTvAddon(addon: StremioAddon): boolean {
  if (isExcludedLegacyAddon(addon.id, addon.name)) return false;
  if (addon.id.toLowerCase() === SONIX_ADDONS_ID) return true;
  const types = addon.types.map((t) => t.toLowerCase());
  const resources = addon.resources.map((r) => r.toLowerCase());
  return (
    (types.includes('tv') || types.includes('channel') || types.includes('sports')) &&
    resources.includes('stream')
  );
}

export function isAudioAddon(addon: StremioAddon): boolean {
  if (isExcludedLegacyAddon(addon.id, addon.name)) return false;
  if (addon.id.toLowerCase() === SONIX_ADDONS_ID) return true;
  if (addon.id.toLowerCase() === 'com.linvo.cinemeta') return false;
  const types = addon.types.map((t) => t.toLowerCase());
  const resources = addon.resources.map((r) => r.toLowerCase());
  if (addon.name.toLowerCase().includes('sonix addons') && resources.includes('stream')) {
    return true;
  }
  return types.includes('tv') && resources.includes('catalog') && resources.includes('stream');
}

export function ensureDefaultAddons(
  stored: StremioAddon[],
  controlState?: SonixAddonControlState | null,
): StremioAddon[] {
  // Remove excluded legacy addons and non-sports movie/subtitle-only defaults
  const filtered = stored.filter(
    (a) =>
      !isExcludedLegacyAddon(a.id, a.name) &&
      a.id.toLowerCase() !== 'com.linvo.cinemeta' &&
      a.id.toLowerCase() !== 'org.stremio.opensubtitlesv3' &&
      a.id.toLowerCase() !== 'opensubtitles-pro',
  );

  const normalizedControl =
    controlState && controlState.revision > 0 ? controlState : null;

  const idx = filtered.findIndex(
    (a) => a.source === 'DEFAULT' && a.id.toLowerCase() === SONIX_ADDONS_ID,
  );
  const fallbackIdx =
    idx >= 0 ? idx : filtered.findIndex((a) => a.id.toLowerCase() === SONIX_ADDONS_ID);

  if (normalizedControl) {
    const existing = fallbackIdx >= 0 ? filtered[fallbackIdx] : DEFAULT_SONIX_ADDON;
    const isCleared = normalizedControl.isCleared || !normalizedControl.manifestUrl.trim();
    const targetUrl = isCleared ? '' : normalizedControl.manifestUrl.trim();
    const urlChanged = existing.url.trim().toLowerCase() !== targetUrl.toLowerCase();
    const updated: StremioAddon = {
      ...existing,
      id: SONIX_ADDONS_ID,
      name: existing.name || DEFAULT_SONIX_ADDON.name,
      version: existing.version || DEFAULT_SONIX_ADDON.version,
      description: existing.description || DEFAULT_SONIX_ADDON.description,
      url: targetUrl,
      enabled: isCleared ? false : normalizedControl.isEnabled,
      source: 'DEFAULT',
      configurationRequired: targetUrl.includes('/[config]/'),
      configureUrl: urlChanged ? '' : existing.configureUrl,
      catalogs: urlChanged || isCleared ? [] : existing.catalogs,
      types: existing.types.length ? existing.types : DEFAULT_SONIX_ADDON.types,
      resources: existing.resources.length ? existing.resources : DEFAULT_SONIX_ADDON.resources,
    };
    if (fallbackIdx < 0) filtered.unshift(updated);
    else filtered[fallbackIdx] = updated;
  } else if (fallbackIdx < 0) {
    filtered.unshift(DEFAULT_SONIX_ADDON);
  } else {
    const existing = filtered[fallbackIdx];
    filtered[fallbackIdx] = {
      ...existing,
      id: SONIX_ADDONS_ID,
      name: existing.name || DEFAULT_SONIX_ADDON.name,
      url: existing.url || DEFAULT_SONIX_ADDON.url,
      types: existing.types.length ? existing.types : DEFAULT_SONIX_ADDON.types,
      resources: existing.resources.length ? existing.resources : DEFAULT_SONIX_ADDON.resources,
    };
  }

  const seen = new Set<string>();
  return filtered.filter((a) => {
    const k = `${a.id.toLowerCase()}::${a.url.trim().toLowerCase()}`;
    if (seen.has(k)) return false;
    seen.add(k);
    return true;
  });
}

// --- Normalization & Audio/Sports Classification (ported from AudioSourceClassifier.kt) ---

export function normalizeText(value?: string | null): string {
  if (!value) return '';
  return value
    .trim()
    .replace(/[\u064B-\u065F\u0670]/g, '')
    .replace(/[أإآٱ]/g, 'ا')
    .replace(/ة/g, 'ه')
    .replace(/ى/g, 'ي')
    .toLowerCase()
    .replace(/[^a-z0-9\u0600-\u06FF]+/g, ' ')
    .trim();
}

function splitWords(normalized: string): string[] {
  return normalized ? normalized.split(/\s+/).filter(Boolean) : [];
}

function hasPhraseWords(textWords: string[], phrase: string): boolean {
  const phraseWords = splitWords(normalizeText(phrase));
  if (!phraseWords.length || textWords.length < phraseWords.length) return false;
  for (let i = 0; i <= textWords.length - phraseWords.length; i++) {
    let ok = true;
    for (let j = 0; j < phraseWords.length; j++) {
      if (textWords[i + j] !== phraseWords[j]) {
        ok = false;
        break;
      }
    }
    if (ok) return true;
  }
  return false;
}

const EPISODE_PATTERN = /(^| )(s[0-9]{1,2}e[0-9]{1,3}|season [0-9]+ episode [0-9]+|episode [0-9]+)( |$)/;

const NON_SPORTS_WORDS = [
  'movie', 'movies', 'film', 'films', 'cinema', 'box office', 'boxoffice',
  'news', 'اخبار', 'الاخبار', 'اخباريه',
  'kids', 'kid', 'child', 'children', 'baraem', 'براعم', 'jeem', 'جيم',
  'boomerang', 'dreamworks', 'junior', 'cartoon', 'اطفال',
  'drama', 'دراما', 'series', 'serial', 'episode', 'episodes', 'season', 'vod',
  'مسلسل', 'مسلسلات', 'فيلم', 'افلام', 'حلقه', 'حلقات',
  'documentary', 'doc', 'وثائقي', 'وثائقيه',
  'cooking', 'gourmet', 'food', 'kitchen', 'طبخ',
  'entertainment', 'music', 'lifestyle', 'travel', 'outdoor',
  'amc', 'fox', 'dtx', 'crime', 'life',
];

const EXCLUDED_GENRES = new Set([
  'movie', 'movies', 'film', 'films', 'news', 'kids', 'kid', 'children', 'family',
  'drama', 'series', 'serial', 'documentary', 'doc', 'cooking', 'food', 'lifestyle',
  'entertainment', 'music', 'comedy', 'action', 'horror', 'thriller',
]);

const BEIN_IDENTITY = ['bein', 'be in', 'بي ان', 'بين', 'بيان'];
const ALWAN_PHRASES = ['alwan', 'al wan', 'elwan', 'الوان'];
const SPORT_SIGNAL_WORDS = [
  'sports', 'sport', 'beinsports', 'beinsport',
  'سبورت', 'سبورتس', 'رياضه', 'الرياضيه',
  'afc', 'premium', 'premuim', 'max', 'xtra', 'extra', 'nba',
];

const GENERAL_SPORTS_WORDS = [
  'sport', 'sports', 'beinsport', 'beinsports', 'bein', 'alwan',
  'ssc', 'kass', 'alkass', 'ad sports', 'abu dhabi sports', 'dubai sports',
  'on time', 'ontime', 'dazn', 'espn', 'sky sports', 'tnt sports',
  'eurosport', 'arena sport', 'match', 'vs', 'football', 'soccer',
  'premier league', 'champions league', 'la liga', 'serie a', 'bundesliga',
  'رياضه', 'رياضيه', 'الرياضيه', 'سبورت', 'سبورتس', 'الكاس', 'ابوظبي الرياضيه',
  'دبي الرياضيه', 'اون تايم', 'السعوديه الرياضيه', 'دوري', 'مباراه', 'مباريات',
];

export function isAddonBeinSportsChannel(name: string, genres: string[] = []): boolean {
  const norm = normalizeText(name);
  if (!norm) return false;
  const words = splitWords(norm);
  if (!words.length) return false;

  const hasBein =
    BEIN_IDENTITY.some((p) => hasPhraseWords(words, p)) ||
    words.some((w) => w.startsWith('beinsport'));
  if (!hasBein) return false;

  if (EPISODE_PATTERN.test(norm)) return false;
  if (NON_SPORTS_WORDS.some((k) => hasPhraseWords(words, k))) return false;

  const normGenres = genres.map(normalizeText).filter(Boolean);
  if (normGenres.length > 0) {
    if (normGenres.some((g) => splitWords(g).some((w) => EXCLUDED_GENRES.has(w)))) {
      return false;
    }
    if (
      normGenres.some((g) =>
        splitWords(g).some((w) => w === 'sport' || w === 'sports' || w === 'رياضه' || w === 'الرياضيه'),
      )
    ) {
      return true;
    }
  }

  return SPORT_SIGNAL_WORDS.some((phrase) => {
    if (hasPhraseWords(words, phrase)) return true;
    const pWords = splitWords(phrase);
    return pWords.length === 1 && words.some((w) => w.replace(/\d+$/, '') === pWords[0]);
  });
}

export function isAddonAlwanChannel(name: string, genres: string[] = []): boolean {
  const norm = normalizeText(name);
  if (!norm) return false;
  const words = splitWords(norm);
  if (!words.length) return false;
  if (EPISODE_PATTERN.test(norm)) return false;
  if (NON_SPORTS_WORDS.some((k) => hasPhraseWords(words, k))) return false;

  const normGenres = genres.map(normalizeText).filter(Boolean);
  if (normGenres.some((g) => splitWords(g).some((w) => EXCLUDED_GENRES.has(w)))) {
    return false;
  }

  return ALWAN_PHRASES.some((phrase) => {
    if (hasPhraseWords(words, phrase)) return true;
    const pWords = splitWords(phrase);
    return pWords.length === 1 && words.some((w) => w.replace(/\d+$/, '') === pWords[0]);
  });
}

export function classifyAddonAudioBrand(
  name: string,
  genres: string[] = [],
): 'BEIN_SPORTS' | 'ALWAN' | null {
  if (isAddonBeinSportsChannel(name, genres)) return 'BEIN_SPORTS';
  if (isAddonAlwanChannel(name, genres)) return 'ALWAN';
  return null;
}

export function isSportsChannelOrEvent(meta: StremioCatalogMeta, catalogName = ''): boolean {
  const norm = normalizeText(`${meta.name} ${catalogName} ${meta.genres.join(' ')}`);
  if (!norm) return false;
  const words = splitWords(norm);
  if (EPISODE_PATTERN.test(norm)) return false;
  if (NON_SPORTS_WORDS.some((k) => hasPhraseWords(words, k))) return false;
  const normGenres = meta.genres.map(normalizeText).filter(Boolean);
  if (normGenres.some((g) => splitWords(g).some((w) => EXCLUDED_GENRES.has(w)))) {
    return false;
  }
  if (classifyAddonAudioBrand(meta.name, meta.genres) !== null) return true;
  if (
    normGenres.some((g) =>
      splitWords(g).some((w) => w === 'sport' || w === 'sports' || w === 'رياضه' || w === 'الرياضيه'),
    )
  ) {
    return true;
  }
  return GENERAL_SPORTS_WORDS.some((kw) => hasPhraseWords(words, kw) || norm.includes(kw));
}

const QUALITY_LEVELS: Array<[number, RegExp, string]> = [
  [0, /(^| )sd( |$)/, 'SD'],
  [1, /(^| )360p?( |$)/, '360p'],
  [2, /(^| )480p?( |$)/, '480p'],
  [3, /(^| )576p?( |$)/, '576p'],
  [4, /(^| )(720p?|hd)( |$)/, 'HD'],
  [5, /(^| )(1080p?|fhd|full hd)( |$)/, 'FHD'],
  [6, /(^| )(1440p?|qhd)( |$)/, 'QHD'],
  [7, /(^| )(2160p?|uhd|4k)( |$)/, '4K'],
  [8, /(^| )(4320p?|8k)( |$)/, '8K'],
];

export function detectQuality(name: string, extra = ''): { rank: number; label: string } {
  const norm = normalizeText(`${name} ${extra}`);
  if (!norm) return { rank: 99, label: '' };
  for (let i = QUALITY_LEVELS.length - 1; i >= 0; i--) {
    const [rank, regex, label] = QUALITY_LEVELS[i];
    if (regex.test(norm)) return { rank, label };
  }
  return { rank: 99, label: '' };
}

export function extractMatchMetadata(meta: StremioCatalogMeta): {
  isMatchEvent: boolean;
  matchTeams?: { home: string; away: string };
  tournament?: string;
  matchTimeOrStatus?: string;
} {
  const raw = meta.name.trim();
  const vsMatch = raw.match(/^(.+?)\s+(?:vs\.?|v|ضد|×)\s+(.+?)(?:\s*[-|•]\s*(.+))?$/i);
  if (vsMatch) {
    const home = vsMatch[1].trim();
    const away = vsMatch[2].trim();
    if (home.length >= 2 && away.length >= 2) {
      return {
        isMatchEvent: true,
        matchTeams: { home, away },
        tournament: meta.genres[0] || undefined,
        matchTimeOrStatus: vsMatch[3]?.trim() || undefined,
      };
    }
  }
  return {
    isMatchEvent: false,
    tournament: meta.genres[0] || undefined,
  };
}

export function toSportsChannelItem(
  addon: StremioAddon,
  catalog: StremioCatalogDescriptor,
  meta: StremioCatalogMeta,
): SportsChannelItem {
  const audioBrand = classifyAddonAudioBrand(meta.name, meta.genres);
  const brand: SportsChannelBrand = audioBrand ?? 'SPORTS_OTHER';
  const quality = detectQuality(meta.name, meta.genres.join(' '));
  const matchInfo = extractMatchMetadata(meta);
  return {
    key: `${addon.id}::${meta.type}::${meta.id}`,
    id: meta.id,
    type: meta.type || 'tv',
    name: meta.name,
    addonId: addon.id,
    addonName: addon.name,
    addonUrl: addon.url,
    catalogId: catalog.id,
    catalogName: catalog.name || catalog.id,
    genres: meta.genres,
    logo: meta.logo || meta.poster,
    poster: meta.poster,
    description: meta.description,
    brand,
    qualityLabel: quality.label,
    qualityRank: quality.rank,
    ...matchInfo,
  };
}

export function selectArabiaTvCatalog(
  descriptors: StremioCatalogDescriptor[],
): StremioCatalogDescriptor | null {
  const tvCatalogs = descriptors.filter(
    (d) => d.type.toLowerCase() === 'tv' && !d.searchRequired,
  );
  if (!tvCatalogs.length) return null;
  return (
    tvCatalogs.find((d) => d.id.toLowerCase() === 'vavoo_tv_ar') ||
    tvCatalogs.find((d) => d.id.toLowerCase() === 'vavoo_tv_home_ar') ||
    tvCatalogs.find((d) => d.id.toLowerCase().endsWith('_ar')) ||
    tvCatalogs.find(
      (d) =>
        d.name.toLowerCase() === 'arabia' ||
        d.name.toLowerCase().includes('arab') ||
        d.name.includes('عرب'),
    ) ||
    tvCatalogs[0]
  );
}

export function buildAudioAddonChannels(
  addon: StremioAddon,
  catalogName: string,
  metas: StremioCatalogMeta[],
  channelOrder: string[] = [],
): ExternalAudioChannel[] {
  const seen = new Set<string>();
  const rawList: ExternalAudioChannel[] = [];
  let seq = 0;

  for (const meta of metas) {
    const brand = classifyAddonAudioBrand(meta.name, meta.genres);
    if (!brand) continue;
    if (seen.has(meta.id)) continue;
    seen.add(meta.id);
    seq++;
    const q = detectQuality(meta.name, meta.genres.join(' '));
    rawList.push({
      id: `addon:${addon.id}:${meta.id}`,
      name: meta.name,
      number: String(seq),
      streamUrl: '',
      brand,
      categoryName: `Audio Addons • ${catalogName || 'Arabia'}`,
      containerExtension: 'm3u8',
      qualityRank: q.rank,
      qualityLabel: q.label,
      addonId: addon.id,
      addonItemId: meta.id,
      addonUrl: addon.url,
      httpHeaders: {},
      fallbackCandidates: [],
      activeSourceLabel: '',
    });
  }

  const sortNumber = (name: string, num: string) => {
    const m = name.match(/(\d+)/);
    if (m) return Number(m[1]);
    return Number(num) || Number.MAX_SAFE_INTEGER;
  };

  rawList.sort((a, b) => {
    const brandRankA = a.brand === 'BEIN_SPORTS' ? 0 : 1;
    const brandRankB = b.brand === 'BEIN_SPORTS' ? 0 : 1;
    if (brandRankA !== brandRankB) return brandRankA - brandRankB;
    if (a.qualityRank !== b.qualityRank) return a.qualityRank - b.qualityRank;
    const numDiff = sortNumber(a.name, a.number) - sortNumber(b.name, b.number);
    if (numDiff !== 0) return numDiff;
    return normalizeText(a.name).localeCompare(normalizeText(b.name));
  });

  const cleanOrder = channelOrder.map((e) => e.trim()).filter(Boolean);
  let ordered = rawList;
  if (cleanOrder.length > 0) {
    const remaining = [...rawList];
    const prioritized: ExternalAudioChannel[] = [];
    for (const entry of cleanOrder) {
      const normEntry = normalizeText(entry);
      const idx = remaining.findIndex(
        (ch) =>
          ch.addonItemId.toLowerCase() === entry.toLowerCase() ||
          ch.name.trim().toLowerCase() === entry.toLowerCase() ||
          (normEntry && normalizeText(ch.name) === normEntry),
      );
      if (idx >= 0) {
        prioritized.push(remaining.splice(idx, 1)[0]);
      }
    }
    ordered = [...prioritized, ...remaining];
  }

  return ordered.map((ch, idx) => ({ ...ch, number: String(idx + 1) }));
}

export function isAllowedAudioCandidate(candidate: Pick<ExternalAudioStreamCandidate, 'url' | 'sourceLabel'>): boolean {
  const cleanUrl = candidate.url.trim().toLowerCase();
  if (!cleanUrl) return false;
  const blocked = ['/v2/', '/live2/play3/', '/play3/', '/proxy/', '(v2)', '[v2]', '(play3)', '[play3]', '(proxy)', '[proxy]'];
  if (blocked.some((b) => cleanUrl.includes(b))) return false;
  const label = candidate.sourceLabel.trim().toLowerCase();
  return label === 'clean' || label === 'nofreeze' || label === 'no-freeze' || label === 'no freeze';
}

export function toAudioCandidatesFromStreams(
  streams: AddonStreamSource[],
): ExternalAudioStreamCandidate[] {
  const seen = new Set<string>();
  const out: ExternalAudioStreamCandidate[] = [];

  for (const s of streams) {
    if (s.kind !== 'Clean' && s.kind !== 'NoFreeze') continue;
    const url = s.url.trim();
    if (!url) continue;
    const headerKey = Object.entries(s.headers || {})
      .sort(([a], [b]) => a.localeCompare(b))
      .map(([k, v]) => `${k.toLowerCase()}=${v}`)
      .join('&');
    const dedup = `${url}|${headerKey}`;
    if (seen.has(dedup)) continue;
    seen.add(dedup);

    const candidate: ExternalAudioStreamCandidate = {
      url,
      httpHeaders: s.headers || {},
      containerExtension: s.detectedExtension || (url.toLowerCase().includes('.m3u8') ? 'm3u8' : ''),
      sourceLabel: s.kind,
    };
    if (isAllowedAudioCandidate(candidate)) {
      out.push(candidate);
    }
  }
  return out;
}
