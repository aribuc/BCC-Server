/* What one sees while a file is fetched for the share sheet (only as an app on the iPad or iPhone, see save.ts). */
import { useEffect, useState, useSyncExternalStore } from "react";
import { Share } from "lucide-react";
import { Alert, Button, Dialog, Meter } from "@ui/components";
import { bytes } from "@ui/format";
import { LIMIT, TooBig, askedFor, fetchAll, onAsked, savedAll } from "./save";
import type { FileLink } from "./save";

type State = { s: "load"; done: number; total: number } | { s: "ready"; files: File[] } | { s: "bad"; text: string };

export function SaveSheet() {
  const asked = useSyncExternalStore(onAsked, askedFor);
  return asked ? <div className="save-sheet"><Sheet files={asked} key={asked[0].url + asked.length} /></div> : null;
}

function Sheet({ files }: { files: FileLink[] }) {
  const [st, setSt] = useState<State>({ s: "load", done: 0, total: 0 });
  const [shown, setShown] = useState(false);        // small files are there at once, no dialog for them
  const what = files.length === 1 ? `“${files[0].name}”` : `${files.length} files`;

  const share = async (list: File[]) => {
    try {
      await navigator.share({ files: list });
      savedAll();
    } catch (e) {
      const n = (e as Error).name;
      if (n === "AbortError") savedAll();                                       // closed without choosing something
      else if (n === "NotAllowedError") { setSt({ s: "ready", files: list }); setShown(true); }   // took too long: it needs a new tap
      else { setSt({ s: "bad", text: "The share menu could not be opened." }); setShown(true); }
    }
  };

  useEffect(() => {
    const stop = new AbortController();
    const t = setTimeout(() => setShown(true), 500);
    fetchAll(files, (done, total) => setSt({ s: "load", done, total }), stop.signal).then(share).catch((e: Error) => {
      if (stop.signal.aborted) return;
      setSt({ s: "bad", text: e instanceof TooBig
        ? `This is too large for the app (at most ${bytes(LIMIT)}). Open the website in Safari and download it there.` : e.message });
      setShown(true);
    });
    return () => { clearTimeout(t); stop.abort(); };
  }, []);   // eslint-disable-line react-hooks/exhaustive-deps

  return (
    <Dialog open={shown} onClose={savedAll} title={st.s === "ready" ? "Downloaded" : st.s === "bad" ? "That did not work" : "Downloading"}
      footer={<>
        <Button onClick={savedAll}>{st.s === "bad" ? "Close" : "Cancel"}</Button>
        {st.s === "ready" && <Button variant="primary" icon={<Share size={17} />} onClick={() => void share(st.files)}>Save or share</Button>}
      </>}>
      {st.s === "bad" ? <Alert>{st.text}</Alert> : (
        <div className="stack" style={{ gap: 10 }}>
          <span style={{ overflowWrap: "anywhere" }}>{what}</span>
          {st.s === "load" && <>
            <Meter value={st.total ? (st.done / st.total) * 100 : 0} warnAt={101} badAt={101} />
            <span className="small faint">{bytes(st.done)}{st.total ? ` of ${bytes(st.total)}` : ""}</span>
          </>}
        </div>)}
    </Dialog>
  );
}
