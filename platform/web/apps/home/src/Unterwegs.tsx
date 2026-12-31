import { ArrowLeft, Router, Smartphone, UserRound } from "lucide-react";
import { Step } from "./Guide";

/** "#unterwegs": reaching the server away from home through the FRITZ!Box VPN (menu names as in FRITZ!OS 8.20). */
export default function Unterwegs() {
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Startseite</a>
      <header>
        <h1>Von unterwegs auf den Server</h1>
        <p className="muted">Dein Server ist aus dem Internet nicht erreichbar, das ist Absicht. Mit dem VPN deiner FRITZ!Box ist dein Handy
          unterwegs so verbunden, als wärst du zu Hause. Dauert etwa 10 Minuten.</p>
      </header>

      <div className="stack" style={{ gap: 12 }}>
        <Step n={1} title="MyFRITZ!-Konto anlegen" icon={<UserRound size={18} />}>
          <p className="guide-note">Nur einmal nötig. Damit findet dein Handy die FRITZ!Box von überall. Gibt es schon ein Konto, geh gleich zu Schritt 2.</p>
          <ol>
            <li>Zu Hause im Browser <strong>http://fritz.box</strong> öffnen und anmelden.</li>
            <li><strong>Internet → MyFRITZ!-Konto</strong>: E-Mail-Adresse eintragen und auf „Übernehmen“ klicken.</li>
            <li>In der E-Mail, die dann kommt, auf <strong>„Ihre FRITZ!Box registrieren“</strong> klicken.</li>
          </ol>
        </Step>

        <Step n={2} title="Zugang in der FRITZ!Box anlegen" icon={<Router size={18} />}>
          <ol>
            <li><strong>Internet → Freigaben → VPN (WireGuard)</strong> öffnen und auf <strong>„WireGuard-Verbindung hinzufügen“</strong> klicken.</li>
            <li><strong>„Einzelgerät verbinden“</strong> wählen und einen Namen eintragen, zum Beispiel „Annas Handy“.</li>
            <li>Vielleicht musst du das an der FRITZ!Box bestätigen. Danach zeigt sie einen <strong>QR-Code</strong>. Lass ihn offen.</li>
          </ol>
          <p className="guide-note">Jedes Gerät braucht einen eigenen Zugang. Gib den QR-Code nicht weiter: Wer ihn hat, kommt in dein Heimnetz.</p>
        </Step>

        <Step n={3} title="Mit dem Handy scannen" icon={<Smartphone size={18} />}>
          <ul>
            <li><strong>Android mit BCC-App:</strong> in der App oben auf dein Konto tippen, dann <strong>„Unterwegs-Zugang (VPN)“ → „QR-Code scannen“</strong>.
              Das VPN geht danach mit mobilen Daten von selbst an.</li>
            <li><strong>iPhone und iPad:</strong> die App <strong>„WireGuard“</strong> aus dem App Store laden, auf <strong>+</strong> tippen,
              dann <strong>„Aus QR-Code erstellen“</strong>. Unterwegs schaltest du den Zugang dort ein.</li>
          </ul>
        </Step>

        <section className="card guide-step">
          <h2>Klappt es nicht?</h2>
          <ul>
            <li><strong>In einem fremden WLAN:</strong> Hat es dieselben Adressen wie deins zu Hause, geht es dort nicht. Das ist bei fast jeder anderen
              FRITZ!Box so. Schalte dann auf mobile Daten um.</li>
            <li><strong>„VPN (WireGuard)“ fehlt:</strong> In der FRITZ!Box unter „System → Update“ nachsehen. Die FRITZ!Box 6490 Cable und 6590 Cable können es nicht.</li>
            <li><strong>Nachts:</strong> Mit eingeschaltetem Nachtmodus schläft der Server.</li>
            <li><strong>Anderer Router:</strong> In seiner Anleitung nach „WireGuard“ suchen. Der QR-Code geht dann genauso.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
