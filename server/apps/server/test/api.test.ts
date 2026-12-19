import assert from 'node:assert/strict';
import { request as httpRequest } from 'node:http';
import { after, before, test } from 'node:test';
import type { INestApplication } from '@nestjs/common';
import { TrackSource } from 'livekit-server-sdk';
import { createApp } from '../src/app.js';
import { readConfig, type Config } from '../src/config.js';
import type { MediaServer } from '../src/sessions.js';

const config: Config = {
  origin: 'http://localhost:5173', adminPassword: 'a-test-admin-password', clientAccessCode: 'a-test-client-code',
  livekitKey: 'testkey', livekitSecret: 'testsecret', livekitInternalUrl: 'http://127.0.0.1:7880',
  livekitPublicUrl: 'ws://localhost:7880', maxSessions: 10, trustProxy: false,
};
type FakeRoom = { name: string; participants: { identity: string; tracks: { source: TrackSource; muted: boolean }[] }[] };
const rooms = new Map<string, FakeRoom>();
let offline = false;
let failDelete = false;
const media = {
  async listRooms(names?: string[]) {
    if (offline) throw new Error('offline');
    return [...rooms.values()].filter((room) => !names || names.includes(room.name));
  },
  async createRoom(options: { name: string }) {
    const room = { name: options.name, participants: [] };
    rooms.set(room.name, room); return room;
  },
  async deleteRoom(name: string) {
    if (failDelete) throw new Error('offline');
    rooms.delete(name);
  },
  async listParticipants(name: string) { return rooms.get(name)?.participants ?? []; },
} as unknown as MediaServer;
let app: INestApplication;
let base: string;
let cookie: string;

async function request(path: string, method = 'GET', body?: unknown, headers: Record<string, string> = {}) {
  return fetch(`${base}/api${path}`, { method,
    headers: { Origin: config.origin, 'Content-Type': 'application/json', ...headers },
    body: body === undefined ? undefined : JSON.stringify(body) });
}
const decode = (token: string) => JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString());
async function createSession() {
  const response = await request('/sessions', 'POST', { name: 'Клиент', accessCode: config.clientAccessCode });
  assert.equal(response.status, 201);
  return response.json() as Promise<{ id: string; token: string; controlToken: string; url: string }>;
}

before(async () => {
  rooms.set('screensvc-orphan', { name: 'screensvc-orphan', participants: [] });
  rooms.set('unrelated', { name: 'unrelated', participants: [] });
  app = await createApp(config, media);
  await app.listen(0, '127.0.0.1');
  base = await app.getUrl();
});
after(async () => { await app?.close(); });

test('startup removes orphaned service rooms but preserves unrelated rooms', () => {
  assert.equal(rooms.has('screensvc-orphan'), false);
  assert.equal(rooms.has('unrelated'), true);
});

test('admin endpoints require authentication, and cross-origin writes are rejected', async () => {
  assert.equal((await request('/admin/sessions')).status, 401);
  assert.equal((await request('/admin/login', 'POST', { password: config.adminPassword },
    { Origin: 'https://attacker.example' })).status, 403);
  assert.equal((await request('/admin/login', 'POST', { password: 'wrong' })).status, 401);
});

test('login uses an HttpOnly SameSite cookie and does not return credentials', async () => {
  const response = await request('/admin/login', 'POST', { password: config.adminPassword });
  assert.equal(response.status, 201);
  const setCookie = response.headers.get('set-cookie')!;
  assert.match(setCookie, /HttpOnly/);
  assert.match(setCookie, /SameSite=Strict/);
  assert.match(setCookie, /Path=\/api\/admin/);
  cookie = setCookie.split(';')[0];
  assert.deepEqual(await response.json(), { ok: true });
});

test('login accepts an omitted or redacted Origin only with independent same-origin checks', async () => {
  const headers = { Host: new URL(config.origin).host, 'Content-Type': 'application/json',
    'X-Screen-Request': '1', 'Sec-Fetch-Site': 'same-origin' };
  const login = (extra: Record<string, string>) => new Promise<number | undefined>((resolve, reject) => {
    const req = httpRequest(base + '/api/admin/login', { method: 'POST', headers: { ...headers, ...extra } },
      res => { res.resume(); resolve(res.statusCode); });
    req.on('error', reject);
    req.end(JSON.stringify({ password: config.adminPassword }));
  });
  assert.equal(await login({}), 201);
  assert.equal(await login({ Origin: 'null' }), 201);
  for (const extra of [
    { Origin: 'https://other.example' }, { Host: 'other.example' },
    { 'Sec-Fetch-Site': 'cross-site' }, { 'X-Screen-Request': '' },
  ] as Record<string, string>[]) {
    assert.equal(await login(extra), 403);
  }
});

