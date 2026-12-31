import { useState } from "react";
import { ArrowLeft, Download, Flame, Laptop, Puzzle, Smartphone } from "lucide-react";
import { useOwnApps } from "./apps";
import { CERT, Code, CopyCode, Fold, detectOs } from "./Guide";

/** Android browser that takes extensions from a file (Chrome and Firefox do not on phones). */
const TITANIUM = "https://play.google.com/store/apps/details?id=io.github.jqssun.helium";
const LIST = "chrome://extensions";

/** Chrome and Edge on Windows and Mac only keep packed extensions from their own stores. */
function onlyStore() {
  const brands = (navigator as unknown as { userAgentData?: { brands: { brand: string }[] } }).userAgentData?.brands ?? [];
  return !/Linux/.test(navigator.userAgent) && brands.some((b) => /Google Chrome|Microsoft Edge/.test(b.brand));
}

/** A click on a package makes the browser install it at once, and refuse it because it is not from a store (it goes by the ending
 * .crx, also for files a page hands over). Only what a person saves with "Link speichern unter …" stays a file, and that it takes. */
function Save({ url }: { url: string }) {
  const [clicked, setClicked] = useState(false);
  return (
    <span className="guide-do">
      <a className="btn btn-primary" href={url} onClick={(e) => { e.preventDefault(); setClicked(true); }}><Puzzle size={16} /> BCC Browser-Sync</a>
      {clicked && <span role="status">Bitte mit der <strong>rechten</strong> Maustaste.</span>}
    </span>
  );
}

