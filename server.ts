import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import express, { type Request, type Response } from 'express';
import cors from 'cors';
import {
  fetchAddonCatalog,
  fetchAddonMeta,
  fetchAddonStreams,
  fetchAndNormalizeManifest,
  fetchMarketCatalogs,
} from './src/server/stremioService.ts';
import { NO_ALLOWED_AUDIO_SOURCES_ERROR_AR } from './src/server/audioPolicy.ts';
import {
  assertTargetAllowedForSession,
  createStreamProxySession,
  getStreamProxySession,
  rewriteDashManifest,
  rewriteHlsPlaylist,
} from './src/server/streamProxyRegistry.ts';
import { safeFetchWithRedirects } from './src/server/headerPolicy.ts';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const SONIX_SUPABASE_URL =
  process.env.SONIX_SUPABASE_URL || 'https://ganqdgstfriegfwainoz.supabase.co';
const SONIX_SUPABASE_ANON_KEY =
  process.env.SONIX_SUPABASE_ANON_KEY ||
  'sb_publishable_yOn2frVZ8pJlzscXrzwZpw_8BeGXa1L';

const app = express();
app.set('trust proxy', true);
app.use(cors());
app.use(express.json({ limit: '512kb' }));

app.get('/api/health', (_req: Request, res: Response) => {
  res.json({
    ok: true,
    service: 'sonix-web',
    node: process.version,
    timestamp: new Date().toISOString(),
  });
});

app.post('/api/addons/manifest', async (req: Request, res: Response) => {
  try {
    const manifestUrl = String(req.body?.url ?? '').trim();
    const source = req.body?.source ?? 'CUSTOM';
    if (!manifestUrl) {
      res.status(400).json({ error: 'يرجى إدخال رابط manifest الخاص بالإضافة.' });
      return;
    }
    const addon = await fetchAndNormalizeManifest(manifestUrl, source);
    res.json({ addon });
  } catch (err) {
    res.status(400).json({
      error: err instanceof Error ? err.message : 'تعذر قراءة بيانات الإضافة.',
    });
  }
});

app.post('/api/addons/market', async (_req: Request, res: Response) => {
  try {
    const result = await fetchMarketCatalogs();
    res.json(result);
  } catch (err) {
    res.status(502).json({
      error: err instanceof Error ? err.message : 'تعذر تحميل سوق الإضافات.',
    });
  }
});

app.post('/api/addons/catalog', async (req: Request, res: Response) => {
  try {
    const manifestUrl = String(req.body?.manifestUrl ?? '').trim();
    const catalogId = String(req.body?.catalogId ?? '').trim();
    const type = String(req.body?.type ?? 'tv').trim();
    const extraQuery = req.body?.extraQuery ? String(req.body.extraQuery) : undefined;
    if (!manifestUrl || !catalogId) {
      res.status(400).json({ error: 'معرف الإضافة والكتالوج مطلوبان.' });
      return;
    }
    const metas = await fetchAddonCatalog(manifestUrl, catalogId, type, extraQuery);
    res.json({ metas });
  } catch (err) {
    res.status(502).json({
      error: err instanceof Error ? err.message : 'تعذر جلب كتالوج الإضافة.',
    });
  }
});

app.post('/api/addons/meta', async (req: Request, res: Response) => {
  try {
    const manifestUrl = String(req.body?.manifestUrl ?? '').trim();
    const type = String(req.body?.type ?? 'tv').trim();
    const itemId = String(req.body?.itemId ?? '').trim();
    if (!manifestUrl || !itemId) {
      res.status(400).json({ error: 'معرف العنصر ورابط الإضافة مطلوبان.' });
      return;
    }
    const meta = await fetchAddonMeta(manifestUrl, type, itemId);
    res.json({ meta });
  } catch (err) {
    res.status(502).json({
      error: err instanceof Error ? err.message : 'تعذر جلب تفاصيل القناة.',
    });
  }
});

app.post('/api/addons/streams', async (req: Request, res: Response) => {
  try {
    const manifestUrl = String(req.body?.manifestUrl ?? '').trim();
    const type = String(req.body?.type ?? 'tv').trim();
    const itemId = String(req.body?.itemId ?? '').trim();
    const mode = req.body?.mode === 'audio' ? 'audio' : 'video';
    const probeAudio = req.body?.probeAudio !== false;
    if (!manifestUrl || !itemId) {
      res.status(400).json({ error: 'معرف القناة ورابط الإضافة مطلوبان.' });
      return;
    }

    const streams = await fetchAddonStreams({
      manifestUrl,
      addonId: req.body?.addonId ? String(req.body.addonId) : undefined,
      addonName: req.body?.addonName ? String(req.body.addonName) : undefined,
      types: Array.isArray(req.body?.types) ? req.body.types.map(String) : undefined,
      resources: Array.isArray(req.body?.resources) ? req.body.resources.map(String) : undefined,
      type,
      itemId,
      mode,
      probeAudio,
    });

    if (mode === 'audio' && streams.length === 0) {
      res.status(404).json({ error: NO_ALLOWED_AUDIO_SOURCES_ERROR_AR, streams: [] });
      return;
    }

    res.json({ streams });
  } catch (err) {
    res.status(502).json({
      error: err instanceof Error ? err.message : 'تعذر جلب مصادر البث.',
    });
  }
});

