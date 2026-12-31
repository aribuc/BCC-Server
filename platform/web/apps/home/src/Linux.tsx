import { useState } from "react";
import { ArrowLeft, Check, Copy, Download, Package, ShieldCheck } from "lucide-react";
import { type AppBuild, useOwnApps } from "./apps";
import { CERT, Code } from "./Guide";

/** The line that downloads and installs a program. Paths and versions come from the server's own list (checked when published). */
function command(b: AppBuild): string | null {
  const url = location.origin + b.url, file = b.url.slice(b.url.lastIndexOf("/") + 1), app = file.slice(0, file.indexOf(`-${b.version}`));
  switch (b.kind) {
    case "pacman": {
      const to = `/tmp/${app}.pkg.tar.${file.endsWith(".zst") ? "zst" : "gz"}`;
      return `curl -fo ${to} ${url} && sudo pacman -U ${to}`;
    }
    case "pkgbuild": return `cd /tmp && curl -fO ${url} && tar xf ${file} && cd ${app}-${b.version} && makepkg -sif`;
    case "deb": return `curl -fo /tmp/${file} ${url} && sudo apt install /tmp/${file}`;
    default: return null;
  }
}
const FOR: Partial<Record<NonNullable<AppBuild["kind"]>, string>> = { pacman: "Arch, CachyOS, Manjaro", pkgbuild: "Arch, CachyOS, Manjaro", deb: "Debian, Ubuntu, Mint" };

/** A command to paste into the terminal: shown completely, copied with one tap. */
function Command({ text, label }: { text: string; label: string }) {
  const [done, setDone] = useState(false);
  const copy = async () => { try { await navigator.clipboard.writeText(text); setDone(true); setTimeout(() => setDone(false), 2000); } catch { /* not allowed: it can still be marked */ } };
  return (
    <div className="guide-cmd">
      <code>{text}</code>
      <button type="button" className="btn btn-primary" aria-label={label} onClick={() => void copy()}>{done ? <Check size={16} /> : <Copy size={16} />}<span role="status">{done ? "Kopiert" : "Kopieren"}</span></button>
    </div>
  );
}

/** "#linux": the own programs with one command each. */
export default function Linux() {
  const apps = useOwnApps(), list = (apps ?? []).filter((a) => a.platforms.linux);
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Startseite</a>
      <header>
        <h1>Programme für Linux</h1>
        <p className="muted">Befehl kopieren, in ein Terminal einfügen, Enter. Dann dein Passwort eintippen und Fragen mit Enter bestätigen.</p>
      </header>

      <div className="stack" style={{ gap: 12 }}>
        {apps && !list.length && <section className="card guide-step"><p className="guide-note">Gerade gibt es hier kein Programm für Linux.</p></section>}
        {list.map((a) => {
          const b = a.platforms.linux!, cmd = command(b), distro = b.kind && FOR[b.kind];
          return (
            <section className="card guide-step" key={a.id}>
              <h2><Package size={18} />{a.name}</h2>
              <p className="guide-note">Version {b.version}{distro && ` · für ${distro}`}</p>
              {cmd ? <Command text={cmd} label={`Befehl für ${a.name} kopieren`} />
                : <div className="guide-do"><a className="btn btn-primary" href={b.url} download><Download size={16} /> Herunterladen</a></div>}
              {cmd && <a className="guide-only small" href={b.url} download>Nur die Datei herunterladen</a>}
            </section>
          );
        })}

        <section className="card guide-step">
          <h2><ShieldCheck size={18} />curl meldet ein Problem mit dem Zertifikat?</h2>
          <p className="guide-note">Dann kennt dein PC unser Zertifikat noch nicht. Einmal diesen Befehl ausführen, danach den von oben noch mal:</p>
          <Command label="Befehl für das Zertifikat kopieren" text={`curl -fo /tmp/bcc-root-ca.crt http://${location.hostname}${CERT} && sudo trust anchor --store /tmp/bcc-root-ca.crt`} />
          <p className="guide-note">Unter Debian, Ubuntu und Mint: die Datei <a href={CERT}>bcc-root-ca.crt</a> nach <Code>/usr/local/share/ca-certificates</Code> legen und <Code>sudo update-ca-certificates</Code> ausführen.</p>
        </section>

        <section className="card guide-step">
          <h2>Gut zu wissen</h2>
          <ul>
            <li><strong>Neue Version:</strong> Hier steht immer der Befehl für die neueste. Einfach noch mal kopieren und ausführen, Einstellungen bleiben erhalten.</li>
            <li>Der Download klappt zu Hause und unterwegs mit VPN.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
