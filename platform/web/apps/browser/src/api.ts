/** Same calls as @ui/api (the shared key code imports it from there), but to the chosen server and with the token of this extension. */
import { load } from "./wx";

export class ApiError extends Error {
  constructor(public status: number, message: string) { super(message); }
}
export interface RequestOptions { background?: boolean; quiet401?: boolean }

/** Used while signing in, before the address is stored. */
let base = "";
export const useServer = (b: string) => { base = b; };

export async function request<T>(method: string, url: string, body?: unknown, _opts: RequestOptions = {}): Promise<T> {
  const { login } = await load("login");
  const headers: Record<string, string> = { "X-BCC-Request": "1" };
  if (login) headers.Authorization = `Bearer ${login.token}`;
  if (body !== undefined) headers["Content-Type"] = "application/json";
  let res: Response, text: string;
  try {
    res = await fetch((login?.base ?? base) + url, { method, headers, credentials: "omit", cache: "no-store", redirect: "error",
      signal: AbortSignal.timeout(30_000), body: body === undefined ? undefined : JSON.stringify(body) });
    text = await res.text();
  } catch { throw new ApiError(0, "Das NAS ist nicht erreichbar."); }
  let data: unknown = null;
  try { data = text ? JSON.parse(text) : null; } catch { data = undefined; }
  if (!res.ok) {
    const d = (data as { detail?: unknown } | null | undefined)?.detail;
    throw new ApiError(res.status, typeof d === "string" ? d : res.status >= 500 ? "Fehler auf dem Server." : `Fehler (${res.status})`);
  }
  if (data === undefined) throw new ApiError(0, "Unter dieser Adresse antwortet kein BCC-Server.");
  return data as T;
}
export const get = <T>(url: string, opts?: RequestOptions) => request<T>("GET", url, undefined, opts);
export const post = <T>(url: string, body: unknown = {}, opts?: RequestOptions) => request<T>("POST", url, body, opts);