app.post('/api/sonix/sync', async (req: Request, res: Response) => {
  try {
    const deviceUid = String(req.body?.deviceUid ?? '').trim();
    if (deviceUid.length < 8) {
      res.status(400).json({ error: 'معرف الجهاز غير صالح' });
      return;
    }
    const resp = await fetch(`${SONIX_SUPABASE_URL}/functions/v1/sonix-device-api`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        apikey: SONIX_SUPABASE_ANON_KEY,
        Authorization: `Bearer ${SONIX_SUPABASE_ANON_KEY}`,
      },
      body: JSON.stringify({
        action: 'sync',
        device_uid: deviceUid,
        device_name: 'SONIX WEB',
        platform: 'android',
        app_version: '1.1.3',
        app_version_code: 7,
      }),
    });

    if (!resp.ok) {
      res.json({ configured: false, status: resp.status });
      return;
    }
    const data = await resp.json();
    res.json({ configured: true, data });
  } catch {
    res.json({ configured: false });
  }
});

app.post('/api/stream/register', async (req: Request, res: Response) => {
  try {
    const url = String(req.body?.url ?? '').trim();
    const headers =
      req.body?.headers && typeof req.body.headers === 'object'
        ? (req.body.headers as Record<string, string>)
        : undefined;
    if (!url) {
      res.status(400).json({ error: 'رابط البث مطلوب.' });
      return;
    }
    const session = await createStreamProxySession(url, headers);
    res.json({
      token: session.token,
      proxyUrl: `/api/stream/proxy?t=${encodeURIComponent(session.token)}`,
    });
  } catch (err) {
    res.status(400).json({
      error: err instanceof Error ? err.message : 'تعذر تسجيل جلسة البث.',
    });
  }
});

app.head('/api/stream/proxy', async (req: Request, res: Response) => {
  const token = String(req.query.t ?? '').trim();
  const explicitTarget = String(req.query.u ?? '').trim();
  const session = getStreamProxySession(token);
  if (!session) {
    res.status(403).end();
    return;
  }
  try {
    const targetUrl = explicitTarget
      ? await assertTargetAllowedForSession(session, explicitTarget)
      : session.originUrl;
    const { response } = await safeFetchWithRedirects(targetUrl, {
      originUrl: session.originUrl,
      headers: session.headers,
      method: 'HEAD',
      timeoutMs: 10000,
    });
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Content-Type', response.headers.get('content-type') || 'application/octet-stream');
    res.status(response.status).end();
  } catch {
    res.status(502).end();
  }
});

