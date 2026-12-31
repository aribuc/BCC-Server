/** Settings: "Erinnerungen auf diesem Gerät". One switch, a plain sentence for every state, and a reminder to try it out. */
import { useCallback, useEffect, useRef, useState } from "react";
import { BellRing, SquarePlus } from "lucide-react";
import { Button } from "@ui/components";
import { isApple, isIpad } from "@ui/app";
import { newId } from "../e2e/crypto";
import { hiddenHere, lookAfter, who } from "./live";
import * as push from "./push";
import type { Way } from "./push";

const dev = push.device();
/** Why it does not work here, and what to do about it. */
const WHY: Record<Exclude<Way, "on" | "off">, string> = {
  home: `Auf dem ${dev} geht das nur in der App auf dem Home-Bildschirm, nicht in Safari.`,
  old: `Dafür braucht das ${dev} ${isIpad() ? "iPadOS" : "iOS"} 16.4 oder neuer. Das Update steht in den Einstellungen unter „Allgemein“.`,
  no: "Dieser Browser kann das nicht. Mit Firefox, Chrome oder Edge geht es.",
  denied: isApple()
    ? `Mitteilungen sind ausgeschaltet. So geht es wieder: Öffne die Einstellungen vom ${dev}, tippe auf „Mitteilungen“ und dann auf „BCC“. Schalte dort „Mitteilungen erlauben“ ein.`
    : "Dieser Browser darf keine Mitteilungen zeigen. So geht es wieder: Klicke links neben der Adresse auf das kleine Symbol, erlaube „Benachrichtigungen“ und lade die Seite neu.",
};
type Note = { tone: "bad" | "ok" | "wait"; text: string };

/** `onHow`: explain how the site becomes an app on the home screen. */
export function DeviceReminders({ onHow }: { onHow: () => void }) {
  const [way, setWay] = useState<Way | null>(null);
  const [busy, setBusy] = useState<"switch" | "probe" | null>(null);
  const [note, setNote] = useState<Note | null>(null);
  const waiting = useRef("");
  const look = useCallback(async () => {
    const w = who(), now = w ? await push.way(w.me) : null;
    setWay(now);
    return now;
  }, []);

  useEffect(() => {
    void look();
    // back from the settings of the device, where it may have been allowed or refused
    const wake = () => { if (!document.hidden) void look(); };
    const shown = (e: MessageEvent) => {
      if (e.data?.type !== "bcc-push-shown" || e.data.id !== waiting.current) return;
      waiting.current = "";
      setNote({ tone: "ok", text: "Angekommen. Siehst du sie nicht? Dann ist vielleicht „Nicht stören“ an." });
    };
    document.addEventListener("visibilitychange", wake);
    window.addEventListener("focus", wake);
    navigator.serviceWorker?.addEventListener("message", shown);
    return () => { document.removeEventListener("visibilitychange", wake); window.removeEventListener("focus", wake); navigator.serviceWorker?.removeEventListener("message", shown); waiting.current = ""; };
  }, [look]);
  useEffect(() => {
    if (way !== "on") return;
    let here = true;
    void lookAfter(true).then(push.trouble).then((t) => { if (here && t) setNote({ tone: "bad", text: `Das Schicken hat zuletzt nicht geklappt (${t}). Der Server versucht es weiter.` }); }).catch(() => {});
    return () => { here = false; };
  }, [way]);

  const run = async (what: "switch" | "probe", f: () => Promise<unknown>) => {
    setBusy(what); setNote(null); waiting.current = "";
    let failed = "";
    try { await f(); } catch (e) { failed = (e as Error).message; }
    if ((await look()) !== "denied" && failed) setNote({ tone: "bad", text: failed });      // refused: the text for that says more
    setBusy(null);
  };
  const turn = (on: boolean) => run("switch", async () => { const w = who(); if (w) await (on ? push.switchOn(w, hiddenHere()) : push.switchOff()); });
  const probe = () => run("probe", async () => {
    const id = waiting.current = newId();
    await push.probe(who()!, hiddenHere(), id);
    if (waiting.current !== id) return;                    // it was quicker than the answer
    setNote({ tone: "wait", text: "Unterwegs …" });
    setTimeout(() => { if (waiting.current === id) setNote({ tone: "wait", text: `Noch nicht da. Hat das ${dev} Internet? Manchmal dauert es eine Minute.` }); }, 15_000);
  });

  if (!way) return null;
  const can = way === "on" || way === "off";
  // all of them lie in the same place and only one can be seen: the button below stays where it is
  const text = (t: string, seen: boolean) => <p className={seen ? "" : "gone"}>{t}</p>;
  return (
    <section className="cal-ring">
      <label className={`cal-switch ${can ? "" : "off"}`}>
        <span>Erinnerungen auf diesem Gerät</span>
        <input type="checkbox" role="switch" checked={way === "on"} disabled={!can || busy !== null} onChange={(e) => turn(e.target.checked)} /><i />
      </label>
      <div>
        {can ? <>
          {text(`Schalte sie ein, dann meldet sich dieses ${dev} zur Erinnerungszeit, auch wenn der Kalender zu ist.`, !note && way === "off")}
          {text(`Dieses ${dev} meldet sich, auch wenn der Kalender zu ist. Neue Termine kommen dazu, sobald dein Handy mit der Kalender-App sie hat oder du den Kalender hier öffnest.`, !note && way === "on")}
        </> : text(WHY[way], !note)}
        <p role="status" className={note?.tone}>{note?.text}</p>
      </div>
      {way === "home" && <Button icon={<SquarePlus size={18} />} onClick={onHow}>So richtest du die App ein</Button>}
      {can && <Button icon={<BellRing size={18} />} loading={busy === "probe"} disabled={busy !== null || way === "off"} onClick={probe}>Probe-Erinnerung schicken</Button>}
    </section>
  );
}
