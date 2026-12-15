export class ApiError extends Error {
  readonly status: number;
  readonly detail: string;
  readonly title: string;

  constructor(status: number, title: string, detail: string) {
    super(detail || title || `HTTP ${status}`);
    this.name = 'ApiError';
    this.status = status;
    this.title = title;
    this.detail = detail;
  }
}

export function readCookie(name: string): string | null {
  if (typeof document === 'undefined') {
    return null;
  }
  const match = document.cookie
    .split('; ')
    .find((row) => row.startsWith(`${name}=`));
  return match ? decodeURIComponent(match.slice(name.length + 1)) : null;
}

let inFlightRefresh: Promise<boolean> | null = null;

async function attemptRefresh(): Promise<boolean> {
  if (inFlightRefresh) {
    return inFlightRefresh;
  }
  inFlightRefresh = (async () => {
    try {
      const headers = new Headers({
        'X-Requested-With': 'yolk-ui',
      });
      const csrf = readCookie('yolk_csrf');
      if (csrf) {
        headers.set('X-CSRF-Token', csrf);
      }
      const res = await fetch('/api/v1/auth/refresh', {
        method: 'POST',
        credentials: 'include',
        headers,
      });
      return res.ok;
    } catch {
      return false;
    } finally {
      inFlightRefresh = null;
    }
  })();
  return inFlightRefresh;
}

export interface RequestOptions {
  method?: string;
  body?: unknown;
  headers?: Record<string, string>;
  skipRefresh?: boolean;
}

export async function apiRequest<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const method = (options.method ?? 'GET').toUpperCase();
  const isMutation = !['GET', 'HEAD', 'OPTIONS'].includes(method);
  const isFormData = typeof FormData !== 'undefined' && options.body instanceof FormData;

  const headers = new Headers(options.headers ?? {});
  headers.set('Accept', 'application/json');
  if (isMutation) {
    headers.set('X-Requested-With', 'yolk-ui');
    const csrf = readCookie('yolk_csrf');
    if (csrf) {
      headers.set('X-CSRF-Token', csrf);
    }
  }
  if (options.body !== undefined && !isFormData && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json');
  }

  const response = await fetch(path, {
    method,
    credentials: 'include',
    headers,
    body:
      options.body === undefined
        ? undefined
        : isFormData
          ? (options.body as FormData)
          : JSON.stringify(options.body),
  });

  if (
    response.status === 401 &&
    !options.skipRefresh &&
    !path.startsWith('/api/v1/auth/login') &&
    !path.startsWith('/api/v1/auth/refresh') &&
    !path.startsWith('/api/v1/setup')
  ) {
    const refreshed = await attemptRefresh();
    if (refreshed) {
      return apiRequest<T>(path, { ...options, skipRefresh: true });
    }
  }

  if (response.status === 204) {
    return undefined as T;
  }

  const contentType = response.headers.get('content-type') ?? '';
  const payload = contentType.includes('json') ? await response.json().catch(() => null) : await response.text().catch(() => '');

  if (!response.ok) {
    if (payload && typeof payload === 'object') {
      const p = payload as Record<string, unknown>;
      throw new ApiError(
        response.status,
        String(p.title ?? response.statusText),
        String(p.detail ?? p.message ?? response.statusText),
      );
    }
    throw new ApiError(response.status, response.statusText, typeof payload === 'string' ? payload : response.statusText);
  }

  return payload as T;
}