app.get('/api/stream/proxy', async (req: Request, res: Response) => {
  const token = String(req.query.t ?? '').trim();
  const explicitTarget = String(req.query.u ?? '').trim();

  const session = getStreamProxySession(token);
  if (!session) {
    res.status(403).json({ error: 'جلسة البث منتهية أو غير مصرح بها.' });
    return;
  }

  let targetUrl = session.originUrl;
  try {
    if (explicitTarget) {
      targetUrl = await assertTargetAllowedForSession(session, explicitTarget);
    }
  } catch (err) {
    res.status(403).json({
      error: err instanceof Error ? err.message : 'مسار البث غير مصرح به.',
    });
    return;
  }

  try {
    const reqHeaders: Record<string, string> = { ...session.headers };
    const range = req.headers.range;
    if (typeof range === 'string' && range.trim()) {
      reqHeaders.Range = range;
    }

    const { response, finalUrl } = await safeFetchWithRedirects(targetUrl, {
      originUrl: session.originUrl,
      headers: reqHeaders,
      timeoutMs: 15000,
    });

    const contentType = response.headers.get('content-type') || 'application/octet-stream';
    const lowerFinalPath = finalUrl.split('?')[0].toLowerCase();
    const isHlsPlaylist =
      contentType.toLowerCase().includes('mpegurl') ||
      contentType.toLowerCase().includes('m3u') ||
      lowerFinalPath.endsWith('.m3u8');
    const isDashManifest =
      contentType.toLowerCase().includes('dash+xml') ||
      lowerFinalPath.endsWith('.mpd');

    if (!response.ok && response.status !== 206) {
      await response.body?.cancel();
      res.status(response.status).json({ error: `فشل جلب البث (HTTP ${response.status})` });
      return;
    }

    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Cache-Control', 'no-store');

    if (isHlsPlaylist) {
      const playlistText = await response.text();
      if (playlistText.trimStart().startsWith('#EXTM3U')) {
        const rewritten = rewriteHlsPlaylist(playlistText, finalUrl, session);
        res.status(200);
        res.setHeader('Content-Type', 'application/vnd.apple.mpegurl; charset=utf-8');
        res.send(rewritten);
        return;
      }
      // Upstream returned non-m3u8 payload (likely error page)
      res.status(502).json({ error: 'استجابة قائمة البث غير صالحة.' });
      return;
    }

    if (isDashManifest) {
      const mpdText = await response.text();
      if (mpdText.includes('<MPD')) {
        const rewrittenMpd = rewriteDashManifest(mpdText, finalUrl, session);
        res.status(200);
        res.setHeader('Content-Type', 'application/dash+xml; charset=utf-8');
        res.send(rewrittenMpd);
        return;
      }
      res.status(502).json({ error: 'استجابة ملف DASH غير صالحة.' });
      return;
    }

    res.status(response.status);
    res.setHeader('Content-Type', contentType);
    const acceptRanges = response.headers.get('accept-ranges');
    const contentRange = response.headers.get('content-range');
    const contentLength = response.headers.get('content-length');
    if (acceptRanges) res.setHeader('Accept-Ranges', acceptRanges);
    if (contentRange) res.setHeader('Content-Range', contentRange);
    if (contentLength) res.setHeader('Content-Length', contentLength);

    if (!response.body) {
      res.end();
      return;
    }

    const reader = response.body.getReader();
    let clientClosed = false;
    const onClientAbort = () => {
      clientClosed = true;
      reader.cancel().catch(() => {});
    };
    res.once('close', onClientAbort);
    res.once('error', onClientAbort);

    while (!clientClosed) {
      const { done, value } = await reader.read();
      if (done || clientClosed) break;
      if (value) {
        const canContinue = res.write(Buffer.from(value));
        if (!canContinue && !clientClosed) {
          await new Promise<void>((resolve) => {
            const cleanup = () => {
              res.off('drain', onFinish);
              res.off('close', onFinish);
              res.off('error', onFinish);
            };
            const onFinish = () => {
              cleanup();
              resolve();
            };
            res.once('drain', onFinish);
            res.once('close', onFinish);
            res.once('error', onFinish);
          });
        }
      }
    }
    res.off('close', onClientAbort);
    res.off('error', onClientAbort);
    if (!res.writableEnded) {
      res.end();
    }
  } catch (err) {
    if (!res.headersSent) {
      res.status(502).json({
        error: err instanceof Error ? err.message : 'تعذر تمرير البث.',
      });
    } else {
      res.end();
    }
  }
});

async function startServer() {
  const isBundledServer = path.basename(__filename) === 'server.mjs';
  const isProd = process.env.NODE_ENV === 'production' || isBundledServer;

  if (!isProd) {
    const { createServer: createViteServer } = await import('vite');
    const vite = await createViteServer({
      server: { middlewareMode: true },
      appType: 'spa',
    });
    app.use(vite.middlewares);
  } else {
    const candidates = [
      path.join(__dirname, 'dist'),
      path.resolve(__dirname, '..', 'dist'),
      path.resolve(process.cwd(), 'dist'),
    ];
    const distDir = candidates.find((p) => fs.existsSync(path.join(p, 'index.html')));
    if (!distDir) {
      throw new Error(
        `Production build missing (dist/index.html not found in: ${candidates.join(', ')}). Run "npm run build" first.`,
      );
    }

    app.use(express.static(distDir, { maxAge: '1d' }));
    app.use((req: Request, res: Response, next) => {
      if (req.path.startsWith('/api/')) {
        res.status(404).json({ error: 'Not Found' });
        return;
      }
      if (req.method !== 'GET' && req.method !== 'HEAD') {
        next();
        return;
      }
      res.sendFile(path.join(distDir, 'index.html'), (err) => {
        if (err && !res.headersSent) {
          res.status(500).json({ error: 'تعذر تحميل الصفحة الرئيسية.' });
        }
      });
    });
  }

  const parsedPort = Number(process.env.PORT);
  const port =
    Number.isInteger(parsedPort) && parsedPort > 0 && parsedPort <= 65535
      ? parsedPort
      : 13060;

  const server = app.listen(port, '0.0.0.0', () => {
    console.log(
      `SONIX WEB server listening on http://0.0.0.0:${port} (${isProd ? 'production' : 'development'})`,
    );
  });

  server.on('error', (err) => {
    console.error('SONIX WEB HTTP server error:', err);
    process.exit(1);
  });

  const shutdown = (signal: string) => {
    console.log(`Received ${signal}, shutting down SONIX WEB server...`);
    server.close(() => {
      process.exit(0);
    });
    setTimeout(() => process.exit(0), 3000).unref();
  };

  process.once('SIGTERM', () => shutdown('SIGTERM'));
  process.once('SIGINT', () => shutdown('SIGINT'));
}

startServer().catch((err) => {
  console.error('Failed to start SONIX WEB server:', err);
  process.exit(1);
});
