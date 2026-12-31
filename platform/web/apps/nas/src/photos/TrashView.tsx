/** Papierkorb of the photos: restore them or delete them for good, 30 days long. */
import { useCallback, useEffect, useState } from "react";
import { Trash2 } from "lucide-react";
import { Button, Dialog, Empty, Loading, useToast } from "@ui/components";
import type { Photo } from "./gallery";
import { Grid } from "./Grid";
import { count } from "./media";
import { TRASH_DAYS, purgePhotos, restorePhotos, syncTrash, trashed } from "./trash";

export function TrashView({ reload }: { reload: () => void }) {
  const toast = useToast();
  const [list, setList] = useState<Photo[] | null>(null);
  const [ask, setAsk] = useState<Photo[] | null>(null);
  const [busy, setBusy] = useState(false);
  const load = useCallback(() => setList(trashed()), []);
  useEffect(() => { let on = true; syncTrash().catch(() => {}).then(() => { if (on) load(); }); return () => { on = false; }; }, [load]);
  const run = async (fn: () => Promise<unknown>, ok: string) => {
    try { await fn(); toast("ok", ok); load(); reload(); } catch (e) { toast("bad", (e as Error).message); load(); }
  };
  if (!list) return <Loading label="Papierkorb wird geladen…" />;
  return (
    <>
      <Grid items={list} reload={load} flat by="added" title="Papierkorb" note={`Gelöschtes bleibt ${TRASH_DAYS} Tage hier, danach wird es endgültig entfernt.`}
        actions={list.length > 0 && <Button variant="ghost" className="danger-text" icon={<Trash2 size={18} />} onClick={() => setAsk(list)}>Leeren</Button>}
        bin={{ restore: (ps) => run(() => restorePhotos(ps.map((p) => p.id)), `${ps.length === 1 ? `„${ps[0].name}“` : count(ps.length, "Element", "Elemente")} wiederhergestellt.`), purge: setAsk }}
        empty={<Empty icon={<Trash2 size={26} />} title="Der Papierkorb ist leer" text="Gelöschte Dateien aus „Meine Dateien“ liegen im Papierkorb der Dateien." />} />
      <Dialog open={!!ask} onClose={() => !busy && setAsk(null)} title="Endgültig löschen?"
        footer={<><Button onClick={() => setAsk(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} onClick={async () => { setBusy(true); await run(() => purgePhotos(ask!.map((p) => p.id)), `${count(ask!.length, "Element", "Elemente")} endgültig gelöscht.`); setBusy(false); setAsk(null); }}>Endgültig löschen</Button></>}>
        <p className="muted" style={{ margin: 0 }}>{ask && (ask.length === 1 ? `„${ask[0].name}“ wird` : `${count(ask.length, "Element", "Elemente")} werden`)} endgültig gelöscht. Das kann nicht rückgängig gemacht werden.</p>
      </Dialog>
    </>
  );
}
