import { createApp } from './app.js';
import { readConfig } from './config.js';

const app = await createApp(readConfig());
await app.listen(Number(process.env.PORT ?? 3000), process.env.HOST ?? '127.0.0.1');
console.log(`Screen service API listening on ${process.env.HOST ?? '127.0.0.1'}:${process.env.PORT ?? 3000}`);
for (const signal of ['SIGINT', 'SIGTERM'] as const) {
  process.once(signal, () => { void app.close().then(() => process.exit(0)); });
}
