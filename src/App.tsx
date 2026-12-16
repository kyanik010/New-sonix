import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type {
  AddonStreamSource,
  AudioBrandFilter,
  ExternalAudioChannel,
  NavTab,
  SonixAddonControlState,
  SonixPreferences,
  SportsChannelItem,
  StremioAddon,
} from './types/sonix';
import {
  clearAllWebCache,
  getOrCreateDeviceUid,
  loadControlState,
  loadFavoriteKeys,
  loadInstalledAddons,
  loadPreferences,
  loadRecentChannels,
  pushRecentChannel,
  saveControlState,
  saveFavoriteKeys,
  saveInstalledAddons,
  savePreferences,
} from './services/storage';
import {
  fetchChannelStreams,
  fetchManifest,
  fetchManifestWithSonixFallback,
  fetchMarketAddons,
  loadAllSportsCatalogs,
  loadAudioAddonCatalog,
  resolveExternalAudioStreams,
  syncSonixPanelControl,
} from './services/sonixApi';
import { ensureDefaultAddons, normalizeText } from './services/addonPolicy';
import { VideoPlayerEngine, type VideoSnapshot } from './engine/VideoPlayerEngine';
import {
  ExternalAudioEngine,
  type ExternalAudioSnapshot,
} from './engine/ExternalAudioEngine';
import { Header } from './components/Header';
import { BottomNav } from './components/BottomNav';
import { HomePage } from './pages/HomePage';
import { MatchesPage } from './pages/MatchesPage';
import { ChannelsPage } from './pages/ChannelsPage';
import { WatchPage } from './pages/WatchPage';
import { AddonsPage } from './pages/AddonsPage';
import { SettingsPage } from './pages/SettingsPage';

const INITIAL_VIDEO_SNAPSHOT: VideoSnapshot = {
  phase: 'idle',
  currentTimeSec: 0,
  durationSec: 0,
  isLive: true,
  liveOffsetMs: -1,
  isMutedByExternalAudio: false,
  volume: 1,
  viaProxy: false,
  errorMessage: null,
  resolutionLabel: '',
};

const INITIAL_AUDIO_SNAPSHOT: ExternalAudioSnapshot = {
  activeChannel: null,
  status: 'IDLE',
  statusMessage: null,
  errorMessage: null,
  retryAttempt: 0,
  maxRetries: 6,
  volumePercent: 100,
  loudnessBoostEnabled: true,
  syncOffsetMs: 0,
  activeSourceLabel: '',
  audioVerified: false,
  boostActive: false,
};

