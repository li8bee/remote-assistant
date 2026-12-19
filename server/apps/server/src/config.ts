export interface Config {
  origin: string;
  adminPassword: string;
  clientAccessCode: string;
  livekitKey: string;
  livekitSecret: string;
  livekitInternalUrl: string;
  livekitPublicUrl: string;
  maxSessions: number;
  trustProxy: boolean;
}

export const CONFIG = Symbol('config');

export function readConfig(env = process.env): Config {
  const required = (name: string) => {
    const value = env[name];
    if (!value) throw new Error(`Missing environment variable: ${name}`);
    return value;
  };
  const origin = new URL(required('APP_ORIGIN'));
  if (!['http:', 'https:'].includes(origin.protocol) || origin.origin !== env.APP_ORIGIN) {
    throw new Error('APP_ORIGIN must be an HTTP(S) origin without a trailing slash');
  }
  const adminPassword = required('ADMIN_PASSWORD');
  const clientAccessCode = required('CLIENT_ACCESS_CODE');
  if (adminPassword.length < 16 || clientAccessCode.length < 12) {
    throw new Error('ADMIN_PASSWORD needs 16 characters, CLIENT_ACCESS_CODE needs 12');
  }
  const internal = new URL(required('LIVEKIT_INTERNAL_URL'));
  const external = new URL(required('LIVEKIT_PUBLIC_URL'));
  if (!['http:', 'https:'].includes(internal.protocol) || !['ws:', 'wss:'].includes(external.protocol)) {
    throw new Error('Invalid LiveKit URL protocol');
  }
  if (origin.protocol === 'https:' && external.protocol !== 'wss:') {
    throw new Error('An HTTPS site requires LIVEKIT_PUBLIC_URL=wss://...');
  }
  const livekitKey = required('LIVEKIT_API_KEY');
  const livekitSecret = required('LIVEKIT_API_SECRET');
  if (env.NODE_ENV === 'production' && (origin.protocol !== 'https:' || livekitKey === 'devkey'
    || livekitSecret.length < 32 || [adminPassword, clientAccessCode, livekitKey, livekitSecret]
      .some((value) => value.startsWith('replace-with-')))) {
    throw new Error('Production requires HTTPS and new secrets; run setup --production or complete .env');
  }
  const maxSessions = Number(env.MAX_SESSIONS ?? 30);
  if (!Number.isInteger(maxSessions) || maxSessions < 1 || maxSessions > 1000) {
    throw new Error('MAX_SESSIONS must be between 1 and 1000');
  }
  return {
    origin: origin.origin, adminPassword, clientAccessCode,
    livekitKey, livekitSecret,
    livekitInternalUrl: internal.toString(), livekitPublicUrl: external.toString(),
    maxSessions, trustProxy: env.TRUST_PROXY === '1',
  };
}
