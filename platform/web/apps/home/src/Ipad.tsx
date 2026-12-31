import { ArrowLeft, Share, ShieldCheck, Smartphone, SquarePlus } from "lucide-react";
import { CERT, Step } from "./Guide";
import { NAS_URL } from "./urls";

/** "#ipad": the NAS site as an app on the home screen of an iPad or iPhone. */
export default function Ipad() {
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Startseite</a>
      <header>
        <h1>NAS als App auf iPad und iPhone</h1>
        <p className="muted">Dateien, Fotos und Kalender mit eigenem Symbol und ohne Adresszeile. Dauert etwa 5 Minuten.</p>
      </header>

      <div className="stack" style={{ gap: 12 }}>
        <Step n={1} title="Zertifikat installieren" icon={<ShieldCheck size={18} />}>
          <p className="guide-note">Nur einmal pro Gerät. Für den Passwort-Manager ist es dasselbe, dann kannst du gleich zu Schritt 2.</p>
          <ol>
            <li><a href={CERT}>Zertifikat in Safari öffnen</a> und das Laden erlauben.</li>
            <li>Einstellungen → <strong>„Profil geladen“</strong> → Installieren.</li>
            <li>Einstellungen → Allgemein → Info → ganz unten <strong>Zertifikatsvertrauenseinstellungen</strong> → „Caddy Local Authority“ <strong>einschalten</strong>.</li>
          </ol>
        </Step>

        <Step n={2} title="Auf den Home-Bildschirm legen" icon={<SquarePlus size={18} />}>
          <ol>
            <li>Das NAS <strong>in Safari</strong> öffnen: <a href={NAS_URL}>{NAS_URL}</a>. Anmelden musst du dich dort noch nicht.</li>
            <li>Auf <strong>Teilen</strong> <Share size={16} aria-hidden="true" className="guide-ico" /> tippen, dann auf <strong>„Zum Home-Bildschirm“</strong>.
              <span className="faint"> Fehlt der Eintrag, zuerst auf „Mehr anzeigen“ tippen. Am iPhone steckt „Teilen“ je nach Einstellung im Menü neben der Adresszeile.</span></li>
            <li><strong>„Als Web-App öffnen“</strong> eingeschaltet lassen und auf <strong>„Hinzufügen“</strong> tippen.</li>
          </ol>
        </Step>

        <Step n={3} title="Anmelden und freigeben" icon={<Smartphone size={18} />}>
          <ol>
            <li>Die neue App <strong>„BCC“</strong> öffnen und mit deinem <strong>Namen und deiner PIN vom NAS</strong> anmelden.</li>
            <li>Das Gerät einmal freigeben, die App führt dich durch: mit der BCC-App auf dem Handy oder mit deinem Wiederherstellungscode.</li>
          </ol>
        </Step>

        <section className="card guide-step">
          <h2>Gut zu wissen</h2>
          <ul>
            <li><strong>Sichern:</strong> „Herunterladen“ öffnet das Teilen-Menü. Dort findest du „Bild sichern“ und „In Dateien sichern“. Dateien über 700 MB lädst du besser in Safari.</li>
            <li><strong>Erinnerungen:</strong> Damit sich das Gerät bei Terminen meldet, tippe im Kalender auf das Zahnrad und schalte „Erinnerungen auf diesem Gerät“ ein.</li>
            <li><strong>Server aus:</strong> Die App sagt es dir und macht von selbst weiter, sobald er wieder da ist.</li>
            <li><strong>Unterwegs</strong> brauchst du auf dem Gerät das VPN deiner FRITZ!Box: <a href="#unterwegs">so geht es</a>.</li>
            <li><strong>Neue Versionen</strong> kommen von allein. Hängt einmal etwas: oben rechts auf dein Bild tippen, dann „Neu laden“.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