/** "#erweiterung": setup of the browser extension (browsers do not install it by a click from here). Once: it updates itself. */
export default function Extension() {
  const os = detectOs();
  const [byHand] = useState(onlyStore);
  const mine = os === "other" ? "windows" : os; // the PC steps are the same on Windows and Linux
  const apps = useOwnApps();
  const app = apps?.find((a) => a.platforms.browser);
  const build = app?.platforms.browser, fox = app?.platforms.firefox;
  const way = fox && /Firefox/.test(navigator.userAgent) ? "firefox" : byHand ? "store" : "drag"; // which of the three ways on a PC is open at first
  const none = apps && !build?.crx ? <span className="faint">Gerade gibt es hier keinen Download.</span> : null;
  const signIn = <>Es öffnet sich eine Seite. Dort mit deinem <strong>Namen und deiner PIN vom NAS</strong> anmelden und den Browser einmal freigeben, die Seite führt dich durch.</>;
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Startseite</a>
      <header>
        <h1>{app?.name ?? "Browser-Erweiterung"}</h1>
        <p className="muted">Lesezeichen, Verlauf und offene Tabs auf PC und Handy, verschlüsselt über unser NAS. Einmal einrichten, neue Versionen kommen danach von allein.</p>
      </header>

      <div className="stack" style={{ gap: 12 }}>
        <Fold os={way === "drag" ? "windows" : "other"} mine={mine} title="Am PC" icon={<Laptop size={18} />}>
          <p className="guide-note">Mit Helium, Chromium, Brave oder Vivaldi.</p>
          <ol>
            <li>Diesen Knopf mit der <strong>rechten Maustaste</strong> anklicken, <strong>„Link speichern unter …“</strong> wählen und speichern. {none ?? (build?.crx && <Save url={build.crx} />)}</li>
            <li>In einem neuen Tab diese Adresse öffnen: <CopyCode text={LIST} /> Dort oben rechts den <strong>Entwicklermodus</strong> einschalten.</li>
            <li>Oben rechts im Browser auf den Pfeil <Download size={16} aria-hidden="true" className="guide-ico" /> klicken und die Datei von dort <strong>mit der Maus auf die Seite ziehen</strong>. Dann auf <strong>„Erweiterung hinzufügen“</strong> klicken.
              <span className="faint"> Aus dem Ordner „Downloads“ geht es genauso.</span></li>
            <li>{signIn}</li>
          </ol>
          <p className="guide-note">Den Entwicklermodus kannst du danach wieder ausschalten.</p>
        </Fold>

        <Fold os="android" mine={mine} title="Android-Handy" icon={<Smartphone size={18} />}>
          <ol>
            <li>Den Browser <strong><a href={TITANIUM} target="_blank" rel="noreferrer">Titanium</a></strong> aus dem Play Store installieren. Chrome und Firefox können das auf dem Handy nicht.</li>
            <li><strong>Zertifikat</strong> (nur einmal pro Handy, für den Passwort-Manager ist es dasselbe): <a href={CERT}>bcc-root-ca.crt herunterladen</a>, dann in den Handy-Einstellungen nach
              <strong> „Zertifikat“</strong> suchen → <strong>„CA-Zertifikat installieren“</strong> → Datei auswählen.
              <span className="faint"> (Xiaomi: Passwörter &amp; Sicherheit → Datenschutz → Verschlüsselung &amp; Anmeldedaten)</span></li>
            <li>Diese Seite <strong>in Titanium</strong> öffnen (<Code>https://192.168.178.89</Code>, mit <strong>https</strong>) und hier die Datei herunterladen. <strong>Nicht entpacken.</strong>
              {none ?? (build?.android && <div className="guide-do"><a className="btn btn-primary" href={build.android} download><Download size={16} /> Herunterladen</a></div>)}</li>
            <li>In Titanium im Menü auf <strong>Erweiterungen</strong> → <strong>Titanium</strong> → <strong>Optionen</strong> gehen.</li>
            <li>Bei <strong>„Install from file“</strong> auf <strong>„Set“</strong> tippen und die Datei auswählen. Dann auf <strong>„Go“</strong> tippen und die Nachfrage bestätigen.</li>
            <li>{signIn}<span className="faint"> Kommt keine Seite: Erweiterungen → BCC Browser-Sync → „Einrichten“.</span></li>
          </ol>
          <p className="guide-note">Kommt eine neue Version einmal nicht von allein, steht im Fenster der Erweiterung „installieren“. Einmal antippen genügt.</p>
        </Fold>

        <Fold os={way === "store" ? "windows" : "other"} mine={mine} title="Chrome oder Edge am PC" icon={<Puzzle size={18} />}>
          <p className="guide-note">Diese beiden behalten nur Erweiterungen aus ihrem eigenen Store. Deshalb wird sie hier von Hand geladen.</p>
          <ol>
            <li>Die ZIP-Datei herunterladen und entpacken. Darin liegt der Ordner <Code>BCC-Browser-Sync</Code>.
              {none ?? (build && <div className="guide-do"><a className="btn btn-primary" href={build.url} download><Download size={16} /> Herunterladen</a></div>)}</li>
            <li>Den Ordner an einen <strong>festen Platz</strong> legen, zum Beispiel in „Dokumente“. Der Browser braucht ihn dauerhaft.</li>
            <li>In einem neuen Tab diese Adresse öffnen: <CopyCode text={LIST} /> Dort den <strong>Entwicklermodus</strong> einschalten (er muss an bleiben), auf <strong>„Entpackte Erweiterung laden“</strong> klicken und den Ordner auswählen.</li>
            <li>{signIn}</li>
          </ol>
          <p className="guide-note"><strong>Neue Version:</strong> Die Erweiterung sagt dir in ihrem Fenster Bescheid. Dann die ZIP-Datei neu herunterladen, den Inhalt des Ordners ersetzen und auf der Seite von eben bei der Erweiterung auf „Neu laden“ klicken. Du bleibst angemeldet.</p>
        </Fold>

        {fox && <Fold os={way === "firefox" ? "windows" : "other"} mine={mine} title="Firefox am PC" icon={<Flame size={18} />}>
          <ol>
            <li>Diese Seite in Firefox öffnen, hier klicken und die Nachfragen bestätigen.
              <div className="guide-do"><a className="btn btn-primary" href={fox.url}><Download size={16} /> Installieren</a></div></li>
            <li>{signIn}</li>
          </ol>
        </Fold>}

        <section className="card guide-step">
          <h2>Gut zu wissen</h2>
          <ul>
            <li><strong>Du hast noch die alte Fassung (bis 1.1)?</strong> Zuerst die neue installieren und anmelden, danach die alte entfernen. Lesezeichen und Tabs bleiben, wie sie sind.</li>
            <li>Abgeglichen wird, sobald das NAS erreichbar ist: zu Hause oder unterwegs mit VPN. Das VPN fürs Handy steckt in der BCC-App.</li>
            <li>Beim Start öffnet der Browser die Tabs deiner anderen Geräte im Hintergrund. Wer das nicht möchte, schaltet in den Einstellungen der Erweiterung <strong>„Tabs der anderen Geräte öffnen“</strong> aus.</li>
            <li>Zeigt der Browser bei unseren Seiten eine Warnung, fehlt das <a href={CERT}>BCC-Zertifikat</a> auf dem Gerät.</li>
            <li>Mit {fox ? "" : "Firefox, "}iPhone und iPad geht es {fox ? "" : "noch "}nicht.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
