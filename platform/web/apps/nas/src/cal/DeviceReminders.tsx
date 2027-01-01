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
  home: `On the ${dev} this only works in the app on the Home Screen, not in Safari.`,
  old: `The ${dev} needs ${isIpad() ? "iPadOS" : "iOS"} 16.4 or newer for this. The update is in the Settings under “General”.`,
  no: "This browser cannot do that. It works with Firefox, Chrome or Edge.",
  denied: isApple()
    ? `Notifications are switched off. This is how to get them back: open the Settings of the ${dev}, tap “Notifications” and then “BCC”. Switch on “Allow Notifications” there.`
    : "This browser is not allowed to show notifications. This is how to get them back: click the small icon to the left of the address, allow “Notifications” and reload the page.",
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
      setNote({ tone: "ok", text: "Arrived. You don't see it? Then maybe “Do not disturb” is on." });
    };
    document.addEventListener("visibilitychange", wake);
    window.addEventListener("focus", wake);
    navigator.serviceWorker?.addEventListener("message", shown);
    return () => { document.removeEventListener("visibilitychange", wake); window.removeEventListener("focus", wake); navigator.serviceWorker?.removeEventListener("message", shown); waiting.current = ""; };
  }, [look]);
  useEffect(() => {
    if (way !== "on") return;
    let here = true;
    void lookAfter(true).then(push.trouble).then((t) => { if (here && t) setNote({ tone: "bad", text: `Sending did not work the last time (${t}). The server keeps trying.` }); }).catch(() => {});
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
    setNote({ tone: "wait", text: "On its way …" });
    setTimeout(() => { if (waiting.current === id) setNote({ tone: "wait", text: `Not here yet. Does the ${dev} have internet? Sometimes it takes a minute.` }); }, 15_000);
  });

  if (!way) return null;
  const can = way === "on" || way === "off";
  // all of them lie in the same place and only one can be seen: the button below stays where it is
  const text = (t: string, seen: boolean) => <p className={seen ? "" : "gone"}>{t}</p>;
  return (
    <section className="cal-ring">
      <label className={`cal-switch ${can ? "" : "off"}`}>
        <span>Reminders on this device</span>
        <input type="checkbox" role="switch" checked={way === "on"} disabled={!can || busy !== null} onChange={(e) => turn(e.target.checked)} /><i />
      </label>
      <div>
        {can ? <>
          {text(`Switch them on, then this ${dev} reminds you in time, even when the calendar is closed.`, !note && way === "off")}
          {text(`This ${dev} reminds you even when the calendar is closed. New events are added as soon as your phone with the calendar app has them or you open the calendar here.`, !note && way === "on")}
        </> : text(WHY[way], !note)}
        <p role="status" className={note?.tone}>{note?.text}</p>
      </div>
      {way === "home" && <Button icon={<SquarePlus size={18} />} onClick={onHow}>How to set up the app</Button>}
      {can && <Button icon={<BellRing size={18} />} loading={busy === "probe"} disabled={busy !== null || way === "off"} onClick={probe}>Send a test reminder</Button>}
    </section>
  );
}
