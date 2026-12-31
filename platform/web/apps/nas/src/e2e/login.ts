/**
 * Login without sending the PIN (SRP, like the apps). Accounts that have no verifier yet log in the old way once;
 * right after that the browser stores the verifier, and from then on the PIN never leaves the device.
 */
import { ApiError, post } from "@ui/api";
import { b64, unb64 } from "./crypto";
import { deviceId } from "./keys";
import * as srp from "./srp";

type Start = { mode: "legacy" } | { mode: "srp"; sid: string; salt: string; iter: number; B: string };

export async function login(name: string, pin: string): Promise<string> {
  const st = await post<Start>("/api/auth/srp/start", { name, app: "nas" }, { quiet401: true });
  if (st.mode === "srp") {
    const p = await srp.proof(name, pin, unb64(st.salt), st.iter, srp.fromB64(st.B));
    const r = await post<{ user: string; M2: string }>("/api/auth/srp/finish",
      { sid: st.sid, A: srp.toB64(p.A), M1: b64(p.m1), device: deviceId() }, { quiet401: true });
    if (!(await srp.checkM2(p, r.M2))) {
      try { await post("/api/nas/logout"); } catch { /* ignore */ }
      throw new ApiError(0, "Der Server konnte sich nicht ausweisen – Anmeldung abgebrochen.");
    }
    return r.user;
  }
  const r = await post<{ user: string }>("/api/nas/login", { name, password: pin }, { quiet401: true });
  try { await post("/api/auth/srp/register", await srp.registration(r.user, pin)); } catch { /* next login again */ }
  return r.user;
}
