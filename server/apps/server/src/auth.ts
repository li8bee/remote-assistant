import { createHash, randomBytes, timingSafeEqual } from 'node:crypto';
import { HttpException, Injectable, UnauthorizedException } from '@nestjs/common';
import type { Request, Response } from 'express';
import type { Config } from './config.js';

export function equalSecret(left: string, right: string): boolean {
  const hash = (value: string) => createHash('sha256').update(value).digest();
  return timingSafeEqual(hash(left), hash(right));
}

@Injectable()
export class AuthService {
  private readonly tokens = new Map<string, number>();
  private readonly attempts = new Map<string, { count: number; until: number }>();

  rateLimit(key: string, limit: number, windowMs = 10 * 60_000): void {
    const now = Date.now();
    for (const [id, value] of this.attempts) {
      if (value.until <= now) this.attempts.delete(id);
    }
    const entry = this.attempts.get(key) ?? { count: 0, until: now + windowMs };
    entry.count++;
    this.attempts.set(key, entry);
    if (entry.count > limit) throw new HttpException('Слишком много попыток. Попробуйте позже.', 429);
  }

  login(password: unknown, config: Config, response: Response): void {
    if (typeof password !== 'string' || !equalSecret(password, config.adminPassword)) {
      throw new UnauthorizedException('Неверный пароль');
    }
    const now = Date.now();
    for (const [token, expiry] of this.tokens) {
      if (expiry <= now) this.tokens.delete(token);
    }
    // Keep this deliberately small: one shared administrator account, no database.
    if (this.tokens.size >= 100) this.tokens.delete(this.tokens.keys().next().value!);
    const token = randomBytes(32).toString('hex');
    this.tokens.set(token, now + 8 * 60 * 60_000);
    response.cookie('screen_admin', token, this.cookieOptions(config));
  }

  private cookieOptions(config: Config) {
    return { httpOnly: true, sameSite: 'strict' as const, secure: config.origin.startsWith('https:'),
      path: '/api/admin', maxAge: 8 * 60 * 60_000 };
  }

  private readToken(request: Request): string | undefined {
    return request.headers.cookie?.split(';').map((part) => part.trim())
      .find((part) => part.startsWith('screen_admin='))?.slice('screen_admin='.length);
  }

  requireAdmin(request: Request): string {
    const token = this.readToken(request);
    const expires = token ? this.tokens.get(token) : undefined;
    if (!token || !expires || expires <= Date.now()) {
      if (token) this.tokens.delete(token);
      throw new UnauthorizedException('Войдите как администратор');
    }
    return createHash('sha256').update(token).digest('hex');
  }

  logout(request: Request, response: Response, config: Config): string | undefined {
    const token = this.readToken(request);
    if (token) this.tokens.delete(token);
    const { maxAge: _, ...options } = this.cookieOptions(config);
    response.clearCookie('screen_admin', options);
    return token ? createHash('sha256').update(token).digest('hex') : undefined;
  }
}
