import 'reflect-metadata';
import { Body, Controller, Delete, Get, Inject, Module, Param, Post, Req, Res,
  ServiceUnavailableException } from '@nestjs/common';
import { NestFactory } from '@nestjs/core';
import { json, static as serveStatic, type Request, type Response, type NextFunction } from 'express';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { resolve } from 'node:path';
import { RoomServiceClient } from 'livekit-server-sdk';
import { CONFIG, type Config } from './config.js';
import { AuthService } from './auth.js';
import { SessionService, type MediaServer } from './sessions.js';

function isTrustedWrite(req: Request, origin: string): boolean {
  const source = req.headers.origin;
  if (source && source !== 'null') return source === origin;

  // Some browsers omit or redact Origin. A foreign page cannot send this
  // custom header without CORS preflight permission, which this API never grants.
  const site = req.get('Sec-Fetch-Site');
  return req.get('X-Screen-Request') === '1'
    && (!site || site === 'same-origin')
    && `${req.protocol}://${req.get('host')}` === origin;
}

@Controller('api')
class ApiController {
  constructor(@Inject(CONFIG) private readonly config: Config,
    @Inject(AuthService) private readonly auth: AuthService,
    @Inject(SessionService) private readonly sessions: SessionService) {}

  @Get('health')
  async health() {
    try { await this.sessions.health(); }
    catch { throw new ServiceUnavailableException('Медиасервер недоступен'); }
    return { ok: true };
  }

  @Post('sessions')
  create(@Body() body: Record<string, unknown>, @Req() request: Request) {
    this.auth.rateLimit(`create:${request.ip}`, 20);
    return this.sessions.create(body?.name, body?.accessCode, body?.mode, body?.controlFeedback);
  }

  @Delete('sessions/:id')
  async stop(@Param('id') id: string, @Req() request: Request) {
    await this.sessions.stop(id, request.headers.authorization?.replace(/^Bearer /, ''));
    return { ok: true };
  }

  @Post('admin/login')
  login(@Body() body: Record<string, unknown>, @Req() request: Request,
    @Res({ passthrough: true }) response: Response) {
    this.auth.rateLimit(`login:${request.ip}`, 10);
    this.auth.login(body?.password, this.config, response);
    return { ok: true };
  }

  @Post('admin/logout')
  async logout(@Req() request: Request, @Res({ passthrough: true }) response: Response) {
    const operator = this.auth.logout(request, response, this.config);
    if (operator) await this.sessions.revokeOperator(operator);
    return { ok: true };
  }

  @Get('admin/sessions')
  list(@Req() request: Request) {
    this.auth.requireAdmin(request);
    return this.sessions.list();
  }

  @Post('admin/sessions/:id/token')
  viewer(@Param('id') id: string, @Req() request: Request) {
    this.auth.requireAdmin(request);
    this.auth.rateLimit(`viewer:${request.ip}`, 200, 60_000);
    return this.sessions.viewerToken(id);
  }

  @Post('admin/sessions/:id/controller-token')
  controller(@Param('id') id: string, @Req() request: Request) {
    const operator = this.auth.requireAdmin(request);
    this.auth.rateLimit(`controller:${request.ip}`, 30, 60_000);
    return this.sessions.controllerToken(id, operator);
  }

  @Delete('admin/sessions/:id')
  async stopAdmin(@Param('id') id: string, @Req() request: Request) {
    this.auth.requireAdmin(request);
    await this.sessions.stop(id, undefined, true);
    return { ok: true };
  }
}

export async function createApp(config: Config, media?: MediaServer) {
  const mediaServer = media ?? new RoomServiceClient(config.livekitInternalUrl,
    config.livekitKey, config.livekitSecret);
  const sessions = new SessionService(config, mediaServer);
  await sessions.initialize();
  @Module({ controllers: [ApiController], providers: [
    { provide: CONFIG, useValue: config }, AuthService,
    { provide: SessionService, useValue: sessions },
  ] })
  class AppModule {}
  const app = await NestFactory.create(AppModule, { bodyParser: false, logger: ['error', 'warn'] });
  const expressApp = app.getHttpAdapter().getInstance();
  expressApp.disable('x-powered-by');
  expressApp.set('trust proxy', config.trustProxy ? 1 : false);
  app.use((req: Request, res: Response, next: NextFunction) => {
    res.setHeader('X-Content-Type-Options', 'nosniff');
    res.setHeader('Referrer-Policy', 'no-referrer');
    res.setHeader('X-Frame-Options', 'DENY');
    res.setHeader('Permissions-Policy', 'camera=(), microphone=(), display-capture=(self)');
    res.setHeader('Content-Security-Policy', "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self' "
      + new URL(config.livekitPublicUrl).origin + "; media-src 'self' blob:; frame-ancestors 'none'; base-uri 'self'; form-action 'self'");
    if (req.path.startsWith('/api/')) {
      res.setHeader('Cache-Control', 'no-store');
      if (!['GET', 'HEAD', 'OPTIONS'].includes(req.method) && !isTrustedWrite(req, config.origin)) {
        res.status(403).json({ message: 'Запрос с другого сайта запрещён' });
        return;
      }
    }
    next();
  });
  app.use(json({ limit: '16kb' }));
  const webRoot = resolve(fileURLToPath(new URL('../../web/dist/', import.meta.url)));
  if (existsSync(webRoot)) {
    app.use(serveStatic(webRoot, { index: false }));
    app.use((req: Request, res: Response, next: NextFunction) => {
      if (req.method === 'GET' && ['/', '/admin', '/desktop'].includes(req.path)) {
        res.setHeader('Cache-Control', 'no-cache');
        res.sendFile(resolve(webRoot, 'index.html'));
      } else next();
    });
  }
  const timer = setInterval(() => {
    sessions.refresh().catch(() => console.warn('LiveKit недоступен; очистка сессий будет повторена'));
  }, 15_000);
  timer.unref();
  const originalClose = app.close.bind(app);
  app.close = async () => { clearInterval(timer); await originalClose(); };
  await app.init();
  return app;
}
