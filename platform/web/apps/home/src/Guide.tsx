import { useState } from "react";
import type { ReactNode } from "react";
import { ArrowLeft, Check, ChevronDown, Copy, Download, KeyRound, Laptop, Smartphone, Tablet, Users } from "lucide-react";

const VAULT = "https://192.168.178.89:8445";
export const CERT = "/bcc-root-ca.crt";

export type Os = "android" | "windows" | "apple" | "other";
/** Which system is this? iPads report themselves as Mac, but have a touch screen. */
export function detectOs(): Os {
  const ua = navigator.userAgent;
  if (/Android/i.test(ua)) return "android";
  if (/iPhone|iPad|iPod/i.test(ua) || (/Macintosh/.test(ua) && navigator.maxTouchPoints > 1)) return "apple";
  if (/Windows/i.test(ua)) return "windows";
  return "other";
}

export function Fold({ os, mine, n, title, icon, children }: { os: Os; mine: Os; n?: number; title: string; icon: ReactNode; children: ReactNode }) {
  return (
    <details className="card guide-step guide-fold" open={os === mine}>
      <summary>
        {n !== undefined && <span className="guide-n">{n}</span>}{icon}<span className="grow">{title}</span>
        {os === mine && <span className="badge badge-accent">dein Gerät</span>}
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
  return <span className="guide-copy"><Code>{text}</Code><button type="button" aria-label={`${text} kopieren`} title="Kopieren" onClick={() => void copy()}>{done ? <Check size={15} /> : <Copy size={15} />}</button></span>;
}

export function Step({ n, title, icon, children }: { n: number; title: string; icon: ReactNode; children: ReactNode }) {
  return (
    <section className="card guide-step">
      <h2><span className="guide-n">{n}</span>{icon}{title}</h2>
      <div className="guide-body">{children}</div>
    </section>
  );
}

/** "Passwort-Manager einrichten" – Bitwarden apps with the own Vaultwarden server. */
export default function Guide() {
  const mine = detectOs();
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Startseite</a>
      <header>
        <h1>Passwort-Manager einrichten</h1>
        <p className="muted">Mit den Bitwarden-Apps und unserem eigenen Server. Einmal pro Person, dauert etwa 10 Minuten.</p>
      </header>

      <div className="guide-new card">
        <strong>Neues Gerät, Seite lädt nicht oder zeigt eine Warnung?</strong>
        <span>Dann kennt das Gerät das BCC-Zertifikat noch nicht. Im Browser genau diese Adresse öffnen (mit <b>http</b>, ohne s) und den Schritten folgen:
          <span className="mono guide-code">http://192.168.178.89</span>
          Klappt gar nichts: Das Gerät muss im Heim-WLAN sein (nicht im Gast-WLAN). Die <a href={CERT}>Zertifikat-Datei</a> darf auch per LocalSend, Kabel oder Messenger aufs Gerät – sie ist nicht geheim.</span>
      </div>
      <div className="guide-cert card">
        <div className="grow">
          <strong>BCC-Zertifikat</strong>
          <span>Brauchen Handys und iPads einmal, damit sie dem Server vertrauen.</span>
        </div>
        <a className="btn btn-primary" href={CERT}><Download size={16} /> Herunterladen</a>
      </div>

      <div className="stack" style={{ gap: 12 }}>
        <Step n={1} title="Konto anlegen (am PC)" icon={<KeyRound size={18} />}>
          <ol>
            <li><a href={VAULT} target="_blank" rel="noreferrer">{VAULT}</a> öffnen und <strong>„Konto erstellen“</strong> wählen.</li>
            <li>E-Mail: <Code>deinname@bcc.home.arpa</Code> – z. B. <Code>mia@bcc.home.arpa</Code>. Andere Adressen gehen nicht.</li>
            <li>Ein langes <strong>Master-Passwort</strong> wählen (z. B. 4–5 zufällige Wörter) – <strong>nicht die PIN</strong>.
              Gut merken: Wer es vergisst, verliert den Tresor. Niemand kann ihn wiederherstellen.</li>
          </ol>
        </Step>

        <div className="small faint" style={{ margin: "4px 2px -4px" }}>Schritt 2: App auf dem Gerät einrichten – dein Gerät ist schon aufgeklappt, die anderen lassen sich antippen.</div>
        <Fold os="android" mine={mine} n={2} title="Android-Handy" icon={<Smartphone size={18} />}>
          <ol>
            <li><strong>Zertifikat:</strong> <a href={CERT}>bcc-root-ca.crt herunterladen</a>, dann in den Einstellungen nach
              <strong> „Zertifikat“</strong> suchen → <strong>„CA-Zertifikat installieren“</strong> → Warnung bestätigen → Datei auswählen.
              <span className="faint"> (Xiaomi: Passwörter &amp; Sicherheit → Datenschutz → Verschlüsselung &amp; Anmeldedaten)</span></li>
            <li><strong>Bitwarden</strong> aus dem Play Store installieren und öffnen.</li>
            <li>Bei <strong>„Anmelden bei“</strong> auf <Code>bitwarden.com</Code> tippen → <strong>„Selbst gehostet“</strong>.</li>
            <li>Nur das erste Feld <strong>Server-URL</strong> ausfüllen: <Code>{VAULT}</Code> – alle anderen Felder
              (Web-Tresor, API, Identität, Icons, Client-Zertifikat) <strong>leer lassen</strong> → Speichern.</li>
            <li>Mit E-Mail und Master-Passwort anmelden.</li>
            <li>Bitwarden → Einstellungen → Automatisches Ausfüllen → <strong>Autofill-Dienst</strong> einschalten.</li>
          </ol>
        </Fold>

        <Fold os="windows" mine={mine} n={2} title="Windows-PC" icon={<Laptop size={18} />}>
          <ol>
            <li>Browser-Erweiterung <strong>„Bitwarden“</strong> installieren (Chrome, Edge oder Firefox) – oder die Desktop-App von bitwarden.com.</li>
            <li>Im Anmeldefenster bei <strong>„Anmelden bei“</strong> → <strong>„Selbst gehostet“</strong> → Server-URL <Code>{VAULT}</Code>, Rest leer.</li>
            <li>Firefox einmalig: <Code>about:config</Code> → <Code>security.enterprise_roots.enabled</Code> auf <strong>true</strong>.
              <span className="faint"> Zeigt der Browser beim Öffnen von {VAULT} eine Warnung, das Zertifikat oben herunterladen und doppelklicken →
              „Zertifikat installieren“ → „Vertrauenswürdige Stammzertifizierungsstellen“.</span></li>
          </ol>
        </Fold>

        <Fold os="apple" mine={mine} n={2} title="iPad / iPhone" icon={<Tablet size={18} />}>
          <ol>
            <li><a href={CERT}>Zertifikat in Safari öffnen</a> → Einstellungen → <strong>„Profil geladen“</strong> → Installieren.</li>
            <li><strong>Wichtig:</strong> Einstellungen → Allgemein → Info → ganz unten <strong>Zertifikatsvertrauenseinstellungen</strong> →
              „Caddy Local Authority“ <strong>einschalten (volles Vertrauen)</strong>. Ohne diesen Schalter geht Bitwarden nicht.</li>
            <li>Bitwarden aus dem App Store → <strong>„Selbst gehostet“</strong> → Server-URL <Code>{VAULT}</Code>, Rest leer.</li>
            <li>Fragt das iPad nach <strong>„Lokales Netzwerk“</strong>: Erlauben (sonst Einstellungen → Bitwarden → Lokales Netzwerk einschalten).</li>
          </ol>
        </Fold>

        <Step n={3} title="Gemeinsame Familien-Passwörter" icon={<Users size={18} />}>
          <ol>
            <li>Auf <a href={VAULT} target="_blank" rel="noreferrer">{VAULT}</a> links <strong>„+ Neue Organisation“</strong> → Name „Familie“, kostenlos.</li>
            <li>Unter <strong>Mitglieder</strong> die anderen einladen (<Code>name@bcc.home.arpa</Code>).</li>
            <li>Gemeinsame Einträge (WLAN, Streaming, Router …) in die Organisation verschieben.</li>
          </ol>
        </Step>

        <section className="card guide-step">
          <h2>Gut zu wissen</h2>
          <ul>
            <li>Unterwegs ohne VPN funktioniert Bitwarden trotzdem – der Tresor liegt verschlüsselt auf dem Gerät. Neue Einträge gleichen sich zu Hause oder mit VPN ab.</li>
            <li><strong>„Server nicht erreichbar“</strong>: Heim-WLAN oder VPN einschalten.</li>
            <li><strong>Zertifikatsfehler</strong>: Das BCC-Zertifikat fehlt auf dem Gerät (oben herunterladen).</li>
            <li><strong>„Konto nicht gefunden“</strong>: Konto zuerst am PC anlegen (Schritt 1) – in der App geht das nicht.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
