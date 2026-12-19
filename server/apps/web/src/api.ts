export class ApiError extends Error {
  constructor(public readonly status: number, message: string) { super(message); }
}
export async function api<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(`/api${path}`, {
    ...init, mode: 'same-origin', credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json', 'X-Screen-Request': '1', ...init?.headers },
  });
  const body = await response.json().catch(() => ({}));
  if (!response.ok) throw new ApiError(response.status, body.message ?? 'Ошибка сервера');
  return body as T;
}
export const errorMessage = (error: unknown) => error instanceof Error ? error.message : 'Неизвестная ошибка';
export type Session = { id: string; name: string; createdAt: number; status: 'waiting' | 'sharing' | 'paused'; mode?: 'control'; controlAvailable?: boolean };
export type Connection = { token: string; url: string; publisherIdentity?: string; controlFeedback?: 1 };
export type PublisherConnection = Connection & { id: string; controlToken: string };
