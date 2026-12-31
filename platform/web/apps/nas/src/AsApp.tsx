/* "Als App einrichten" in the account menu on iPads and iPhones: how to put this page on the home screen. */
import { Share } from "lucide-react";
import { Button, Dialog } from "@ui/components";
import { isIpad } from "@ui/app";

export function AsAppDialog({ open, onClose }: { open: boolean; onClose: () => void }) {
  const dev = isIpad() ? "iPad" : "iPhone";
  return (
    <Dialog open={open} onClose={onClose} title={`Als App auf dem ${dev}`} footer={<Button variant="primary" onClick={onClose}>Verstanden</Button>}>
      <p style={{ marginTop: 0 }}>Dann öffnet sich das NAS wie eine App, ohne Adresszeile und mit eigenem Symbol.</p>
      <ol className="as-app">
        <li>Tippe in Safari auf <strong>Teilen</strong> <Share size={17} aria-hidden="true" />.{!isIpad() && " Das steckt je nach Einstellung im Menü neben der Adresszeile."}</li>
        <li>Tippe auf <strong>„Zum Home-Bildschirm“</strong>. Falls das fehlt, zuerst auf <strong>„Mehr anzeigen“</strong>.</li>
        <li>Lass <strong>„Als Web-App öffnen“</strong> an und tippe auf <strong>„Hinzufügen“</strong>.</li>
        <li>Öffne die neue App <strong>„BCC“</strong> und gib sie einmal frei, so wie Safari beim ersten Mal.</li>
      </ol>
    </Dialog>
  );
}
