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
 * .crx, also for files a page hands over). Only what a person saves with "Save link as …" stays a file, and that it takes. */
function Save({ url }: { url: string }) {
  const [clicked, setClicked] = useState(false);
  return (
    <span className="guide-do">
      <a className="btn btn-primary" href={url} onClick={(e) => { e.preventDefault(); setClicked(true); }}><Puzzle size={16} /> BCC Browser-Sync</a>
      {clicked && <span role="status">Please use the <strong>right</strong> mouse button.</span>}
    </span>
  );
}

/** "#erweiterung": setup of the browser extension (browsers do not install it by a click from here). Once: it updates itself. */
export default function Extension() {
  const os = detectOs();
  const [byHand] = useState(onlyStore);
const mine = os === "mac" || os === "linux" ? "windows" : os; // the PC steps are the same on Windows, Mac and Linux
  const apps = useOwnApps();
  const app = apps?.find((a) => a.platforms.browser);
  const build = app?.platforms.browser, fox = app?.platforms.firefox;
  const way = fox && /Firefox/.test(navigator.userAgent) ? "firefox" : byHand ? "store" : "drag"; // which of the three ways on a PC is open at first
  const none = apps && !build?.crx ? <span className="faint">There is no download here at the moment.</span> : null;
  const signIn = <>A page opens. Sign in there with your <strong>NAS name and PIN</strong> and approve the browser once, the page guides you through it.</>;
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Start page</a>
      <header>
        <h1>{app?.name ?? "Browser extension"}</h1>
        <p className="muted">Bookmarks, history and open tabs on PC and phone, encrypted through your own NAS. Set it up once, new versions then arrive by themselves.</p>
      </header>

      <div className="stack" style={{ gap: 12 }}>
        <Fold os={way === "drag" ? "windows" : "mac"} mine={mine} title="On a PC" icon={<Laptop size={18} />}>
          <p className="guide-note">With Helium, Chromium, Brave or Vivaldi.</p>
          <ol>
            <li>Click this button with the <strong>right mouse button</strong>, choose <strong>“Save link as …”</strong> and save it. {none ?? (build?.crx && <Save url={build.crx} />)}</li>
            <li>Open this address in a new tab: <CopyCode text={LIST} /> Turn on <strong>Developer mode</strong> at the top right.</li>
            <li>Click the arrow <Download size={16} aria-hidden="true" className="guide-ico" /> at the top right of the browser and <strong>drag the file onto the page</strong>. Then click <strong>“Add extension”</strong>.
              <span className="faint"> Dragging it from the “Downloads” folder works as well.</span></li>
            <li>{signIn}</li>
          </ol>
          <p className="guide-note">You can turn Developer mode off again afterwards.</p>
        </Fold>

        <Fold os="android" mine={mine} title="Android phone" icon={<Smartphone size={18} />}>
          <ol>
            <li>Install the browser <strong><a href={TITANIUM} target="_blank" rel="noreferrer">Titanium</a></strong> from the Play Store. Chrome and Firefox cannot do this on phones.</li>
            <li><strong>Certificate</strong> (once per phone, the password manager uses the same one): <a href={CERT}>download bcc-root-ca.crt</a>, then search the phone settings for
              <strong> “certificate”</strong> → <strong>“Install a CA certificate”</strong> → choose the file.
              <span className="faint"> (Xiaomi: Passwords &amp; security → Privacy → Encryption &amp; credentials)</span></li>
            <li>Open this page <strong>in Titanium</strong> (<Code>https://192.168.178.89</Code>, with <strong>https</strong>) and download the file here. <strong>Do not unpack it.</strong>
              {none ?? (build?.android && <div className="guide-do"><a className="btn btn-primary" href={build.android} download><Download size={16} /> Download</a></div>)}</li>
            <li>In the Titanium menu go to <strong>Extensions</strong> → <strong>Titanium</strong> → <strong>Options</strong>.</li>
            <li>At <strong>“Install from file”</strong> tap <strong>“Set”</strong> and choose the file. Then tap <strong>“Go”</strong> and confirm.</li>
            <li>{signIn}<span className="faint"> No page opens? Extensions → BCC Browser-Sync → “Set up”.</span></li>
          </ol>
          <p className="guide-note">If a new version does not arrive by itself, the window of the extension offers to install it. One tap is enough.</p>
        </Fold>

        <Fold os={way === "store" ? "windows" : "mac"} mine={mine} title="Chrome or Edge on a PC" icon={<Puzzle size={18} />}>
          <p className="guide-note">These two only keep extensions from their own store, so it is loaded by hand here.</p>
          <ol>
            <li>Download the ZIP file and unpack it. It contains the folder <Code>BCC-Browser-Sync</Code>.
              {none ?? (build && <div className="guide-do"><a className="btn btn-primary" href={build.url} download><Download size={16} /> Download</a></div>)}</li>
            <li>Put the folder in a <strong>permanent place</strong>, for example in “Documents”. The browser keeps needing it.</li>
            <li>Open this address in a new tab: <CopyCode text={LIST} /> Turn on <strong>Developer mode</strong> (it has to stay on), click <strong>“Load unpacked”</strong> and choose the folder.</li>
            <li>{signIn}</li>
          </ol>
          <p className="guide-note"><strong>New version:</strong> The extension tells you in its window. Then download the ZIP file again, replace the contents of the folder and click “Reload” at the extension on the page from before. You stay signed in.</p>
        </Fold>

        {fox && <Fold os={way === "firefox" ? "windows" : "mac"} mine={mine} title="Firefox on a PC" icon={<Flame size={18} />}>
          <ol>
            <li>Open this page in Firefox, click here and confirm the questions.
              <div className="guide-do"><a className="btn btn-primary" href={fox.url}><Download size={16} /> Install</a></div></li>
            <li>{signIn}</li>
          </ol>
        </Fold>}

        <section className="card guide-step">
          <h2>Good to know</h2>
          <ul>
            <li><strong>Still on the old one (up to 1.1)?</strong> Install the new one and sign in first, then remove the old one. Bookmarks and tabs stay as they are.</li>
            <li>It syncs whenever the NAS can be reached: at home, or elsewhere with a VPN. The BCC app has one for phones.</li>
            <li>When it starts, the browser opens the tabs of your other devices in the background. If you don't want that, turn it off in the settings of the extension.</li>
            <li>If the browser shows a warning on the pages of your server, the <a href={CERT}>BCC certificate</a> is missing on the device.</li>
            <li>It does not work with {fox ? "" : "Firefox, "}iPhone and iPad{fox ? "" : " yet"}.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
