/* "Als App einrichten" in the account menu on iPads and iPhones: how to put this page on the home screen. */
import { Share } from "lucide-react";
import { Button, Dialog } from "@ui/components";
import { isIpad } from "@ui/app";

export function AsAppDialog({ open, onClose }: { open: boolean; onClose: () => void }) {
  const dev = isIpad() ? "iPad" : "iPhone";
  return (
    <Dialog open={open} onClose={onClose} title={`As an app on the ${dev}`} footer={<Button variant="primary" onClick={onClose}>Got it</Button>}>
      <p style={{ marginTop: 0 }}>Then the server opens like an app, without an address bar and with its own icon.</p>
      <ol className="as-app">
        <li>In Safari, tap <strong>Share</strong> <Share size={17} aria-hidden="true" />.{!isIpad() && " Depending on your settings it is in the menu next to the address bar."}</li>
        <li>Tap <strong>“Add to Home Screen”</strong>. If it is missing, first tap <strong>“View More”</strong>.</li>
        <li>Leave <strong>“Open as Web App”</strong> switched on and tap <strong>“Add”</strong>.</li>
        <li>Open the new app <strong>“BCC”</strong> and approve it once, like Safari the first time.</li>
      </ol>
    </Dialog>
  );
}