export const App: React.FC = () => {
  const [prefs, setPrefs] = useState<SonixPreferences>(() => loadPreferences());
  const [addons, setAddons] = useState<StremioAddon[]>(() => loadInstalledAddons());
  const [controlState, setControlState] = useState<SonixAddonControlState | null>(() =>
    loadControlState(),
  );
  const [activeTab, setActiveTab] = useState<NavTab>('home');
  const [searchQuery, setSearchQuery] = useState('');

  // Sports catalog state
  const [channels, setChannels] = useState<SportsChannelItem[]>([]);
  const [isLoadingCatalog, setIsLoadingCatalog] = useState(true);
  const [catalogError, setCatalogError] = useState<string | null>(null);
  const [favoriteKeys, setFavoriteKeys] = useState<string[]>(() => loadFavoriteKeys());
  const [recentChannels, setRecentChannels] = useState<SportsChannelItem[]>(() =>
    loadRecentChannels(),
  );

  // Market addons
  const [marketOfficial, setMarketOfficial] = useState<StremioAddon[]>([]);
  const [marketCommunity, setMarketCommunity] = useState<StremioAddon[]>([]);
  const [marketLoading, setMarketLoading] = useState(false);
  const [marketWarning, setMarketWarning] = useState<string | null>(null);

  // Active Watch channel & video state
  const [watchingChannel, setWatchingChannel] = useState<SportsChannelItem | null>(null);
  const [videoStreams, setVideoStreams] = useState<AddonStreamSource[]>([]);
  const [activeStreamIndex, setActiveStreamIndex] = useState(0);
  const [isLoadingStreams, setIsLoadingStreams] = useState(false);
  const [streamError, setStreamError] = useState<string | null>(null);
  const [videoSnapshot, setVideoSnapshot] = useState<VideoSnapshot>(INITIAL_VIDEO_SNAPSHOT);

  // Integrated External Audio / Audio Addons state
  const [audioAddon, setAudioAddon] = useState<StremioAddon | null>(null);
  const [audioAddonInstalled, setAudioAddonInstalled] = useState(false);
  const [audioAddonEnabled, setAudioAddonEnabled] = useState(false);
  const [audioCatalogLoading, setAudioCatalogLoading] = useState(false);
  const [audioCatalogError, setAudioCatalogError] = useState<string | null>(null);
  const [audioChannels, setAudioChannels] = useState<ExternalAudioChannel[]>([]);
  const [audioSearchQuery, setAudioSearchQuery] = useState('');
  const [audioBrandFilter, setAudioBrandFilter] = useState<AudioBrandFilter>('ALL');
  const [audioSnapshot, setAudioSnapshot] = useState<ExternalAudioSnapshot>(() => ({
    ...INITIAL_AUDIO_SNAPSHOT,
    volumePercent: loadPreferences().externalAudioVolume,
    loudnessBoostEnabled: loadPreferences().loudnessBoostEnabled,
    syncOffsetMs: loadPreferences().syncOffsetMs,
  }));

  const videoEngineRef = useRef<VideoPlayerEngine | null>(null);
  const audioEngineRef = useRef<ExternalAudioEngine | null>(null);
  const addonsRef = useRef(addons);
  addonsRef.current = addons;
  const audioAddonRef = useRef(audioAddon);
  audioAddonRef.current = audioAddon;

  useEffect(() => {
    document.documentElement.setAttribute('data-theme', prefs.themeId);
  }, [prefs.themeId]);

  useEffect(() => {
    const vEngine = new VideoPlayerEngine((snap) => setVideoSnapshot(snap));
    const initPrefs = loadPreferences();
    const aEngine = new ExternalAudioEngine({
      videoEngine: vEngine,
      initialVolumePercent: initPrefs.externalAudioVolume,
      initialLoudnessBoost: initPrefs.loudnessBoostEnabled,
      initialOffsetMs: initPrefs.syncOffsetMs,
      onRenewChannel: async (ch) => {
        const targetAddon =
          addonsRef.current.find((a) => a.id === ch.addonId && a.url === ch.addonUrl) ||
          addonsRef.current.find((a) => a.id === ch.addonId) ||
          audioAddonRef.current;
        if (!targetAddon) throw new Error('إضافة Audio Addons غير متاحة');
        return resolveExternalAudioStreams(targetAddon, ch);
      },
      onSnapshot: (snap) => setAudioSnapshot(snap),
    });
    videoEngineRef.current = vEngine;
    audioEngineRef.current = aEngine;

    return () => {
      aEngine.dispose();
      vEngine.dispose();
      videoEngineRef.current = null;
      audioEngineRef.current = null;
    };
  }, []);

  const refreshSportsCatalogs = useCallback(
    async (targetAddons: StremioAddon[], sportsOnlyFlag: boolean) => {
      setIsLoadingCatalog(true);
      setCatalogError(null);
      try {
        const res = await loadAllSportsCatalogs(targetAddons, {
          sportsOnly: sportsOnlyFlag,
        });
        setChannels(res.items);
        if (res.catalogErrors.length > 0 && res.items.length === 0) {
          setCatalogError(res.catalogErrors[0]);
        }
        const saved = saveInstalledAddons(res.refreshedAddons);
        setAddons(saved);
      } catch (err) {
        setCatalogError(
          err instanceof Error ? err.message : 'تعذر تحميل القنوات الرياضية حالياً.',
        );
      } finally {
        setIsLoadingCatalog(false);
      }
    },
    [],
  );

  useEffect(() => {
    let active = true;
    void refreshSportsCatalogs(addonsRef.current, prefs.showSportsOnly);

    const uid = getOrCreateDeviceUid();
    void syncSonixPanelControl(uid).then((remoteControl) => {
      if (!active || !remoteControl) return;
      saveControlState(remoteControl);
      setControlState(remoteControl);
      if (remoteControl.revision > 0) {
        const merged = ensureDefaultAddons(addonsRef.current, remoteControl);
        saveInstalledAddons(merged);
        setAddons(merged);
      }
    });

    return () => {
      active = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  const refreshAudioCatalog = useCallback(async () => {
    setAudioCatalogLoading(true);
    setAudioCatalogError(null);
    const res = await loadAudioAddonCatalog(
      addonsRef.current,
      controlState?.channelOrder || [],
    );
    setAudioAddonInstalled(res.addonInstalled);
    setAudioAddonEnabled(res.addonEnabled);
    setAudioAddon(res.addon);
    setAudioChannels(res.channels);
    setAudioCatalogError(res.errorMessage);
    setAudioCatalogLoading(false);
  }, [controlState]);

  const ensureAudioCatalogLoaded = useCallback(() => {
    if (audioChannels.length === 0 && !audioCatalogLoading) {
      void refreshAudioCatalog();
    }
  }, [audioChannels.length, audioCatalogLoading, refreshAudioCatalog]);

  const loadStreamsForChannel = useCallback(
    async (channel: SportsChannelItem) => {
      const engine = videoEngineRef.current;
      const addon =
        addonsRef.current.find(
          (a) => a.id === channel.addonId && a.url === channel.addonUrl,
        ) ||
        addonsRef.current.find((a) => a.id === channel.addonId) || {
          id: channel.addonId,
          name: channel.addonName,
          version: '',
          description: '',
          url: channel.addonUrl,
          types: [channel.type],
          resources: ['catalog', 'stream'],
          enabled: true,
          source: 'CUSTOM' as const,
          configurationRequired: false,
          configureUrl: '',
          hasSearchCatalog: false,
          catalogs: [],
        };

      setIsLoadingStreams(true);
      setStreamError(null);
      setVideoStreams([]);
      setActiveStreamIndex(0);

      try {
        const streams = await fetchChannelStreams({
          addon,
          type: channel.type,
          itemId: channel.id,
          mode: 'video',
        });
        setVideoStreams(streams);
        if (streams.length === 0) {
          setStreamError('لم يتم العثور على روابط بث لهذه القناة في الإضافة.');
        } else if (engine) {
          await engine.loadSource(streams[0], {
            forceProxy: prefs.preferProxyForStreams,
          });
        }
      } catch (err) {
        setStreamError(
          err instanceof Error ? err.message : 'تعذر جلب روابط البث من الإضافة.',
        );
      } finally {
        setIsLoadingStreams(false);
      }
    },
    [prefs.preferProxyForStreams],
  );

  const handlePlayChannel = useCallback(
    (item: SportsChannelItem) => {
      setWatchingChannel(item);
      setRecentChannels(pushRecentChannel(item));
      void loadStreamsForChannel(item);
    },
    [loadStreamsForChannel],
  );

  const handleSelectStream = useCallback(
    (index: number) => {
      const target = videoStreams[index];
      if (!target || !videoEngineRef.current) return;
      setActiveStreamIndex(index);
      setStreamError(null);
      void videoEngineRef.current.loadSource(target, {
        forceProxy: prefs.preferProxyForStreams,
      });
    },
    [videoStreams, prefs.preferProxyForStreams],
  );

  const handleAttachVideoRef = useCallback((el: HTMLVideoElement | null) => {
    videoEngineRef.current?.attachElement(el);
  }, []);

  const handleSelectExternalAudioChannel = useCallback(
    async (ch: ExternalAudioChannel) => {
      const engine = audioEngineRef.current;
      const addon =
        addonsRef.current.find((a) => a.id === ch.addonId && a.url === ch.addonUrl) ||
        addonsRef.current.find((a) => a.id === ch.addonId) ||
        audioAddonRef.current;
      if (!engine || !addon) return;

      setAudioSnapshot((prev) => ({
        ...prev,
        activeChannel: ch,
        status: 'CONNECTING',
        statusMessage: `جارٍ جلب روابط Clean / No-Freeze لـ ${ch.name}...`,
        errorMessage: null,
      }));

      try {
        const resolved = await resolveExternalAudioStreams(addon, ch);
        await engine.attachChannel(resolved);
      } catch (err) {
        engine.detach(true);
        setAudioSnapshot((prev) => ({
          ...prev,
          activeChannel: ch,
          status: 'ERROR',
          statusMessage: null,
          errorMessage:
            err instanceof Error
              ? err.message
              : 'تعذر تشغيل قناة التعليق الصوتي المختارة.',
        }));
      }
    },
    [],
  );

  const handleToggleFavorite = useCallback((key: string) => {
    setFavoriteKeys((prev) => {
      const next = prev.includes(key)
        ? prev.filter((k) => k !== key)
        : [key, ...prev];
      saveFavoriteKeys(next);
      return next;
    });
  }, []);

  const handleUpdatePrefs = useCallback(
    (patch: Partial<SonixPreferences>) => {
      setPrefs((prev) => {
        const next = { ...prev, ...patch };
        savePreferences(next);
        if (patch.showSportsOnly !== undefined && patch.showSportsOnly !== prev.showSportsOnly) {
          void refreshSportsCatalogs(addonsRef.current, next.showSportsOnly);
        }
        return next;
      });
    },
    [refreshSportsCatalogs],
  );

  const handleLoadMarket = useCallback(async () => {
    setMarketLoading(true);
    setMarketWarning(null);
    try {
      const res = await fetchMarketAddons();
      setMarketOfficial(res.official);
      setMarketCommunity(res.community);
      setMarketWarning(res.warningMessage);
    } catch (err) {
      setMarketWarning(
        err instanceof Error ? err.message : 'تعذر تحميل سوق الإضافات.',
      );
    } finally {
      setMarketLoading(false);
    }
  }, []);

  const handleInstallFromUrl = useCallback(
    async (url: string) => {
      const addon = await fetchManifest(url, 'CUSTOM');
      const next = saveInstalledAddons([
        ...addonsRef.current.filter(
          (a) =>
            !(
              a.id.toLowerCase() === addon.id.toLowerCase() &&
              a.url.trim().toLowerCase() === addon.url.trim().toLowerCase()
            ),
        ),
        addon,
      ]);
      setAddons(next);
      await refreshSportsCatalogs(next, prefs.showSportsOnly);
    },
    [prefs.showSportsOnly, refreshSportsCatalogs],
  );

  const handleInstallAddonObject = useCallback(
    async (addon: StremioAddon) => {
      const fresh = await fetchManifest(addon.url, addon.source);
      const next = saveInstalledAddons([
        ...addonsRef.current.filter(
          (a) =>
            !(
              a.id.toLowerCase() === fresh.id.toLowerCase() &&
              a.url.trim().toLowerCase() === fresh.url.trim().toLowerCase()
            ),
        ),
        fresh,
      ]);
      setAddons(next);
      await refreshSportsCatalogs(next, prefs.showSportsOnly);
    },
    [prefs.showSportsOnly, refreshSportsCatalogs],
  );

  const handleToggleAddon = useCallback(
    (idOrKey: string) => {
      const next = saveInstalledAddons(
        addonsRef.current.map((a) =>
          a.id === idOrKey || `${a.id}::${a.url}` === idOrKey
            ? { ...a, enabled: !a.enabled }
            : a,
        ),
      );
      setAddons(next);
      void refreshSportsCatalogs(next, prefs.showSportsOnly);
    },
    [prefs.showSportsOnly, refreshSportsCatalogs],
  );

  const handleRefreshSingleAddon = useCallback(
    async (addon: StremioAddon) => {
      const fresh = await fetchManifestWithSonixFallback(addon);
      const next = saveInstalledAddons(
        addonsRef.current.map((a) =>
          a.id === addon.id && a.url === addon.url
            ? { ...fresh, source: a.source, enabled: a.enabled }
            : a,
        ),
      );
      setAddons(next);
      await refreshSportsCatalogs(next, prefs.showSportsOnly);
    },
    [prefs.showSportsOnly, refreshSportsCatalogs],
  );

  const handleRemoveAddon = useCallback(
    (idOrKey: string) => {
      const next = saveInstalledAddons(
        addonsRef.current.filter(
          (a) => a.id !== idOrKey && `${a.id}::${a.url}` !== idOrKey,
        ),
      );
      setAddons(next);
      void refreshSportsCatalogs(next, prefs.showSportsOnly);
    },
    [prefs.showSportsOnly, refreshSportsCatalogs],
  );

  const favoriteSet = useMemo(() => new Set(favoriteKeys), [favoriteKeys]);

  const searchedChannels = useMemo(() => {
    const q = normalizeText(searchQuery);
    if (!q) return channels;
    return channels.filter((c) => {
      const text = normalizeText(
        `${c.name} ${c.catalogName} ${c.addonName} ${c.genres.join(' ')}`,
      );
      return text.includes(q);
    });
  }, [channels, searchQuery]);

  const relatedChannels = useMemo(() => {
    if (!watchingChannel) return channels.slice(0, 24);
    const others = channels.filter((c) => c.key !== watchingChannel.key);
    return [watchingChannel, ...others].slice(0, 40);
  }, [channels, watchingChannel]);

  const handleSelectTab = (tab: NavTab) => {
    setWatchingChannel(null);
    setActiveTab(tab);
  };

  return (
    <div className="min-h-screen bg-[#060D1A] pb-16 text-slate-100 md:pb-6">
      <Header
        activeTab={activeTab}
        onSelectTab={handleSelectTab}
        searchQuery={searchQuery}
        onSearchChange={setSearchQuery}
        isSyncing={isLoadingCatalog}
        onRefresh={() => void refreshSportsCatalogs(addons, prefs.showSportsOnly)}
      />

      <main className="mx-auto max-w-[1600px] px-4 pt-5 md:px-6 md:pt-6">
        {watchingChannel ? (
          <WatchPage
            channel={watchingChannel}
            isFavorite={favoriteSet.has(watchingChannel.key)}
            streams={videoStreams}
            activeStreamIndex={activeStreamIndex}
            isLoadingStreams={isLoadingStreams}
            streamError={streamError}
            videoSnapshot={videoSnapshot}
            externalAudio={{
              activeChannel: audioSnapshot.activeChannel,
              status: audioSnapshot.status,
              statusMessage: audioSnapshot.statusMessage,
              errorMessage: audioSnapshot.errorMessage,
              syncOffsetMs: audioSnapshot.syncOffsetMs,
              activeSourceLabel: audioSnapshot.activeSourceLabel,
              volumePercent: audioSnapshot.volumePercent,
              loudnessBoostEnabled: audioSnapshot.loudnessBoostEnabled,
              boostActive: audioSnapshot.boostActive,
            }}
            audioAddonState={{
              addonName: audioAddon?.name ?? null,
              addonInstalled: audioAddonInstalled,
              addonEnabled: audioAddonEnabled,
              isLoadingCatalog: audioCatalogLoading,
              catalogError: audioCatalogError,
              channels: audioChannels,
              searchQuery: audioSearchQuery,
              brandFilter: audioBrandFilter,
            }}
            relatedChannels={relatedChannels}
            onAttachVideoRef={handleAttachVideoRef}
            onSelectStream={handleSelectStream}
            onReloadStreams={() => void loadStreamsForChannel(watchingChannel)}
            onTogglePlayPause={() => videoEngineRef.current?.togglePlayPause()}
            onVideoVolumeChange={(vol) => videoEngineRef.current?.setUserVolume(vol)}
            onEnsureAudioCatalogLoaded={ensureAudioCatalogLoaded}
            onRefreshAudioCatalog={() => void refreshAudioCatalog()}
            onAudioSearchChange={setAudioSearchQuery}
            onBrandFilterChange={setAudioBrandFilter}
            onSelectAudioChannel={(ch) => void handleSelectExternalAudioChannel(ch)}
            onDetachExternalAudio={() => audioEngineRef.current?.detach()}
            onRetryExternalAudio={() => void audioEngineRef.current?.retryNow()}
            onAudioVolumeChange={(vol) => {
              audioEngineRef.current?.setVolumePercent(vol);
              handleUpdatePrefs({ externalAudioVolume: vol });
            }}
            onToggleAudioBoost={(enabled) => {
              audioEngineRef.current?.setLoudnessBoost(enabled);
              handleUpdatePrefs({ loudnessBoostEnabled: enabled });
            }}
            onQuickOffsetChange={(offsetMs) => {
              audioEngineRef.current?.setSyncOffsetMs(offsetMs);
              handleUpdatePrefs({ syncOffsetMs: offsetMs });
            }}
            onToggleFavorite={handleToggleFavorite}
            onPlayRelated={handlePlayChannel}
            onBack={() => {
              setWatchingChannel(null);
            }}
          />
        ) : activeTab === 'home' ? (
          <HomePage
            channels={searchedChannels}
            recentChannels={recentChannels}
            favoriteKeys={favoriteSet}
            isLoading={isLoadingCatalog}
            error={catalogError}
            onPlayChannel={handlePlayChannel}
            onToggleFavorite={handleToggleFavorite}
            onNavigateTab={handleSelectTab}
          />
        ) : activeTab === 'matches' ? (
          <MatchesPage
            channels={searchedChannels}
            favoriteKeys={favoriteSet}
            onPlayChannel={handlePlayChannel}
            onToggleFavorite={handleToggleFavorite}
            onNavigateTab={handleSelectTab}
          />
        ) : activeTab === 'channels' ? (
          <ChannelsPage
            channels={searchedChannels}
            favoriteKeys={favoriteSet}
            onPlayChannel={handlePlayChannel}
            onToggleFavorite={handleToggleFavorite}
          />
        ) : activeTab === 'addons' ? (
          <AddonsPage
            addons={addons}
            marketOfficial={marketOfficial}
            marketCommunity={marketCommunity}
            marketLoading={marketLoading}
            marketWarning={marketWarning}
            onLoadMarket={() => void handleLoadMarket()}
            onInstallFromUrl={handleInstallFromUrl}
            onInstallAddonObject={handleInstallAddonObject}
            onToggleAddon={handleToggleAddon}
            onRefreshAddon={handleRefreshSingleAddon}
            onRemoveAddon={handleRemoveAddon}
          />
        ) : (
          <SettingsPage
            prefs={prefs}
            onUpdatePrefs={handleUpdatePrefs}
            onClearHistory={() => {
              clearAllWebCache();
              setRecentChannels([]);
            }}
          />
        )}
      </main>

      <BottomNav activeTab={activeTab} onSelectTab={handleSelectTab} />
    </div>
  );
};

export default App;
