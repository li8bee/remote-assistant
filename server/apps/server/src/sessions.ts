import { randomBytes, randomUUID } from 'node:crypto';
import { BadRequestException, HttpException, NotFoundException, ServiceUnavailableException,
  UnauthorizedException, ConflictException } from '@nestjs/common';
import { AccessToken, TrackSource, type RoomServiceClient } from 'livekit-server-sdk';
import type { Config } from './config.js';
import { equalSecret } from './auth.js';

export type MediaServer = Pick<RoomServiceClient, 'createRoom' | 'deleteRoom' | 'listRooms' | 'listParticipants'>;
type ScreenSession = {
  id: string; name: string; room: string; publisher: string; controlToken: string;
  createdAt: number; lastSeen: number; status: 'waiting' | 'sharing' | 'paused'; stopping: boolean;
  controller?: { feedback: boolean; identity: string; expiresAt: number; owner?: string; revoked?: boolean };
};
const ROOM_PREFIX = 'screensvc-';
const UNUSED_SESSION_MS = 120_000;
const CONTROL_SESSION_MS = 15 * 60_000;

export class SessionService {
  private readonly sessions = new Map<string, ScreenSession>();
  private refreshTask?: Promise<void>;

  constructor(private readonly config: Config, private readonly media: MediaServer) {}

  async initialize(): Promise<void> {
    // A restart ends all sessions; there is deliberately no persistent registry.
    const rooms = await this.media.listRooms();
    await Promise.all(rooms.filter((room) => room.name.startsWith(ROOM_PREFIX))
      .map((room) => this.media.deleteRoom(room.name)));
  }

  async create(name: unknown, accessCode: unknown, mode: unknown = undefined, feedback?: unknown) {
    if (typeof accessCode !== 'string' || !equalSecret(accessCode, this.config.clientAccessCode)) {
      throw new UnauthorizedException('Неверный код доступа');
    }
    if (typeof name !== 'string' || name.trim().length < 1 || name.trim().length > 80) {
      throw new BadRequestException('Укажите имя длиной от 1 до 80 символов');
    }
    if (mode !== undefined && mode !== 'view' && mode !== 'control') {
      throw new BadRequestException('Неподдерживаемый режим');
    }
    if (this.sessions.size >= this.config.maxSessions) {
      throw new HttpException('Достигнут лимит подключений', 429);
    }
    const id = randomUUID();
    const now = Date.now();
    const session: ScreenSession = {
      id, name: name.trim(), room: `${ROOM_PREFIX}${id}`, publisher: `publisher-${randomUUID()}`,
      controlToken: randomBytes(32).toString('hex'), createdAt: now, lastSeen: now,
      status: 'waiting', stopping: false,
      controller: mode === 'control' ? {
        feedback: feedback === 1, identity: `controller-${randomUUID()}`, expiresAt: now + CONTROL_SESSION_MS,
      } : undefined,
    };
    this.sessions.set(id, session);
    try {
      await this.media.createRoom({ name: session.room, emptyTimeout: 120,
        departureTimeout: 15, maxParticipants: 6 });
      const token = new AccessToken(this.config.livekitKey, this.config.livekitSecret,
        { identity: session.publisher, ttl: '2m' });
      token.addGrant({ roomJoin: true, room: session.room, canPublish: true,
        canPublishSources: [TrackSource.SCREEN_SHARE], canSubscribe: false, canPublishData: session.controller?.feedback === true });
      return { id, controlToken: session.controlToken, token: await token.toJwt(),
        url: this.config.livekitPublicUrl,
        ...(session.controller?.feedback ? { controlFeedback: 1 } : {}),
        ...(session.controller ? { controllerIdentity: session.controller.identity } : {}) };
    } catch {
      this.sessions.delete(id);
      throw new ServiceUnavailableException('Медиасервер недоступен');
    }
  }

  private get(id: string): ScreenSession {
    const session = this.sessions.get(id);
    if (!session) throw new NotFoundException('Сессия завершена');
    return session;
  }

  private async deleteRoom(room: string): Promise<void> {
    try {
      await this.media.deleteRoom(room);
    } catch (error) {
      if ((error as { code?: string }).code !== 'not_found') throw error;
    }
  }

