import { assertSafeUrl } from './networkSecurity.ts';

const MAX_REDIRECTS = 6;

const CANONICAL_NAMES: Record<string, string> = {
  'user-agent': 'User-Agent',
  referer: 'Referer',
  referrer: 'Referer',
  origin: 'Origin',
  authorization: 'Authorization',
  cookie: 'Cookie',
  accept: 'Accept',
  'accept-language': 'Accept-Language',
  range: 'Range',
  'x-forwarded-for': 'X-Forwarded-For',
  'x-real-ip': 'X-Real-IP',
};

const SENSITIVE_HEADERS = new Set(['authorization', 'cookie']);
const BLOCKED_HEADERS = new Set(['host', 'content-length', 'connection', 'transfer-encoding']);

const TWO_LABEL_PUBLIC_SUFFIXES = new Set([
  'co.uk', 'org.uk', 'ac.uk', 'gov.uk',
  'com.au', 'net.au', 'org.au',
  'com.br', 'com.mx', 'com.ar', 'com.tr',
  'co.jp', 'ne.jp', 'or.jp',
  'co.kr', 'com.cn', 'net.cn', 'org.cn',
  'com.eg', 'com.sa', 'com.ae',
]);

export const DEFAULT_MEDIA_USER_AGENT =
  'ExoPlayerLib/2.19.1 (Linux; Android 13) AndroidXMedia3/1.5.0';

function containsControlOrSeparator(value: string, forbidColon: boolean): boolean {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code === 13 || code === 10 || code === 0) return true;
    if (forbidColon && value[i] === ':') return true;
  }
  return false;
}

export function normalizeHeaders(raw: Record<string, string> | undefined | null): Record<string, string> {
  if (!raw) return {};
  const out: Record<string, string> = {};
  const keyByLower = new Map<string, string>();
  for (const [rawKey, rawVal] of Object.entries(raw)) {
    const key = rawKey.trim();
    if (!key || containsControlOrSeparator(key, true)) continue;
    const lower = key.toLowerCase();
    if (BLOCKED_HEADERS.has(lower)) continue;
    const value = String(rawVal ?? '').trim();
    if (!value || value.toLowerCase() === 'null' || value.toLowerCase() === 'undefined') continue;
    if (containsControlOrSeparator(value, false)) continue;

    const canonical = CANONICAL_NAMES[lower] ?? key;
    const prevKey = keyByLower.get(lower);
    if (prevKey && prevKey !== canonical) {
      delete out[prevKey];
    }
    keyByLower.set(lower, canonical);
    out[canonical] = value;
  }
  return out;
}

function defaultPort(protocol: string): string {
  return protocol === 'https:' ? '443' : '80';
}

function effectivePort(url: URL): string {
  return url.port || defaultPort(url.protocol);
}

function isIpOrLocalhost(host: string): boolean {
  if (host === 'localhost' || host.endsWith('.localhost')) return true;
  if (host.includes(':')) return true;
  const parts = host.split('.');
  return parts.length === 4 && parts.every((p) => /^\d+$/.test(p) && Number(p) <= 255);
}

function registrableDomain(host: string): string | null {
  const parts = host.split('.').filter(Boolean);
  if (parts.length < 2) return null;
  const lastTwo = `${parts[parts.length - 2]}.${parts[parts.length - 1]}`;
  if (parts.length >= 3 && TWO_LABEL_PUBLIC_SUFFIXES.has(lastTwo)) {
    return `${parts[parts.length - 3]}.${lastTwo}`;
  }
  return lastTwo;
}

export function isSameTrustedOrigin(originUrl: string, targetUrl: string): boolean {
  try {
    const origin = new URL(originUrl);
    const target = new URL(targetUrl);
    if (origin.protocol === 'https:' && target.protocol !== 'https:') return false;

    const originHost = origin.hostname.toLowerCase();
    const targetHost = target.hostname.toLowerCase();

    if (isIpOrLocalhost(originHost) || isIpOrLocalhost(targetHost)) {
      return (
        originHost === targetHost &&
        effectivePort(origin) === effectivePort(target) &&
        origin.protocol === target.protocol
      );
    }

    if (originHost === targetHost && effectivePort(origin) === effectivePort(target)) {
      return true;
    }

    const originSite = registrableDomain(originHost);
    const targetSite = registrableDomain(targetHost);
    if (!originSite || !targetSite) return false;
    return (
      originSite === targetSite &&
      (effectivePort(origin) === effectivePort(target) ||
        (origin.protocol === 'https:' && target.protocol === 'https:'))
    );
  } catch {
    return false;
  }
}

