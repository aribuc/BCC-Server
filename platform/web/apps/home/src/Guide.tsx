import { useState } from "react";
import type { ReactNode } from "react";
import { ArrowLeft, Check, ChevronDown, Copy, Download, KeyRound, Laptop, Smartphone, Tablet, Users } from "lucide-react";

const VAULT = "https://192.168.178.89:8445";
export const CERT = "/bcc-root-ca.crt";

export type Os = "android" | "windows" | "apple" | "mac" | "linux";
/** Which system is this? iPads report themselves as Mac, but have a touch screen. */
export function detectOs(): Os {
  const ua = navigator.userAgent;
  if (/Android/i.test(ua)) return "android";
  if (/iPhone|iPad|iPod/i.test(ua) || (/Macintosh/.test(ua) && navigator.maxTouchPoints > 1)) return "apple";
  if (/Windows/i.test(ua)) return "windows";
return /Macintosh/.test(ua) ? "mac" : "linux";
}

export function Fold({ os, mine, n, title, icon, children }: { os: Os; mine: Os; n?: number; title: string; icon: ReactNode; children: ReactNode }) {
  return (
    <details className="card guide-step guide-fold" open={os === mine}>
      <summary>
        {n !== undefined && <span className="guide-n">{n}</span>}{icon}<span className="grow">{title}</span>
        {os === mine && <span className="badge badge-accent">your device</span>}
        <ChevronDown size={18} className="fold-arrow" />
      </summary>
      <div className="guide-body">{children}</div>
    </details>
  );
}

export const Code = ({ children }: { children: ReactNode }) => <span className="mono guide-code">{children}</span>;

/** For addresses a page may not open itself. */
export function CopyCode({ text }: { text: string }) {
  const [done, setDone] = useState(false);
  const copy = async () => { try { await navigator.clipboard.writeText(text); setDone(true); setTimeout(() => setDone(false), 1500); } catch { /* not allowed: it can still be typed */ } };
  return <span className="guide-copy"><Code>{text}</Code><button type="button" aria-label={`Copy ${text}`} title="Copy" onClick={() => void copy()}>{done ? <Check size={15} /> : <Copy size={15} />}</button></span>;
}

export function Step({ n, title, icon, children }: { n: number; title: string; icon: ReactNode; children: ReactNode }) {
  return (
    <section className="card guide-step">
      <h2><span className="guide-n">{n}</span>{icon}{title}</h2>
      <div className="guide-body">{children}</div>
    </section>
  );
}

