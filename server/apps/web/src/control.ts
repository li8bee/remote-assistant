type Bounds = { left: number; top: number; width: number; height: number };

// The video element uses object-fit: contain; its bars aren't part of the Android screen.
export function capturePoint(rect: Bounds, width: number, height: number, clientX: number, clientY: number) {
  if (rect.width <= 0 || rect.height <= 0 || width <= 0 || height <= 0) return null;
  const scale = Math.min(rect.width / width, rect.height / height);
  const drawWidth = width * scale;
  const drawHeight = height * scale;
  const x = (clientX - rect.left - (rect.width - drawWidth) / 2) / drawWidth;
  const y = (clientY - rect.top - (rect.height - drawHeight) / 2) / drawHeight;
  if (!Number.isFinite(x) || !Number.isFinite(y) || x < 0 || x > 1 || y < 0 || y > 1) return null;
  return { x: Math.round(x * 10_000), y: Math.round(y * 10_000) };
}

const outcomes = {
  COMPLETED: 'Команда выполнена',
  CANCELLED: 'Android отменил жест',
  REJECTED: 'Android отклонил команду',
  BUSY: 'Предыдущий жест ещё выполняется',
  FRAME_MISMATCH: 'Пропорции кадра не совпадают с экраном телефона',
  UNAVAILABLE: 'Управление на телефоне недоступно',
  PROTECTED: 'Защищённое окно или поле пароля',
  TEXT_INPUT: 'На телефоне активно поле ввода',
  OVERLAY: 'Область перекрыта другим окном',
  OUTSIDE: 'Жест выходит за границы приложения',
  NO_WINDOW: 'Не удалось определить активное окно',
};

export function resultMessage(data: Uint8Array, topic: string | undefined, sender: string | undefined,
  publisher: string, pending: number): string | null {
  if (topic !== 'phone-control-result.v1' || !publisher || sender !== publisher ||
      data.length > 256 || pending <= 0) return null;
  try {
    const packet = JSON.parse(new TextDecoder().decode(data));
    if (packet?.v !== 1 || packet.seq !== pending || typeof packet.result !== 'string' ||
        !Object.hasOwn(outcomes, packet.result)) return null;
    return outcomes[packet.result as keyof typeof outcomes];
  } catch { return null; }
}