test('clients need the access code and a valid display name', async () => {
  assert.equal((await request('/sessions', 'POST', { name: 'Клиент', accessCode: 'wrong' })).status, 401);
  assert.equal((await request('/sessions', 'POST', { name: ' ', accessCode: config.clientAccessCode })).status, 400);
});

test('publisher token only permits a screen track in its own room', async () => {
  const session = await createSession();
  const claims = decode(session.token);
  assert.equal(claims.video.room, `screensvc-${session.id}`);
  assert.equal(claims.video.canSubscribe, false);
  assert.equal(claims.video.canPublishData, false);
  assert.deepEqual(claims.video.canPublishSources, ['screen_share']);
  assert.equal(claims.video.canPublish, true);
  assert.ok(claims.exp - claims.nbf <= 120);
  const response = await request('/admin/sessions', 'GET', undefined, { Cookie: cookie });
  const [entry] = await response.json();
  assert.equal(entry.status, 'waiting');
  assert.equal(entry.controlToken, undefined);
  assert.equal(entry.token, undefined);
  await request(`/sessions/${session.id}`, 'DELETE', undefined,
    { Authorization: `Bearer ${session.controlToken}` });
});

test('admin tokens cannot publish, and status follows actual screen tracks', async () => {
  const session = await createSession();
  const publisher = decode(session.token).sub;
  rooms.get(`screensvc-${session.id}`)!.participants.push({ identity: publisher,
    tracks: [{ source: TrackSource.SCREEN_SHARE, muted: false }] });
  const response = await request(`/admin/sessions/${session.id}/token`, 'POST', {}, { Cookie: cookie });
  const credentials = await response.json();
  const claims = decode(credentials.token);
  assert.equal(claims.video.canPublish, false);
  assert.equal(claims.video.canPublishData, false);
  assert.equal(claims.video.canSubscribe, true);
  const listing = await request('/admin/sessions', 'GET', undefined, { Cookie: cookie });
  assert.equal((await listing.json())[0].status, 'sharing');
  assert.equal((await request(`/sessions/${session.id}`, 'DELETE', undefined,
    { Authorization: 'Bearer invalid' })).status, 401);
  assert.equal((await request(`/admin/sessions/${session.id}`, 'DELETE', undefined, { Cookie: cookie })).status, 200);
  assert.equal(rooms.has(`screensvc-${session.id}`), false);
});

test('a failed room shutdown retains the session for retry', async () => {
  const session = await createSession();
  failDelete = true;
  assert.equal((await request(`/admin/sessions/${session.id}`, 'DELETE', undefined, { Cookie: cookie })).status, 503);
  failDelete = false;
  assert.equal((await request(`/admin/sessions/${session.id}`, 'DELETE', undefined, { Cookie: cookie })).status, 200);
});

test('disconnected sessions are removed after the grace period', async (t) => {
  const session = await createSession();
  const now = Date.now();
  const clock = t.mock.method(Date, 'now', () => now + 121_000);
  try {
    const response = await request('/admin/sessions', 'GET', undefined, { Cookie: cookie });
    assert.deepEqual(await response.json(), []);
    assert.equal(rooms.has(`screensvc-${session.id}`), false);
  } finally { clock.mock.restore(); }
});

test('only an opted-in control publisher can send acknowledgements', async () => {
  for (const [mode, controlFeedback, enabled] of [
    ['view', 1, false], ['control', '1', false], ['control', 1, true],
  ] as const) {
    const res = await request('/sessions', 'POST', { name: 'Android', accessCode: config.clientAccessCode, mode, controlFeedback });
    assert.equal(res.status, 201);
    const session = await res.json();
    const grant = decode(session.token).video;
    assert.equal(grant.canPublishData, enabled);
    assert.equal(grant.canSubscribe, false);
    assert.deepEqual(grant.canPublishSources, ['screen_share']);
    assert.equal(session.controlFeedback, enabled ? 1 : undefined);
    const viewer = await request(`/admin/sessions/${session.id}/token`, 'POST', {}, { Cookie: cookie });
    assert.equal(decode((await viewer.json()).token).video.canPublishData, false);
    if (mode === 'control') {
      const operator = await request(`/admin/sessions/${session.id}/controller-token`, 'POST', {}, { Cookie: cookie });
      assert.equal((await operator.json()).controlFeedback, enabled ? 1 : undefined);
    }
    await request(`/sessions/${session.id}`, 'DELETE', undefined, { Authorization: `Bearer ${session.controlToken}` });
  }
});

