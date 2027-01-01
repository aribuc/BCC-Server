import { ArrowLeft, Router, Smartphone, UserRound } from "lucide-react";
import { Step } from "./Guide";

/** "#unterwegs": reaching the server away from home through the FRITZ!Box VPN (menu names as in FRITZ!OS 8.20). */
export default function Unterwegs() {
  return (
    <div className="home guide">
      <a className="guide-back" href="#"><ArrowLeft size={16} /> Start page</a>
      <header>
        <h1>Reach the server when you are away</h1>
        <p className="muted">Your server cannot be reached from the internet, on purpose. With the VPN of your router your phone is connected
          as if you were at home. These steps are for a FRITZ!Box and take about 10 minutes.</p>
      </header>

      <div className="stack" style={{ gap: 12 }}>
        <Step n={1} title="Create a MyFRITZ! account" icon={<UserRound size={18} />}>
          <p className="guide-note">Only needed once. It lets your phone find the FRITZ!Box from anywhere. If there is an account already, go on with step 2.</p>
          <ol>
            <li>At home, open <strong>http://fritz.box</strong> in the browser and sign in.</li>
            <li><strong>Internet → MyFRITZ! Account</strong>: enter your email address and click “Apply”.</li>
            <li>In the email you then get, click <strong>“Register Your FRITZ!Box”</strong>.</li>
          </ol>
        </Step>

        <Step n={2} title="Add a connection in the FRITZ!Box" icon={<Router size={18} />}>
          <ol>
            <li>Open <strong>Internet → Permit Access → VPN (WireGuard)</strong> and click <strong>“Add WireGuard Connection”</strong>.</li>
            <li>Choose <strong>“Connect a single device”</strong> and enter a name, for example “Anna's phone”.</li>
            <li>You may have to confirm this at the FRITZ!Box. It then shows a <strong>QR code</strong>. Leave it open.</li>
          </ol>
          <p className="guide-note">Every device needs a connection of its own. Do not pass the QR code on: whoever has it gets into your home network.</p>
        </Step>

        <Step n={3} title="Scan it with the phone" icon={<Smartphone size={18} />}>
          <ul>
            <li><strong>Android with the BCC app:</strong> tap your account at the top of the app, then open the <strong>VPN entry and scan the QR code</strong>.
              From then on the VPN turns on by itself with mobile data.</li>
            <li><strong>iPhone and iPad:</strong> get the app <strong>“WireGuard”</strong> from the App Store, tap <strong>+</strong>,
              then <strong>“Create from QR code”</strong>. Turn the connection on there when you are away.</li>
          </ul>
        </Step>

        <section className="card guide-step">
          <h2>It does not work?</h2>
          <ul>
            <li><strong>In another Wi-Fi:</strong> It does not work there if that network uses the same addresses as yours at home. Almost every other
              FRITZ!Box does. Switch to mobile data then.</li>
            <li><strong>“VPN (WireGuard)” is missing:</strong> Look under “System → Update” in the FRITZ!Box. The FRITZ!Box 6490 Cable and 6590 Cable cannot do it.</li>
            <li><strong>At night:</strong> With night mode on, the server sleeps.</li>
            <li><strong>Another router:</strong> Look for “WireGuard” in its manual. The QR code then works the same way.</li>
          </ul>
        </section>
      </div>
    </div>
  );
}
