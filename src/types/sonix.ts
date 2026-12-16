export type AddonSource = 'DEFAULT' | 'OFFICIAL' | 'COMMUNITY' | 'CUSTOM';

export type AddonStreamSourceKind =
  | 'Clean'
  | 'V2'
  | 'Play3'
  | 'Direct'
  | 'NoFreeze'
  | 'Proxy';

export interface StremioCatalogDescriptor {
  type: string;
  id: string;
  name: string;
  extraNames: string[];
  searchRequired: boolean;
}

export interface StremioAddon {
  id: string;
  name: string;
  version: string;
  description: string;
  logo?: string;
  url: string;
  types: string[];
  resources: string[];
  enabled: boolean;
  source: AddonSource;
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

export interface AddonStreamSource {
  name: string;
  title: string;
  url: string;
  headers: Record<string, string>;
  notWebReady?: boolean;
  kind: AddonStreamSourceKind;
  isPlayableProbe?: boolean;
  ttfbMs?: number;
  detectedExtension?: string;
}

export type SportsChannelBrand = 'BEIN_SPORTS' | 'ALWAN' | 'SPORTS_OTHER';

export interface SportsChannelItem {
  key: string; // `${addon.id}::${type}::${id}`
  id: string;
  type: string;
  name: string;
  addonId: string;
  addonName: string;
  addonUrl: string;
  catalogId: string;
  catalogName: string;
  genres: string[];
  logo?: string;
  poster?: string;
  description?: string;
  brand: SportsChannelBrand;
  qualityLabel: string;
  qualityRank: number;
  isMatchEvent: boolean;
  matchTeams?: { home: string; away: string };
  tournament?: string;
  matchTimeOrStatus?: string;
}

export type AudioBrandFilter = 'ALL' | 'BEIN_SPORTS' | 'ALWAN';

export interface ExternalAudioStreamCandidate {
  url: string;
  httpHeaders: Record<string, string>;
  containerExtension: string;
  sourceLabel: string;
}

export interface ExternalAudioChannel {
  id: string;
  name: string;
  number: string;
  streamUrl: string;
  brand: 'BEIN_SPORTS' | 'ALWAN';
  categoryName: string;
  containerExtension: string;
  qualityRank: number;
  qualityLabel: string;
  addonId: string;
  addonItemId: string;
  addonUrl: string;
  httpHeaders: Record<string, string>;
  fallbackCandidates: ExternalAudioStreamCandidate[];
  activeSourceLabel: string;
}

export type ExternalAudioStatus =
  | 'IDLE'
  | 'LOADING_CATALOG'
  | 'CONNECTING'
  | 'BUFFERING'
  | 'ACTIVE'
  | 'RECOVERING'
  | 'ERROR';

export interface SonixAddonControlState {
  manifestUrl: string;
  isEnabled: boolean;
  isCleared: boolean;
  channelOrder: string[];
  revision: number;
  updatedAt?: string;
}

export interface SonixPreferences {
  themeId: 'emerald-pitch' | 'midnight-stadium' | 'gold-champions';
  showSportsOnly: boolean;
  preferProxyForStreams: boolean;
  loudnessBoostEnabled: boolean;
  externalAudioVolume: number; // 0..100
  syncOffsetMs: number; // -10000..10000
}

export type NavTab = 'home' | 'matches' | 'channels' | 'addons' | 'settings';
