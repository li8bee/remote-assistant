import { randomBytes } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';

const production = process.argv[2] === '--production';
const [appDomain, livekitDomain] = process.argv.slice(3);
if (production) {
  const valid = (value) => typeof value === 'string' && /^[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?$/i.test(value)
    && value.includes('.') && !value.includes('..');
  if (!valid(appDomain) || !valid(livekitDomain) || appDomain === livekitDomain) {
    throw new Error('Usage: npm run setup -- --production screen.example.com rtc.example.com');
  }
}
const template = await readFile(new URL(production ? '../deployment/.env.production.example' : '../.env.example', import.meta.url), 'utf8');
const secret = () => randomBytes(24).toString('hex');
const values = {
  ADMIN_PASSWORD: secret(), CLIENT_ACCESS_CODE: secret(),
  ...(production ? { APP_DOMAIN: appDomain, LIVEKIT_DOMAIN: livekitDomain,
    APP_ORIGIN: `https://${appDomain}`, LIVEKIT_PUBLIC_URL: `wss://${livekitDomain}`,
    LIVEKIT_API_KEY: `api-${randomBytes(12).toString('hex')}`, LIVEKIT_API_SECRET: secret() } : {}),
};
const result = template.replace(/^([A-Z_]+)=.*$/gm, (line, key) => key in values ? `${key}=${values[key]}` : line);
try {
  await writeFile(new URL('../.env', import.meta.url), result, { flag: 'wx', mode: 0o600 });
  console.log('Создан .env со случайными паролями. Пароль администратора и код клиента находятся в этом файле.');
} catch (error) {
  if (error.code === 'EEXIST') throw new Error('.env уже существует. Измените его вручную; файл не перезаписан.');
  throw error;
}
