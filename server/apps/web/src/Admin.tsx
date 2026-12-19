declare const __APP_VERSION__: string;
import { useCallback, useEffect, useRef, useState, type FormEvent, type PointerEvent } from 'react';
import { Room, RoomEvent, Track, type RemoteTrack } from 'livekit-client';
import { api, ApiError, errorMessage, type Connection, type Session } from './api';
import { capturePoint, resultMessage } from './control';

function ScreenCard({ session, onEnded, onUnauthorized }: {
  session: Session; onEnded: () => void; onUnauthorized: () => void;
}) {
  const video = useRef<HTMLVideoElement>(null);
  const card = useRef<HTMLElement>(null);
  const [attempt, setAttempt] = useState(0);
  const [error, setError] = useState('');
  const [connected, setConnected] = useState(false);
  const [hasTrack, setHasTrack] = useState(false);
  const [busy, setBusy] = useState(false);
  const [wantsControl, setWantsControl] = useState(false);
  const [controlling, setControlling] = useState(false);
  const transport = useRef<{ room: Room; publisher: string } | null>(null);
  const firstPoint = useRef<{ pointer: number; x: number; y: number; time: number; width: number; height: number } | null>(null);
  const sequence = useRef(0);
  const pending = useRef(0);
  const replyTimer = useRef<number | undefined>(undefined);
  const [ready, setReady] = useState(false);
  const [probeFailed, setProbeFailed] = useState(false);
  const [probeAttempt, setProbeAttempt] = useState(0);
  const [feedback, setFeedback] = useState(false);
  const [result, setResult] = useState('');

  function clearPending() {
    window.clearTimeout(replyTimer.current);
    pending.current = 0;
  }

  useEffect(() => {
    let disposed = false;
    let attached: RemoteTrack | undefined;
    const room = new Room({ adaptiveStream: false });
    setError(''); setConnected(false); setHasTrack(false); setControlling(false);
    setFeedback(false); setReady(false); setProbeFailed(false); setResult('');
    let expectedPublisher: string | undefined;
    room.on(RoomEvent.DataReceived, (data, participant, _kind, topic) => {
      if (disposed || !wantsControl || !expectedPublisher || transport.current?.room !== room) return;
      if (topic === 'phone-control-ready.v1' && participant?.identity === expectedPublisher &&
          data.length === 1 && data[0] === 1) {
        setReady(true);
        return;
      }
      const message = resultMessage(data, topic, participant?.identity, expectedPublisher, pending.current);
      if (message) {
        clearPending();
        setResult(message);
      }
    });
    room.on(RoomEvent.TrackSubscribed, (track, publication, participant) => {
      if (publication.source === Track.Source.ScreenShare && video.current &&
          (!expectedPublisher || participant.identity === expectedPublisher)) {
        attached = track;
        track.attach(video.current);
        setHasTrack(true);
      }
    });
    room.on(RoomEvent.TrackUnsubscribed, (track) => {
      track.detach();
      if (track === attached) { attached = undefined; setHasTrack(false); }
    });
    room.on(RoomEvent.Reconnecting, () => {
      setConnected(false);
      firstPoint.current = null;
      if (wantsControl) { transport.current = null; setControlling(false); void room.disconnect(); }
    });
    room.on(RoomEvent.Reconnected, () => setConnected(true));
    room.on(RoomEvent.Disconnected, () => {
      setConnected(false); setHasTrack(false); setControlling(false);
      firstPoint.current = null; transport.current = null;
      clearPending();
      if (!disposed) setError('Соединение закрыто');
    });
    void (async () => {
      try {
        const endpoint = wantsControl ? 'controller-token' : 'token';
        const credentials = await api<Connection>(`/admin/sessions/${session.id}/${endpoint}`, { method: 'POST' });
        if (disposed) return;
        expectedPublisher = credentials.publisherIdentity;
        if (wantsControl && !expectedPublisher) throw new Error('Сервер не подтвердил управление');
        await room.connect(credentials.url, credentials.token);
        if (!disposed) {
          if (wantsControl && expectedPublisher) {
            transport.current = { room, publisher: expectedPublisher };
            setFeedback(credentials.controlFeedback === 1);
            setControlling(true);
          }
          setConnected(true);
        }
      } catch (reason) {
        if (!disposed) {
          if (reason instanceof ApiError && reason.status === 401) onUnauthorized();
          else setError(errorMessage(reason));
        }
      }
    })();
    return () => {
      disposed = true; clearPending(); room.removeAllListeners(); attached?.detach();
      firstPoint.current = null; transport.current = null; void room.disconnect();
    };
  }, [session.id, attempt, wantsControl, onUnauthorized]);

  async function end() {
    if (!window.confirm(`Завершить трансляцию «${session.name}»?`)) return;
    setBusy(true);
    try { await api(`/admin/sessions/${session.id}`, { method: 'DELETE' }); onEnded(); }
    catch (reason) {
      if (reason instanceof ApiError && reason.status === 401) onUnauthorized();
      else if (reason instanceof ApiError && reason.status === 404) onEnded();
      else setError(errorMessage(reason));
    } finally { setBusy(false); }
  }

  const isLive = session.status === 'sharing' && connected && hasTrack;
  const checking = isLive && controlling && feedback && !ready;
  const canSend = isLive && controlling && (!feedback || ready);
  useEffect(() => {
    const active = transport.current;
    if (!checking || !active) return;
    let sent = 0;
    setProbeFailed(false);
    // The operator may not yet be identifiable on the phone. Retry only the readiness probe.
    function probe() {
      if (sent >= 6) {
        window.clearInterval(timer);
        setProbeFailed(true);
        return;
      }
      sent++;
      void active!.room.localParticipant.publishData(new Uint8Array([1]), {
        reliable: true, topic: 'phone-control-ready.v1', destinationIdentities: [active!.publisher],
      }).catch(() => { /* Keep the same bounded retry schedule. */ });
    }
    const timer = window.setInterval(probe, 1200);
    probe();
    return () => window.clearInterval(timer);
  }, [checking, probeAttempt]);

  function pointerDown(event: PointerEvent<HTMLVideoElement>) {
    if (!canSend || !event.isPrimary || event.button !== 0) return;
    const element = event.currentTarget;
    const point = capturePoint(element.getBoundingClientRect(), element.videoWidth, element.videoHeight,
      event.clientX, event.clientY);
    if (!point) return;
    element.setPointerCapture(event.pointerId);
    firstPoint.current = { ...point, pointer: event.pointerId, time: performance.now(),
      width: element.videoWidth, height: element.videoHeight };
  }

  function pointerUp(event: PointerEvent<HTMLVideoElement>) {
    const start = firstPoint.current;
    if (!start || start.pointer !== event.pointerId) return;
    firstPoint.current = null;
    const active = transport.current;
    const element = event.currentTarget;
    if (!canSend || !active || element.videoWidth !== start.width || element.videoHeight !== start.height) return;
    const end = capturePoint(element.getBoundingClientRect(), element.videoWidth, element.videoHeight,
      event.clientX, event.clientY);
    if (!end) return;
    const swipe = Math.hypot((end.x - start.x) * start.width, (end.y - start.y) * start.height) > 160_000;
    const durationMs = Math.round(Math.max(100, Math.min(600, performance.now() - start.time)));
    const packet = { v: 1, seq: ++sequence.current, type: swipe ? 'swipe' : 'tap',
      frameWidth: start.width, frameHeight: start.height, x: start.x, y: start.y,
      ...(swipe ? { toX: end.x, toY: end.y, durationMs } : {}) };
    sendControl(active, packet);
  }

  function sendControl(active: { room: Room; publisher: string }, packet: { seq: number; [key: string]: unknown }) {
    clearPending();
    setResult('');
    if (feedback) {
      pending.current = packet.seq;
      setResult('Ждём ответ телефона…');
      replyTimer.current = window.setTimeout(() => {
        if (pending.current !== packet.seq) return;
        clearPending();
        setResult('Телефон не подтвердил выполнение команды');
      }, 4000);
    }
    void active.room.localParticipant.publishData(new TextEncoder().encode(JSON.stringify(packet)),
      { reliable: true, topic: 'phone-control.v1', destinationIdentities: [active.publisher] })
      .catch(() => {
        if (transport.current !== active || packet.seq !== sequence.current) return;
        clearPending();
        setResult('Не удалось отправить команду');
      });
  }

  function navigate(type: 'back' | 'home') {
    const active = transport.current;
    const element = video.current;
    if (!canSend || !active || !element || !element.videoWidth || !element.videoHeight) return;
    firstPoint.current = null;
    sendControl(active, { v: 1, seq: ++sequence.current, type,
      frameWidth: element.videoWidth, frameHeight: element.videoHeight });
  }

  return <article className="panel screen-card" ref={card}>
    <div className="screen-heading"><div><h2>{session.name}</h2><p>С {new Date(session.createdAt).toLocaleTimeString('ru-RU', { hour: '2-digit', minute: '2-digit' })}</p></div>
      <span className={`status ${isLive ? 'live' : ''}`}>{isLive ? 'В эфире' : session.status === 'paused' ? 'Пауза' : 'Ожидание'}</span></div>
    <div className={`screen-video ${canSend ? 'control-active' : ''}`}>
      <video ref={video} autoPlay playsInline muted aria-label={`Экран: ${session.name}`}
        onPointerDown={pointerDown} onPointerUp={pointerUp}
        onPointerCancel={() => { firstPoint.current = null; }}
        onLostPointerCapture={() => { firstPoint.current = null; }} />
      {!isLive && <div className="video-overlay">{error || (session.status === 'paused' ? 'Клиент приостановил передачу' : 'Ожидаем изображение…')}</div>}</div>
    <div className="card-actions">
      <button className="secondary" type="button" onClick={() => {
        void card.current?.requestFullscreen().catch(() => setError('Полноэкранный режим недоступен'));
      }}>Развернуть</button>
      {session.mode === 'control' && !wantsControl && session.controlAvailable &&
        <button className="primary" type="button" disabled={!isLive} onClick={() => {
          if (window.confirm('Начать управление телефоном на время этого сеанса?')) setWantsControl(true);
        }}>Управлять</button>}
      {checking && (probeFailed
        ? <button className="secondary" type="button" onClick={() => setProbeAttempt(n => n + 1)}>
          Нет ответа телефона · Проверить снова</button>
        : <span role="status">Проверяем связь с телефоном…</span>)}
      {canSend && <>
        <button className="secondary" type="button" onClick={() => navigate('back')}>Назад</button>
        <button className="secondary" type="button" onClick={() => navigate('home')}>Домой</button>
        <span className="status live">Управление включено</span>
      </>}
      {error && !wantsControl && <button className="secondary" type="button" onClick={() => setAttempt((value) => value + 1)}>Переподключить</button>}
      <button className="text-danger" type="button" disabled={busy} onClick={() => { void end(); }}>Завершить</button>
    </div>
    {canSend && <p className="card-error" role="status" aria-live="polite">
      {result || (feedback ? 'Телефон поддерживает подтверждения' : 'Без подтверждений. Обновите приложение на телефоне.')}
    </p>}
    {error && <p className="error card-error" role="alert">{error}
      {wantsControl && !controlling && ' Для повторного управления начните новый сеанс на телефоне.'}</p>}
  </article>;
}

