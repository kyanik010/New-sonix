import crypto from 'node:crypto';
import { assertSafeUrl } from './networkSecurity.ts';
import { isSameTrustedOrigin, normalizeHeaders } from './headerPolicy.ts';

export interface StreamProxySession {
  token: string;
  originUrl: string;
  headers: Record<string, string>;
  createdAt: number;
  lastAccessAt: number;
  allowedUrls: Set<string>;
}

const MAX_SESSIONS = 150;
const SESSION_TTL_MS = 2 * 60 * 60 * 1000; // 2 hours
const sessions = new Map<string, StreamProxySession>();

function pruneExpiredSessions(now = Date.now()): void {
  for (const [token, session] of sessions.entries()) {
    if (now - session.lastAccessAt > SESSION_TTL_MS) {
      sessions.delete(token);
    }
  }
  if (sessions.size > MAX_SESSIONS) {
    const ordered = Array.from(sessions.values()).sort((a, b) => a.lastAccessAt - b.lastAccessAt);
    const excess = sessions.size - MAX_SESSIONS;
    for (let i = 0; i < excess; i++) {
      sessions.delete(ordered[i].token);
    }
  }
}

export async function createStreamProxySession(
  rawUrl: string,
  rawHeaders?: Record<string, string>,
): Promise<StreamProxySession> {
  await assertSafeUrl(rawUrl);
  pruneExpiredSessions();

  const cleanUrl = rawUrl.trim();
  const normalizedHeaders = normalizeHeaders(rawHeaders);

  // Reuse active identical session if available
  const now = Date.now();
  for (const existing of sessions.values()) {
    if (
      existing.originUrl === cleanUrl &&
      JSON.stringify(existing.headers) === JSON.stringify(normalizedHeaders) &&
      now - existing.lastAccessAt < 10 * 60 * 1000
    ) {
      existing.lastAccessAt = now;
      return existing;
    }
  }

  const token = crypto.randomBytes(18).toString('base64url');
  const session: StreamProxySession = {
    token,
    originUrl: cleanUrl,
    headers: normalizedHeaders,
    createdAt: now,
    lastAccessAt: now,
    allowedUrls: new Set([cleanUrl]),
  };
  sessions.set(token, session);
  return session;
}

export function getStreamProxySession(token: string): StreamProxySession | null {
  if (!token) return null;
  const session = sessions.get(token);
  if (!session) return null;
  const now = Date.now();
  if (now - session.lastAccessAt > SESSION_TTL_MS) {
    sessions.delete(token);
    return null;
  }
  session.lastAccessAt = now;
  return session;
}

export async function assertTargetAllowedForSession(
  session: StreamProxySession,
  targetUrl: string,
): Promise<string> {
  const clean = targetUrl.trim();
  await assertSafeUrl(clean);
  if (session.allowedUrls.has(clean)) {
    return clean;
  }
  // Allow same trusted origin / CDN subdomains of the registered stream origin
  if (isSameTrustedOrigin(session.originUrl, clean)) {
    if (session.allowedUrls.size < 1000) {
      session.allowedUrls.add(clean);
    }
    return clean;
  }
  throw new Error('الرابط المطلوب غير مصرح به ضمن جلسة البث الحالية');
}

function addAllowedUrl(session: StreamProxySession, resolvedUrl: string): void {
  if (session.allowedUrls.size < 1500) {
    session.allowedUrls.add(resolvedUrl);
  }
}

function resolveMaybeRelative(baseUrl: string, ref: string): string {
  try {
    return new URL(ref, baseUrl).toString();
  } catch {
    return ref;
  }
}

function toProxyUrl(token: string, absoluteTargetUrl: string): string {
  return `/api/stream/proxy?t=${encodeURIComponent(token)}&u=${encodeURIComponent(absoluteTargetUrl)}`;
}

export function rewriteHlsPlaylist(
  playlistText: string,
  baseUrl: string,
  session: StreamProxySession,
): string {
  const lines = playlistText.split(/\r?\n/);
  const out: string[] = [];

  for (const rawLine of lines) {
    const trimmed = rawLine.trim();
    if (!trimmed) {
      out.push(rawLine);
      continue;
    }

    if (trimmed.startsWith('#')) {
      // Rewrite URI="..." inside #EXT-X-KEY, #EXT-X-MAP, #EXT-X-MEDIA, #EXT-X-I-FRAME-STREAM-INF
      const rewrittenTag = rawLine.replace(/URI="([^"]+)"/gi, (_match, rawUri: string) => {
        if (!rawUri || rawUri.startsWith('data:')) {
          return `URI="${rawUri}"`;
        }
        const abs = resolveMaybeRelative(baseUrl, rawUri);
        addAllowedUrl(session, abs);
        return `URI="${toProxyUrl(session.token, abs)}"`;
      });
      out.push(rewrittenTag);
      continue;
    }

    // Media segment or variant playlist URI line
    const abs = resolveMaybeRelative(baseUrl, trimmed);
    addAllowedUrl(session, abs);
    out.push(toProxyUrl(session.token, abs));
  }

  return out.join('\n');
}

export function rewriteDashManifest(
  mpdText: string,
  baseUrl: string,
  session: StreamProxySession,
): string {
  const baseDir = (() => {
    try {
      return new URL('.', baseUrl).toString();
    } catch {
      return baseUrl;
    }
  })();

  let hasBaseUrl = /<BaseURL[^>]*>/i.test(mpdText);
  let updated = mpdText.replace(/<BaseURL([^>]*)>([^<]+)<\/BaseURL>/gi, (_m, attrs: string, rawUri: string) => {
    const abs = resolveMaybeRelative(baseUrl, rawUri.trim());
    addAllowedUrl(session, abs);
    return `<BaseURL${attrs}>${abs}</BaseURL>`;
  });

  if (!hasBaseUrl) {
    addAllowedUrl(session, baseDir);
    updated = updated.replace(/(<MPD\b[^>]*>)/i, `$1\n  <BaseURL>${baseDir}</BaseURL>`);
  }

  return updated;
}
