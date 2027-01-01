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
      <button type="button" className="btn btn-primary" aria-label={label} onClick={() => void copy()}>{done ? <Check size={16} /> : <Copy size={16} />}<span role="status">{done ? "Copied" : "Copy"}</span></button>
    </div>
  );
}

/** "#linux": the own programs with one command each. */
export default function Linux() {
  const apps = useOwnApps(), list = (apps ?? []).filter((a) => a.platforms.linux);
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Start page</a>
      <header>
        <h1>Programs for Linux</h1>
        <p className="muted">Copy the command, paste it into a terminal, press Enter. Then type your password and confirm questions with Enter.</p>
      </header>

      <div className="stack" style={{ gap: 12 }}>
        {apps && !list.length && <section className="card guide-step"><p className="guide-note">There is no program for Linux here at the moment.</p></section>}
        {list.map((a) => {
          const b = a.platforms.linux!, cmd = command(b), distro = b.kind && FOR[b.kind];
          return (
            <section className="card guide-step" key={a.id}>
              <h2><Package size={18} />{a.name}</h2>
              <p className="guide-note">Version {b.version}{distro && ` · for ${distro}`}</p>
              {cmd ? <Command text={cmd} label={`Copy the command for ${a.name}`} />
                : <div className="guide-do"><a className="btn btn-primary" href={b.url} download><Download size={16} /> Download</a></div>}
              {cmd && <a className="guide-only small" href={b.url} download>Download only the file</a>}
            </section>
          );
        })}

        <section className="card guide-step">
          <h2><ShieldCheck size={18} />curl reports a problem with the certificate?</h2>
          <p className="guide-note">Then your PC does not know the certificate of your server yet. Run this command once, then the one from above again:</p>
          <Command label="Copy the command for the certificate" text={`curl -fo /tmp/bcc-root-ca.crt http://${location.hostname}${CERT} && sudo trust anchor --store /tmp/bcc-root-ca.crt`} />
          <p className="guide-note">On Debian, Ubuntu and Mint: put the file <a href={CERT}>bcc-root-ca.crt</a> into <Code>/usr/local/share/ca-certificates</Code> and run <Code>sudo update-ca-certificates</Code>.</p>
        </section>

        <section className="card guide-step">
          <h2>Good to know</h2>
          <ul>
            <li><strong>New version:</strong> This page always shows the command for the newest one. Copy and run it again, your settings stay.</li>
            <li>The download works at home, and elsewhere with a VPN.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