export function filterHeadersForTargetUrl(
  headers: Record<string, string>,
  originUrl: string,
  targetUrl: string,
): Record<string, string> {
  const normalized = normalizeHeaders(headers);
  if (Object.keys(normalized).length === 0) return {};
  if (!originUrl || !targetUrl) return normalized;
  if (isSameTrustedOrigin(originUrl, targetUrl)) return normalized;

  const filtered: Record<string, string> = {};
  for (const [k, v] of Object.entries(normalized)) {
    if (!SENSITIVE_HEADERS.has(k.toLowerCase())) {
      filtered[k] = v;
    }
  }
  return filtered;
}

function mergeCookieHeader(existing: string | undefined, newPairs: Map<string, string>): string | undefined {
  if (newPairs.size === 0) return existing;
  const map = new Map<string, string>();
  if (existing) {
    for (const pair of existing.split(';')) {
      const idx = pair.indexOf('=');
      if (idx > 0) {
        const k = pair.slice(0, idx).trim();
        const v = pair.slice(idx + 1).trim();
        if (k) map.set(k, v);
      }
    }
  }
  for (const [k, v] of newPairs.entries()) {
    map.set(k, v);
  }
  if (map.size === 0) return undefined;
  return Array.from(map.entries())
    .map(([k, v]) => `${k}=${v}`)
    .join('; ');
}

export interface SafeFetchResult {
  response: Response;
  finalUrl: string;
  ttfbMs: number;
}

export async function safeFetchWithRedirects(
  targetUrl: string,
  options: {
    originUrl?: string;
    headers?: Record<string, string>;
    timeoutMs?: number;
    method?: string;
    body?: string;
    acceptHeader?: string;
  } = {},
): Promise<SafeFetchResult> {
  const originUrl = options.originUrl || targetUrl;
  const baseHeaders = normalizeHeaders(options.headers);
  const timeoutMs = options.timeoutMs ?? 12000;
  const redirectCookies = new Map<string, string>();

  let currentUrl = targetUrl;
  let method = options.method ?? 'GET';
  let body = options.body;
  const startedAt = Date.now();

  for (let hop = 0; hop <= MAX_REDIRECTS; hop++) {
    await assertSafeUrl(currentUrl);
    const sameOrigin = isSameTrustedOrigin(originUrl, currentUrl);
    const scopedHeaders = filterHeadersForTargetUrl(baseHeaders, originUrl, currentUrl);

    if (!Object.keys(scopedHeaders).some((k) => k.toLowerCase() === 'user-agent')) {
      scopedHeaders['User-Agent'] = DEFAULT_MEDIA_USER_AGENT;
    }
    if (options.acceptHeader && !Object.keys(scopedHeaders).some((k) => k.toLowerCase() === 'accept')) {
      scopedHeaders['Accept'] = options.acceptHeader;
    }
    if (sameOrigin && redirectCookies.size > 0) {
      const merged = mergeCookieHeader(scopedHeaders['Cookie'], redirectCookies);
      if (merged) scopedHeaders['Cookie'] = merged;
    }

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    let response: Response;
    try {
      response = await fetch(currentUrl, {
        method,
        headers: scopedHeaders,
        body: method === 'GET' || method === 'HEAD' ? undefined : body,
        redirect: 'manual',
        signal: controller.signal,
      });
    } finally {
      clearTimeout(timer);
    }

    const isRedirect = [301, 302, 303, 307, 308].includes(response.status);
    if (!isRedirect) {
      return {
        response,
        finalUrl: currentUrl,
        ttfbMs: Math.max(0, Date.now() - startedAt),
      };
    }

    const location = response.headers.get('location')?.trim();
    // Consume/cancel body before following redirect
    try {
      await response.body?.cancel();
    } catch {
      // ignore
    }
    if (!location) {
      return {
        response,
        finalUrl: currentUrl,
        ttfbMs: Math.max(0, Date.now() - startedAt),
      };
    }

    const resolvedNext = new URL(location, currentUrl).toString();
    await assertSafeUrl(resolvedNext);

    if (isSameTrustedOrigin(originUrl, resolvedNext)) {
      const setCookieRaw = response.headers.get('set-cookie');
      if (setCookieRaw) {
        for (const chunk of setCookieRaw.split(/,(?=[^ ;]+=)/)) {
          const firstPair = chunk.split(';')[0]?.trim();
          const eq = firstPair?.indexOf('=') ?? -1;
          if (firstPair && eq > 0) {
            redirectCookies.set(firstPair.slice(0, eq).trim(), firstPair.slice(eq + 1).trim());
          }
        }
      }
    }

    if (response.status === 303 || ((response.status === 301 || response.status === 302) && method !== 'GET' && method !== 'HEAD')) {
      method = 'GET';
      body = undefined;
    }
    currentUrl = resolvedNext;
  }

  throw new Error('تم تجاوز الحد الأقصى لعمليات إعادة التوجيه');
}
