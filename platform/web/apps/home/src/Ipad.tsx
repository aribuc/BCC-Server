import { ArrowLeft, Share, ShieldCheck, Smartphone, SquarePlus } from "lucide-react";
import { CERT, Step } from "./Guide";
import { NAS_URL } from "./urls";

/** "#ipad": the NAS site as an app on the home screen of an iPad or iPhone. */
export default function Ipad() {
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Start page</a>
      <header>
        <h1>The NAS as an app on iPad and iPhone</h1>
        <p className="muted">Files, photos and calendar with their own icon and without an address bar. Takes about 5 minutes.</p>
      </header>

      <div className="stack" style={{ gap: 12 }}>
        <Step n={1} title="Install the certificate" icon={<ShieldCheck size={18} />}>
          <p className="guide-note">Once per device. The password manager uses the same one: if you have it already, go on with step 2.</p>
          <ol>
            <li><a href={CERT}>Open the certificate in Safari</a> and allow the download.</li>
            <li>Settings → <strong>“Profile Downloaded”</strong> → Install.</li>
            <li>Settings → General → About → <strong>Certificate Trust Settings</strong> at the very bottom → <strong>turn on</strong> “Caddy Local Authority”.</li>
          </ol>
        </Step>

        <Step n={2} title="Add it to the Home Screen" icon={<SquarePlus size={18} />}>
          <ol>
            <li>Open the NAS <strong>in Safari</strong>: <a href={NAS_URL}>{NAS_URL}</a>. You do not have to sign in there yet.</li>
            <li>Tap <strong>Share</strong> <Share size={16} aria-hidden="true" className="guide-ico" />, then <strong>“Add to Home Screen”</strong>.
              <span className="faint"> If it is missing, tap “View More” first. On an iPhone “Share” may be in the menu next to the address bar.</span></li>
            <li>Leave <strong>“Open as Web App”</strong> on and tap <strong>“Add”</strong>.</li>
          </ol>
        </Step>

        <Step n={3} title="Sign in and approve" icon={<Smartphone size={18} />}>
          <ol>
            <li>Open the new app <strong>“BCC”</strong> and sign in with your <strong>NAS name and PIN</strong>.</li>
            <li>Approve the device once, the app guides you through it: with the BCC app on your phone or with your recovery code.</li>
          </ol>
        </Step>

        <section className="card guide-step">
          <h2>Good to know</h2>
          <ul>
            <li><strong>Saving:</strong> “Download” opens the share menu. There you find “Save Image” and “Save to Files”. Files over 700 MB are better downloaded in Safari.</li>
            <li><strong>Reminders:</strong> To be reminded of events, tap the gear in the calendar and turn on reminders for this device.</li>
            <li><strong>Server off:</strong> The app tells you and goes on by itself as soon as it is back.</li>
            <li><strong>Away from home</strong> the device needs the VPN of your router: <a href="#unterwegs">how it works</a>.</li>
            <li><strong>New versions</strong> arrive by themselves. If something hangs, tap your picture at the top right, then reload.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
