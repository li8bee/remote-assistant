import { defineConfig } from '@playwright/test';

export default defineConfig({
  testDir: './tests', fullyParallel: false, workers: 1, timeout: 240_000,
  use: { baseURL: 'http://localhost:3000', headless: true,
    launchOptions: { args: ['--disable-gpu', '--renderer-process-limit=1', '--process-per-site',
      '--disable-features=WebRtcHideLocalIpsWithMdns', '--allow-loopback-in-peer-connection'] } },
  webServer: {
    command: 'node apps/server/dist/main.js',
    url: 'http://localhost:3000/api/health', reuseExistingServer: false,
    env: { NODE_ENV: 'test', APP_ORIGIN: 'http://localhost:3000', HOST: '127.0.0.1', PORT: '3000',
      ADMIN_PASSWORD: 'e2e-admin-password', CLIENT_ACCESS_CODE: 'e2e-client-code',
      LIVEKIT_API_KEY: 'devkey', LIVEKIT_API_SECRET: 'local-development-secret-do-not-use-in-prod',
      LIVEKIT_INTERNAL_URL: 'http://127.0.0.1:7880', LIVEKIT_PUBLIC_URL: 'ws://localhost:7880' },
  },
});
