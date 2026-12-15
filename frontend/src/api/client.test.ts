import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, apiRequest } from './client';

describe('BFF API client', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    document.cookie = 'yolk_csrf=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
  });

  it('attaches CSRF header and X-Requested-With on mutations', async () => {
    document.cookie = 'yolk_csrf=csrf-token-123; path=/';
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(JSON.stringify({ ok: true }), {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
      }),
    );
    vi.stubGlobal('fetch', fetchMock);

    const res = await apiRequest<{ ok: boolean }>('/api/v1/settings', {
      method: 'PATCH',
      body: { 'instance.name': 'Yolk Lab' },
    });

    expect(res.ok).toBe(true);
    const [, init] = fetchMock.mock.calls[0] as [string, RequestInit];
    const headers = init.headers as Headers;
    expect(headers.get('X-CSRF-Token')).toBe('csrf-token-123');
    expect(headers.get('X-Requested-With')).toBe('yolk-ui');
    expect(init.credentials).toBe('include');
  });

  it('automatically refreshes and retries once on 401', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(new Response(JSON.stringify({ detail: 'Expired' }), { status: 401, headers: { 'Content-Type': 'application/json' } }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ refreshed: true }), { status: 200, headers: { 'Content-Type': 'application/json' } }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ username: 'admin' }), { status: 200, headers: { 'Content-Type': 'application/json' } }));
    vi.stubGlobal('fetch', fetchMock);

    const me = await apiRequest<{ username: string }>('/api/v1/me');
    expect(me.username).toBe('admin');
    expect(fetchMock).toHaveBeenCalledTimes(3);
    expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/auth/refresh');
  });

  it('parses RFC 9457 ProblemDetail responses into ApiError', async () => {
    vi.stubGlobal(
      'fetch',
      vi.fn().mockResolvedValue(
        new Response(JSON.stringify({ title: 'Bad Request', detail: 'Invalid setting value' }), {
          status: 400,
          headers: { 'Content-Type': 'application/problem+json' },
        }),
      ),
    );

    await expect(apiRequest('/api/v1/settings')).rejects.toMatchObject({
      name: 'ApiError',
      status: 400,
      detail: 'Invalid setting value',
    } satisfies Partial<ApiError>);
  });
});