test('only an authenticated administrator can claim one control identity per opted-in room', async () => {
  const ordinary = await createSession();
  const controllerEndpoint = (id: string) => `/admin/sessions/${id}/controller-token`;
  assert.equal((await request(controllerEndpoint(ordinary.id), 'POST', {}, { Cookie: cookie })).status, 409);
  await request(`/admin/sessions/${ordinary.id}`, 'DELETE', undefined, { Cookie: cookie });
  const control = await request('/sessions', 'POST', { name: 'Android', accessCode: config.clientAccessCode, mode: 'control' });
  assert.equal(control.status, 201);
  const { id, controllerIdentity, token, controlToken } = await control.json();
  assert.equal(typeof controllerIdentity, 'string');
  assert.equal(decode(token).video.canPublishData, false);
  assert.equal((await request(controllerEndpoint(id), 'POST', {})).status, 401);
  assert.equal((await request(controllerEndpoint(id), 'POST', {}, { Cookie: cookie, Origin: 'https://other.example' })).status, 403);
  const viewing = await request(`/admin/sessions/${id}/token`, 'POST', {}, { Cookie: cookie });
  assert.equal(decode((await viewing.json()).token).video.canPublishData, false);
  const claimsResponses = await Promise.all([
    request(controllerEndpoint(id), 'POST', {}, { Cookie: cookie }),
    request(controllerEndpoint(id), 'POST', {}, { Cookie: cookie }),
  ]);
  assert.deepEqual(claimsResponses.map(res => res.status).sort(), [201, 409]);
  const { token: operatorToken, publisherIdentity } = await claimsResponses.find(res => res.status === 201)!.json();
  const claims = decode(operatorToken);
  assert.equal(claims.sub, controllerIdentity);
  assert.equal(publisherIdentity, decode(token).sub);
  assert.equal(claims.video.room, `screensvc-${id}`);
  assert.equal(claims.video.canPublishData, true);
  assert.equal(claims.video.canSubscribe, true);
  assert.equal(claims.video.canPublish, false);
  assert.ok(claims.exp - claims.nbf <= 45);
  await request(`/sessions/${id}`, 'DELETE', undefined, { Authorization: `Bearer ${controlToken}` });
  assert.equal((await request(controllerEndpoint(id), 'POST', {}, { Cookie: cookie })).status, 404);
});

test('expired control sessions cannot issue a token and are cleaned up', async (t) => {
  const response = await request('/sessions', 'POST', { name: 'Android', accessCode: config.clientAccessCode, mode: 'control' });
  const { id } = await response.json();
  const now = Date.now();
  const clock = t.mock.method(Date, 'now', () => now + 15 * 60_000 + 1);
  try {
    assert.equal((await request(`/admin/sessions/${id}/controller-token`, 'POST', {}, { Cookie: cookie })).status, 404);
    await request('/admin/sessions', 'GET', undefined, { Cookie: cookie });
    assert.equal(rooms.has(`screensvc-${id}`), false);
  } finally { clock.mock.restore(); }
});

test('health reports a media server outage even with no sessions', async () => {
  offline = true;
  assert.equal((await request('/health')).status, 503);
  offline = false;
  assert.equal((await request('/health')).status, 200);
});

test('logout invalidates the administrator cookie and disconnects the claimed control room', async () => {
  const response = await request('/sessions', 'POST', { name: 'Android', accessCode: config.clientAccessCode, mode: 'control' });
  const { id } = await response.json();
  assert.equal((await request(`/admin/sessions/${id}/controller-token`, 'POST', {}, { Cookie: cookie })).status, 201);
  assert.equal((await request('/admin/logout', 'POST', {}, { Cookie: cookie })).status, 201);
  assert.equal(rooms.has(`screensvc-${id}`), false);
  assert.equal((await request('/admin/sessions', 'GET', undefined, { Cookie: cookie })).status, 401);
});

test('authentication attempts are rate limited', async () => {
  let response: Response;
  for (let attempt = 0; attempt < 11; attempt++) {
    response = await request('/admin/login', 'POST', { password: 'wrong' });
  }
  assert.equal(response!.status, 429);
});

test('configuration rejects insecure media URLs and short secrets', () => {
  const env = { APP_ORIGIN: 'https://screen.example.com', ADMIN_PASSWORD: config.adminPassword,
    CLIENT_ACCESS_CODE: config.clientAccessCode, LIVEKIT_API_KEY: config.livekitKey,
    LIVEKIT_API_SECRET: config.livekitSecret, LIVEKIT_INTERNAL_URL: config.livekitInternalUrl,
    LIVEKIT_PUBLIC_URL: config.livekitPublicUrl };
  assert.throws(() => readConfig(env), /requires LIVEKIT_PUBLIC_URL/);
  assert.throws(() => readConfig({ ...env, LIVEKIT_PUBLIC_URL: 'wss://rtc.example.com', ADMIN_PASSWORD: 'short' }), /16 characters/);
  assert.throws(() => readConfig({ ...env, LIVEKIT_PUBLIC_URL: 'wss://rtc.example.com', NODE_ENV: 'production' }), /Production requires/);
});