/** "#passwoerter": Bitwarden apps with the own Vaultwarden server. */
export default function Guide() {
  const mine = detectOs();
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Start page</a>
      <header>
        <h1>Set up the password manager</h1>
        <p className="muted">With the Bitwarden apps and your own server. Once per person, takes about 10 minutes.</p>
      </header>

      <div className="guide-new card">
        <strong>New device, the page does not load or shows a warning?</strong>
        <span>Then the device does not know the BCC certificate yet. Open exactly this address in the browser (with <b>http</b>, without the s) and follow the steps:
          <span className="mono guide-code">http://192.168.178.89</span>
          Nothing works? The device has to be in your home Wi-Fi (not the guest Wi-Fi). You can also send the <a href={CERT}>certificate file</a> to the device by cable or messenger, it is no secret.</span>
      </div>
      <div className="guide-cert card">
        <div className="grow">
          <strong>BCC certificate</strong>
          <span>Phones and iPads need it once so that they trust the server.</span>
        </div>
        <a className="btn btn-primary" href={CERT}><Download size={16} /> Download</a>
      </div>

      <div className="stack" style={{ gap: 12 }}>
        <Step n={1} title="Create an account (on a PC)" icon={<KeyRound size={18} />}>
          <ol>
            <li>Open <a href={VAULT} target="_blank" rel="noreferrer">{VAULT}</a> and choose <strong>“Create account”</strong>.</li>
            <li>Email: <Code>yourname@bcc.home.arpa</Code>, for example <Code>mia@bcc.home.arpa</Code>. Other addresses do not work.</li>
            <li>Choose a long <strong>master password</strong> (for example 4 or 5 random words), <strong>not the PIN</strong>.
              Remember it well: without it the vault is lost. Nobody can restore it.</li>
          </ol>
        </Step>

        <div className="small faint" style={{ margin: "4px 2px -4px" }}>Step 2: set up the app on the device. Yours is open already, tap the others to open them.</div>
        <Fold os="android" mine={mine} n={2} title="Android phone" icon={<Smartphone size={18} />}>
          <ol>
            <li><strong>Certificate:</strong> <a href={CERT}>download bcc-root-ca.crt</a>, then search the settings for
              <strong> “certificate”</strong> → <strong>“Install a CA certificate”</strong> → confirm the warning → choose the file.
              <span className="faint"> (Xiaomi: Passwords &amp; security → Privacy → Encryption &amp; credentials)</span></li>
            <li>Install <strong>Bitwarden</strong> from the Play Store and open it.</li>
            <li>At <strong>“Logging in on”</strong> tap <Code>bitwarden.com</Code> → <strong>“Self-hosted”</strong>.</li>
            <li>Fill in only the first field, <strong>Server URL</strong>: <Code>{VAULT}</Code>. <strong>Leave all others empty</strong>
              (web vault, API, identity, icons, client certificate) → Save.</li>
            <li>Sign in with your email and master password.</li>
            <li>Bitwarden → Settings → Autofill → turn on the <strong>autofill service</strong>.</li>
          </ol>
        </Fold>

        <Fold os="windows" mine={mine} n={2} title="Windows PC" icon={<Laptop size={18} />}>
          <ol>
            <li>Install the browser extension <strong>“Bitwarden”</strong> (Chrome, Edge or Firefox), or the desktop app from bitwarden.com.</li>
            <li>In the sign-in window choose <strong>“Logging in on”</strong> → <strong>“Self-hosted”</strong> → server URL <Code>{VAULT}</Code>, leave the rest empty.</li>
            <li>Firefox, once: <Code>about:config</Code> → set <Code>security.enterprise_roots.enabled</Code> to <strong>true</strong>.
              <span className="faint"> If the browser shows a warning when you open {VAULT}, download the certificate above and double-click it →
              “Install Certificate” → “Trusted Root Certification Authorities”.</span></li>
          </ol>
        </Fold>

        <Fold os="apple" mine={mine} n={2} title="iPad / iPhone" icon={<Tablet size={18} />}>
          <ol>
            <li><a href={CERT}>Open the certificate in Safari</a> → Settings → <strong>“Profile Downloaded”</strong> → Install.</li>
            <li><strong>Important:</strong> Settings → General → About → <strong>Certificate Trust Settings</strong> at the very bottom →
              turn on <strong>“Caddy Local Authority” (full trust)</strong>. Bitwarden does not work without this switch.</li>
            <li>Bitwarden from the App Store → <strong>“Self-hosted”</strong> → server URL <Code>{VAULT}</Code>, leave the rest empty.</li>
            <li>If it asks about the <strong>“Local Network”</strong>, allow it (or later in Settings → Bitwarden → Local Network).</li>
          </ol>
        </Fold>

        <Step n={3} title="Shared family passwords" icon={<Users size={18} />}>
          <ol>
            <li>On <a href={VAULT} target="_blank" rel="noreferrer">{VAULT}</a> choose <strong>“+ New organization”</strong> on the left → name it “Family”, free.</li>
            <li>Invite the others under <strong>Members</strong> (<Code>name@bcc.home.arpa</Code>).</li>
            <li>Move shared entries (Wi-Fi, streaming, router …) into the organization.</li>
          </ol>
        </Step>

        <section className="card guide-step">
          <h2>Good to know</h2>
          <ul>
            <li>Bitwarden also works away from home without a VPN: the vault is stored encrypted on the device. New entries sync at home or with a VPN.</li>
            <li><strong>“Server not reachable”</strong>: turn on your home Wi-Fi or the VPN.</li>
            <li><strong>Certificate error</strong>: the BCC certificate is missing on the device (download it above).</li>
            <li><strong>“Account not found”</strong>: create the account on a PC first (step 1), the app cannot do that.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
