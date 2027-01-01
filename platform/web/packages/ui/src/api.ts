/** Small API client. Same calls work later from the Android apps (Bearer token instead of cookie). */

export class ApiError extends Error {
  constructor(public status: number, message: string) {
    super(message);
  }
}

type Listener = () => void;
const unauthorized = new Set<Listener>();

/** Called whenever the server says the session is gone (401). */
export function onUnauthorized(fn: Listener): () => void {
  unauthorized.add(fn);
  return () => unauthorized.delete(fn);
}

function messageFrom(status: number, body: unknown): string {
  if (body && typeof body === "object" && "detail" in body) {
    const d = (body as { detail: unknown }).detail;
    if (typeof d === "string") return d;
    if (Array.isArray(d)) return "Please check what you entered.";
  }
  if (status === 0) return "The server cannot be reached.";
  if (status >= 500) return "Something went wrong on the server.";
  return `Error (${status})`;
}

export interface RequestOptions {
  /** Automatic refresh: does not count as user activity (admin auto-logout). */
  background?: boolean;
  /** Don't fire the global "logged out" handler on 401 (used by the login form). */
  quiet401?: boolean;
}

export async function request<T>(method: string, url: string, body?: unknown, opts: RequestOptions = {}): Promise<T> {
  const headers: Record<string, string> = { "X-BCC-Request": "1" };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  if (opts.background) headers["X-BCC-Background"] = "1";
  let res: Response;
  try {
    res = await fetch(url, {
      method,
      headers,
      credentials: "same-origin",
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    throw new ApiError(0, messageFrom(0, null));
  }
  const text = await res.text();
  let data: unknown = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    data = null;
  }
  if (!res.ok) {
    if (res.status === 401 && !opts.quiet401) unauthorized.forEach((f) => f());
    throw new ApiError(res.status, messageFrom(res.status, data));
  }
  return data as T;
}

export const get = <T>(url: string, opts?: RequestOptions) => request<T>("GET", url, undefined, opts);
export const post = <T>(url: string, body: unknown = {}, opts?: RequestOptions) => request<T>("POST", url, body, opts);

/** Upload a raw body with progress (fetch can't report upload progress). */
export function uploadFile(url: string, file: Blob, onProgress: (loaded: number) => void, signal?: AbortSignal): Promise<unknown> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("PUT", url);
    xhr.withCredentials = true;
    xhr.setRequestHeader("X-BCC-Request", "1");
    xhr.setRequestHeader("Content-Type", "application/octet-stream");
    xhr.upload.onprogress = (e) => onProgress(e.loaded);
    xhr.onload = () => {
      let data: unknown = null;
      try { data = JSON.parse(xhr.responseText); } catch { /* ignore */ }
      if (xhr.status >= 200 && xhr.status < 300) resolve(data);
      else {
        if (xhr.status === 401) unauthorized.forEach((f) => f());
        reject(new ApiError(xhr.status, messageFrom(xhr.status, data)));
      }
    };
    xhr.onerror = () => reject(new ApiError(0, messageFrom(0, null)));
    xhr.onabort = () => reject(new ApiError(-1, "Cancelled"));
    signal?.addEventListener("abort", () => xhr.abort());
    xhr.send(file);
  });
}
