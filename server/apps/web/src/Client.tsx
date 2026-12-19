import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { Room, RoomEvent, Track } from 'livekit-client';
import { api, ApiError, errorMessage, type PublisherConnection } from './api';

declare global {
  interface Window {
    screenDesktop?: { setSharing: (sharing: boolean) => void; onStop: (callback: () => void) => () => void };
  }
}

export function Client() {
  const [name, setName] = useState('');
  const [code, setCode] = useState('');
  const [state, setState] = useState<'idle' | 'selecting' | 'connecting' | 'sharing' | 'reconnecting'>('idle');
  const [error, setError] = useState('');
  const preview = useRef<HTMLVideoElement>(null);
  const stream = useRef<MediaStream | null>(null);
  const room = useRef<Room | null>(null);
  const connection = useRef<PublisherConnection | null>(null);
  const starting = useRef(false);
  const mounted = useRef(true);
  const operation = useRef(0);
  const stopping = useRef<Promise<void> | null>(null);

  const stop = useCallback((): Promise<void> => {
    if (stopping.current) return stopping.current;
    operation.current++;
    stream.current?.getTracks().forEach((track) => track.stop());
    stream.current = null;
    const oldRoom = room.current;
    room.current = null;
    oldRoom?.removeAllListeners();
    const oldConnection = connection.current;
    connection.current = null;
    if (preview.current) preview.current.srcObject = null;
    window.screenDesktop?.setSharing(false);
    stopping.current = (async () => {
      await oldRoom?.disconnect();
      if (oldConnection) {
        try {
          await api(`/sessions/${oldConnection.id}`, { method: 'DELETE',
            headers: { Authorization: `Bearer ${oldConnection.controlToken}` }, keepalive: true });
        } catch (reason) {
          if (!(reason instanceof ApiError && reason.status === 404) && mounted.current) {
            setError('Захват остановлен. Сервер удалит отключённую сессию автоматически.');
          }
        }
      }
    })().finally(() => {
      stopping.current = null;
      if (mounted.current) setState('idle');
    });
    return stopping.current;
  }, []);

  useEffect(() => {
    mounted.current = true;
    const unsubscribe = window.screenDesktop?.onStop(() => { void stop(); });
    const unload = () => { void stop(); };
    window.addEventListener('pagehide', unload);
    return () => {
      mounted.current = false;
      unsubscribe?.();
      window.removeEventListener('pagehide', unload);
      void stop();
    };
  }, [stop]);

  async function start(event: FormEvent) {
    event.preventDefault();
    if (starting.current || room.current || stopping.current) return;
    if (!window.isSecureContext) {
      setError('Для демонстрации откройте сайт по HTTPS с действительным сертификатом.');
      return;
    }
    if (typeof navigator.mediaDevices?.getDisplayMedia !== 'function') {
      setError('В этом браузере демонстрация экрана недоступна. Откройте сервис в настольном браузере на компьютере.');
      return;
    }
    starting.current = true;
    const currentOperation = ++operation.current;
    const cancelled = () => !mounted.current || operation.current !== currentOperation;
    setError('');
    setState('selecting');
    try {
      // Capture must start directly from the click, before any network request.
      const captured = await navigator.mediaDevices.getDisplayMedia({
        video: { displaySurface: 'monitor', frameRate: { ideal: 10, max: 15 },
          width: { ideal: 1920 }, height: { ideal: 1080 } }, audio: false,
      });
      if (cancelled()) { captured.getTracks().forEach((track) => track.stop()); return; }
      stream.current = captured;
      const screen = captured.getVideoTracks()[0];
      screen.addEventListener('ended', () => { void stop(); }, { once: true });
      if (preview.current) preview.current.srcObject = captured;
      setState('connecting');
      const credentials = await api<PublisherConnection>('/sessions', {
        method: 'POST', body: JSON.stringify({ name, accessCode: code }),
      });
      if (cancelled()) {
        await api(`/sessions/${credentials.id}`, { method: 'DELETE',
          headers: { Authorization: `Bearer ${credentials.controlToken}` } });
        return;
      }
      connection.current = credentials;
      const liveRoom = new Room({ adaptiveStream: false, dynacast: false });
      room.current = liveRoom;
      liveRoom.on(RoomEvent.Reconnecting, () => { if (!cancelled()) setState('reconnecting'); });
      liveRoom.on(RoomEvent.Reconnected, () => { if (!cancelled()) setState('sharing'); });
      liveRoom.on(RoomEvent.Disconnected, () => {
        if (!cancelled()) {
          setError('Соединение завершено. Вы можете запустить демонстрацию снова.');
          void stop();
        }
      });
      await liveRoom.connect(credentials.url, credentials.token);
      if (cancelled()) return;
      await liveRoom.localParticipant.publishTrack(screen, {
        source: Track.Source.ScreenShare, name: 'screen', simulcast: false,
        videoEncoding: { maxBitrate: 2_500_000, maxFramerate: 15 },
      });
      if (cancelled()) return;
      setCode('');
      setState('sharing');
      window.screenDesktop?.setSharing(true);
    } catch (reason) {
      if (!cancelled()) {
        setError(reason instanceof DOMException && reason.name === 'NotAllowedError'
          ? 'Доступ к экрану не предоставлен.' : errorMessage(reason));
        await stop();
      }
    } finally { starting.current = false; }
  }

  const active = state !== 'idle';
  const labels = { idle: 'Готов к подключению', selecting: 'Выберите экран', connecting: 'Подключение…',
    sharing: 'Экран транслируется', reconnecting: 'Восстанавливаем соединение…' };
  return <main className="client-layout">
    <section className="intro">
      <span className="eyebrow">ДЕМОНСТРАЦИЯ ЭКРАНА</span>
      <h1>Покажите экран.<br /><span>Оставайтесь на связи.</span></h1>
      <p>Передавайте изображение специалисту в реальном времени. Вы выбираете, что показать и когда остановиться.</p>
      <ul className="features"><li>Без записи видео</li><li>Без доступа к управлению компьютером</li><li>Звук и камера отключены</li></ul>
      <div className="note">{window.screenDesktop
        ? 'Приложение продолжит трансляцию в трее, если вы закроете окно. Для остановки используйте кнопку ниже или меню в трее.'
        : 'Чтобы показать работу в других программах, выберите «Весь экран». Вкладка с сервисом должна оставаться открытой.'}</div>
    </section>
    <section className="panel share-panel" aria-labelledby="share-title">
      <div className="section-top"><h2 id="share-title">Ваше подключение</h2><span className={`status ${state === 'sharing' ? 'live' : ''}`} role="status">{labels[state]}</span></div>
      <form onSubmit={start}>
        <label htmlFor="client-name">Как вас зовут</label>
        <input id="client-name" autoComplete="name" maxLength={80} required value={name}
          onChange={(e) => setName(e.target.value)} disabled={active} placeholder="Например, Александр" />
        <label htmlFor="client-code">Код доступа</label>
        <input id="client-code" type="password" autoComplete="off" required value={code}
          onChange={(e) => setCode(e.target.value)} disabled={active} placeholder="Получите у администратора" />
        {error && <p className="error" role="alert">{error}</p>}
        {!active ? <button className="primary wide" type="submit">Поделиться экраном <span aria-hidden="true">↗</span></button>
          : <button className="danger wide" type="button" onClick={() => { void stop(); }}>Остановить демонстрацию</button>}
      </form>
      <div className={`preview ${active ? 'has-stream' : ''}`}>
        <video ref={preview} autoPlay muted playsInline aria-label="Предпросмотр вашего экрана" />
        {!active && <div className="placeholder"><span className="monitor-icon" aria-hidden="true">▣</span><p>Здесь появится ваш экран</p></div>}
      </div>
      <p className="caption">Вы можете остановить передачу в любой момент.</p>
    </section>
  </main>;
}
