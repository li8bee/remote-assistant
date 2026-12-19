import { expect, test } from '@playwright/test';
import { writeFile } from 'node:fs/promises';

test('client video reaches the admin; admin can terminate the stream', async ({ browser }) => {
  const clientContext = await browser.newContext();
  // Share Chromium's renderer on small development machines. API tests separately
  // verify that a client without an administrator cookie cannot view any screen.
  const adminContext = clientContext;
  // Only the OS picker is substituted. Frames still pass through a real LiveKit server and WebRTC.
  await clientContext.addInitScript(() => {
    if (!navigator.mediaDevices) return;
    const peers: RTCPeerConnection[] = [];
    Object.defineProperty(window, '__testPeers', { value: peers });
    window.RTCPeerConnection = new Proxy(window.RTCPeerConnection, {
      construct(target, args) { const peer = new target(...args); peers.push(peer); return peer; },
    });
    navigator.mediaDevices.getDisplayMedia = async () => {
      const canvas = document.createElement('canvas');
      canvas.width = 320; canvas.height = 180;
      document.body.appendChild(canvas);
      const context = canvas.getContext('2d')!;
      let counter = 0;
      const paint = () => {
        context.fillStyle = '#175cd3'; context.fillRect(0, 0, canvas.width, canvas.height);
        context.fillStyle = 'white'; context.font = '20px sans-serif';
        context.fillText(`Screen sharing test ${counter++}`, 15, 90);
      };
      paint();
      const timer = setInterval(paint, 500);
      const stream = canvas.captureStream(2);
      stream.getVideoTracks()[0].addEventListener('ended', () => clearInterval(timer));
      return stream;
    };
  });
  const client = await clientContext.newPage();
  const admin = await adminContext.newPage();
  const clientErrors: string[] = [];
  client.on('pageerror', (error) => clientErrors.push(error.message));
  admin.on('pageerror', (error) => clientErrors.push(error.message));
  try {
    await admin.goto('/admin');
    await admin.getByLabel('Пароль администратора').fill('e2e-admin-password');
    await admin.getByRole('button', { name: 'Войти', exact: true }).click();
    await expect(admin.getByText('Пока нет подключений')).toBeVisible();
    await client.goto('/');
    await client.screenshot({ path: test.info().outputPath('client.png'), fullPage: true });
    await client.getByLabel('Как вас зовут').fill('Тестовый клиент');
    await client.getByLabel('Код доступа').fill('e2e-client-code');
    await client.getByRole('button', { name: 'Поделиться экраном' }).click();
    await expect(client.getByRole('status')).toHaveText('Экран транслируется', { timeout: 60_000 });
    await expect(admin.getByRole('heading', { name: 'Тестовый клиент' })).toBeVisible({ timeout: 15_000 });
    const video = admin.getByLabel('Экран: Тестовый клиент');
    await expect.poll(() => video.evaluate((element) => (element as HTMLVideoElement).videoWidth),
      { timeout: 90_000 }).toBeGreaterThan(0);
    // Inspect an actual decoded frame, not just connection state or a mounted video element.
    const frame = await video.evaluate((element) => {
      const canvas = document.createElement('canvas'); canvas.width = 1; canvas.height = 1;
      const context = canvas.getContext('2d')!;
      context.drawImage(element as HTMLVideoElement, 0, 0, 1, 1);
      return [...context.getImageData(0, 0, 1, 1).data];
    });
    expect(frame[2]).toBeGreaterThan(120);
    expect(frame[0]).toBeLessThan(80);
    await admin.screenshot({ path: test.info().outputPath('admin.png'), fullPage: true });
    admin.once('dialog', (dialog) => { void dialog.accept(); });
    await admin.getByRole('button', { name: 'Завершить', exact: true }).click();
    await expect(admin.getByText('Пока нет подключений')).toBeVisible();
    await expect(client.getByRole('status')).toHaveText('Готов к подключению');
    expect(await client.locator('video').evaluate((element) => element.srcObject)).toBeNull();
    expect(clientErrors).toEqual([]);
  } finally {
    for (const [label, page] of [['publisher', client], ['viewer', admin]] as const) {
      const state = await page.evaluate(async () => {
        const peers = (window as unknown as { __testPeers?: RTCPeerConnection[] }).__testPeers ?? [];
        return Promise.all(peers.map(async (peer) => ({
          connection: peer.connectionState, ice: peer.iceConnectionState, gathering: peer.iceGatheringState,
          stats: [...(await peer.getStats()).values()].filter((item) =>
            ['candidate-pair', 'local-candidate', 'remote-candidate', 'outbound-rtp', 'inbound-rtp'].includes(item.type)),
        })));
      });
      const statePath = test.info().outputPath(`${label}-rtc-state.json`);
      await writeFile(statePath, JSON.stringify(state, null, 2));
      await test.info().attach(`${label}-rtc-state`, { path: statePath, contentType: 'application/json' });
    }
    await clientContext.close();
  }
});

test('denied capture leaves no server session', async ({ page }) => {
  await page.addInitScript(() => {
    if (!navigator.mediaDevices) return;
    navigator.mediaDevices.getDisplayMedia = async () => { throw new DOMException('Denied', 'NotAllowedError'); };
  });
  await page.goto('/');
  await page.getByLabel('Как вас зовут').fill('Отмена');
  await page.getByLabel('Код доступа').fill('e2e-client-code');
  await page.getByRole('button', { name: 'Поделиться экраном' }).click();
  await expect(page.getByRole('alert')).toHaveText('Доступ к экрану не предоставлен.');
  await expect(page.getByRole('status')).toHaveText('Готов к подключению');
});
