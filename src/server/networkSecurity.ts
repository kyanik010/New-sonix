import dns from 'node:dns/promises';
import net from 'node:net';

const BLOCKED_HOSTNAMES = new Set([
  'localhost',
  'metadata.google.internal',
  'instance-data',
  '169.254.169.254',
  '169.254.170.2',
  '100.100.100.200',
  '168.63.129.16',
  'fd00:ec2::254',
]);

export function isBlockedIp(ip: string): boolean {
  const clean = ip.replace(/^\[|\]$/g, '').split('%')[0].toLowerCase();
  if (clean.startsWith('::ffff:')) {
    return isBlockedIp(clean.slice(7));
  }
  const version = net.isIP(clean);
  if (version === 4) {
    const parts = clean.split('.').map(Number);
    if (parts.length !== 4 || parts.some((n) => Number.isNaN(n) || n < 0 || n > 255)) {
      return true;
    }
    const [b0, b1, b2, b3] = parts;
    if (b0 === 0) return true; // 0.0.0.0/8
    if (b0 === 10) return true; // RFC1918
    if (b0 === 127) return true; // Loopback
    if (b0 === 169 && b1 === 254) return true; // Link-local / cloud metadata
    if (b0 === 172 && b1 >= 16 && b1 <= 31) return true; // RFC1918
    if (b0 === 192 && b1 === 168) return true; // RFC1918
    if (b0 === 100 && b1 >= 64 && b1 <= 127) return true; // CGNAT / Alibaba metadata
    if (b0 === 168 && b1 === 63 && b2 === 129 && b3 === 16) return true; // Azure wireserver
    if (b0 >= 224) return true; // Multicast & broadcast
    return false;
  }
  if (version === 6) {
    if (clean === '::' || clean === '::1' || clean === '0:0:0:0:0:0:0:1') return true;
    if (clean.startsWith('fe80:') || clean.startsWith('fc') || clean.startsWith('fd')) return true;
    if (clean.startsWith('ff')) return true; // Multicast
    return false;
  }
  return false;
}

export async function assertSafeUrl(rawUrl: string): Promise<URL> {
  if (!rawUrl || !rawUrl.trim()) {
    throw new Error('الرابط فارغ');
  }
  let parsed: URL;
  try {
    parsed = new URL(rawUrl.trim());
  } catch {
    throw new Error('عنوان الرابط غير صالح');
  }

  const scheme = parsed.protocol.toLowerCase();
  if (scheme !== 'http:' && scheme !== 'https:') {
    throw new Error('بروتوكول الرابط غير مسموح (يجب أن يكون http أو https)');
  }

  const host = parsed.hostname.replace(/^\[|\]$/g, '').toLowerCase();
  if (!host) {
    throw new Error('عنوان المضيف في الرابط فارغ');
  }

  for (const blocked of BLOCKED_HOSTNAMES) {
    if (host === blocked || host.endsWith(`.${blocked}`)) {
      throw new Error(`تم رفض الاتصال بعنوان محلي أو محظور: ${host}`);
    }
  }

  if (net.isIP(host) && isBlockedIp(host)) {
    throw new Error(`تم حظر الاتصال بالعنوان: ${host}`);
  }

  try {
    const records = await dns.lookup(host, { all: true });
    if (!records.length) {
      throw new Error('تعذّر تحديد عنوان الخادم');
    }
    for (const rec of records) {
      if (isBlockedIp(rec.address)) {
        throw new Error(`تم حظر الاتصال بالعنوان: ${rec.address}`);
      }
    }
  } catch (err) {
    if (err instanceof Error && err.message.startsWith('تم حظر')) {
      throw err;
    }
    // Allow hostname resolution failures to bubble cleanly during fetch if temporary
  }

  return parsed;
}