  async stop(id: string, controlToken?: string, administrator = false): Promise<void> {
    const session = this.get(id);
    if (!administrator && (!controlToken || !equalSecret(controlToken, session.controlToken))) {
      throw new UnauthorizedException('Нет доступа к сессии');
    }
    if (session.stopping) return;
    session.stopping = true;
    try {
      await this.deleteRoom(session.room);
      this.sessions.delete(id);
    } catch {
      throw new ServiceUnavailableException('Не удалось завершить сессию. Повторите попытку.');
    } finally {
      session.stopping = false;
    }
  }

  async viewerToken(id: string) {
    const session = this.get(id);
    if (session.stopping || session.controller?.revoked ||
        (session.controller && session.controller.expiresAt <= Date.now())) {
      throw new NotFoundException('Сессия завершена');
    }
    const token = new AccessToken(this.config.livekitKey, this.config.livekitSecret,
      { identity: `viewer-${randomUUID()}`, ttl: '2m' });
    token.addGrant({ roomJoin: true, room: session.room, canSubscribe: true,
      canPublish: false, canPublishData: false });
    return { token: await token.toJwt(), url: this.config.livekitPublicUrl };
  }

  async controllerToken(id: string, owner: string) {
    const session = this.get(id);
    const controller = session.controller;
    if (!controller) throw new ConflictException('На телефоне выбран только показ экрана');
    if (session.stopping || controller.revoked || controller.expiresAt <= Date.now()) {
      throw new NotFoundException('Сессия завершена');
    }
    if (controller.owner) throw new ConflictException('Управление уже было выдано. Начните новый сеанс на телефоне.');
    // Reserve synchronously before signing so two browser tabs cannot claim the same identity.
    controller.owner = owner;
    try {
      const token = new AccessToken(this.config.livekitKey, this.config.livekitSecret,
        { identity: controller.identity, ttl: '45s' });
      token.addGrant({ roomJoin: true, room: session.room, canSubscribe: true,
        canPublish: false, canPublishData: true });
      const jwt = await token.toJwt();
      if (session.stopping || controller.revoked || !this.sessions.has(id)) {
        throw new NotFoundException('Сессия завершена');
      }
      return { token: jwt, url: this.config.livekitPublicUrl, publisherIdentity: session.publisher,
        ...(controller.feedback ? { controlFeedback: 1 } : {}) };
    } catch (error) {
      if (!controller.revoked) controller.owner = undefined;
      throw error;
    }
  }

  async revokeOperator(owner: string): Promise<void> {
    const owned = [...this.sessions.values()].filter((session) => session.controller?.owner === owner);
    for (const session of owned) session.controller!.revoked = true;
    // A transient media outage leaves revoked sessions in the server's cleanup queue.
    await Promise.allSettled(owned.map((session) => this.stop(session.id, undefined, true)));
  }

  async list() {
    try { await this.refresh(); }
    catch { throw new ServiceUnavailableException('Медиасервер недоступен'); }
    return [...this.sessions.values()].map(({ id, name, createdAt, status, controller }) =>
      ({ id, name, createdAt, status, ...(controller ? {
        mode: 'control', controlAvailable: !controller.owner && !controller.revoked,
      } : {}) }));
  }

  async health(): Promise<void> {
    await this.media.listRooms();
  }

  refresh(): Promise<void> {
    if (!this.refreshTask) {
      this.refreshTask = this.refreshNow().finally(() => { this.refreshTask = undefined; });
    }
    return this.refreshTask;
  }

  private async refreshNow(): Promise<void> {
    const sessions = [...this.sessions.values()];
    if (!sessions.length) return;
    const rooms = new Set((await this.media.listRooms(sessions.map((s) => s.room))).map((r) => r.name));
    await Promise.all(sessions.map(async (session) => {
      if (session.stopping) return;
      if (session.controller && (session.controller.revoked || session.controller.expiresAt <= Date.now())) {
        await this.stop(session.id, undefined, true);
        return;
      }
      const participants = rooms.has(session.room) ? await this.media.listParticipants(session.room) : [];
      const publisher = participants.find((p) => p.identity === session.publisher);
      if (publisher) {
        session.lastSeen = Date.now();
        session.status = publisher.tracks.some((t) => t.source === TrackSource.SCREEN_SHARE && !t.muted)
          ? 'sharing' : 'paused';
      } else {
        session.status = 'waiting';
        if (Date.now() - session.lastSeen > UNUSED_SESSION_MS && this.sessions.has(session.id)) {
          await this.stop(session.id, undefined, true);
        }
      }
    }));
  }
}