export function Admin() {
  const [authorized, setAuthorized] = useState<boolean | null>(null);
  const [password, setPassword] = useState('');
  const [sessions, setSessions] = useState<Session[]>([]);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const onUnauthorized = useCallback(() => { setAuthorized(false); setSessions([]); }, []);

  const refresh = useCallback(async () => {
    try {
      const result = await api<Session[]>('/admin/sessions');
      setSessions(result); setAuthorized(true); setError('');
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 401) onUnauthorized();
      else { setError(errorMessage(reason)); setAuthorized((current) => current ?? false); }
    }
  }, [onUnauthorized]);

  useEffect(() => {
    let disposed = false;
    let timer: ReturnType<typeof setTimeout>;
    const poll = async () => {
      await refresh();
      if (!disposed) timer = setTimeout(() => { void poll(); }, 4000);
    };
    if (authorized !== false) void poll();
    return () => { disposed = true; clearTimeout(timer); };
  }, [authorized, refresh]);

  async function login(event: FormEvent) {
    event.preventDefault(); setBusy(true); setError('');
    try {
      await api('/admin/login', { method: 'POST', body: JSON.stringify({ password }) });
      setPassword(''); setAuthorized(true);
    } catch (reason) { setError(errorMessage(reason)); }
    finally { setBusy(false); }
  }

  async function logout() {
    try { await api('/admin/logout', { method: 'POST' }); onUnauthorized(); }
    catch (reason) { setError(errorMessage(reason)); }
  }

  if (authorized === null) return <main><p role="status">Проверяем подключение…</p></main>;
  if (!authorized) return <main className="login-layout"><section className="panel login-panel">
    <span className="eyebrow">ПАНЕЛЬ АДМИНИСТРАТОРА</span><h1>Вход в сервис</h1><p>Просматривайте активные трансляции клиентов.</p>
    <form onSubmit={login}><label htmlFor="admin-password">Пароль администратора</label>
      <input id="admin-password" type="password" autoComplete="current-password" required value={password}
        onChange={(event) => setPassword(event.target.value)} />
      {error && <p className="error" role="alert">{error}</p>}
      <button className="primary wide" disabled={busy}>{busy ? 'Входим…' : 'Войти'}</button>
    </form></section></main>;

  return <main className="admin-layout">
    <div className="dashboard-heading"><div><span className="eyebrow">ПАНЕЛЬ АДМИНИСТРАТОРА</span><h1>Экраны клиентов <span className="count">{sessions.length}</span></h1>
      <p>Только текущие трансляции. Видео не записывается. · v{__APP_VERSION__}</p></div>
      <button className="secondary" onClick={() => { void logout(); }}>Выйти</button></div>
    {error && <p className="error" role="alert">{error}</p>}
    {!sessions.length ? <section className="empty panel"><span className="monitor-icon" aria-hidden="true">▣</span><h2>Пока нет подключений</h2>
      <p>Предложите клиенту открыть <a href="/">страницу демонстрации</a> и передайте код доступа.</p>
      <button className="secondary" onClick={() => { void refresh(); }}>Обновить</button></section>
      : <div className="screen-grid">{sessions.map((session) => <ScreenCard key={session.id} session={session}
        onEnded={() => { void refresh(); }} onUnauthorized={onUnauthorized} />)}</div>}
  </main>;
}
