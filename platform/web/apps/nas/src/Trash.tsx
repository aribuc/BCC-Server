import { useEffect, useState } from "react";
import { RotateCcw, Trash2, X } from "lucide-react";
import * as be from "./backend";
import { Alert, Button, Dialog, Empty, FullSpinner, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";
import { bytes, date, relTime } from "@ui/format";
import { FileIcon } from "./parts";
import type { TrashItem } from "./lib";

export default function Trash({ onChange }: { onChange: () => void }) {
  const toast = useToast();
  const [items, setItems] = useState<TrashItem[] | null>(null);
  const [days, setDays] = useState(30);
  const [error, setError] = useState<string | null>(null);
  const [confirm, setConfirm] = useState<null | "all" | TrashItem>(null);
  const [busy, setBusy] = useState(false);

  const load = () => be.trash()
    .then((r) => { setItems(r.items); setDays(r.days); })
    .catch((e) => setError(e.message));
  useEffect(() => { load(); }, []);

  const act = async (fn: () => Promise<unknown>, ok: string) => {
    setBusy(true);
    try { await fn(); toast("ok", ok); setConfirm(null); load(); onChange(); }
    catch (e) { toast("bad", (e as Error).message); }
    finally { setBusy(false); }
  };

  if (!items) return error ? <Alert>{error}</Alert> : <FullSpinner />;

  return (
    <>
      <PageHead title="Papierkorb" sub={`Gelöschte Dateien bleiben ${days} Tage hier und werden dann endgültig entfernt.`}
        actions={items.length > 0 && <Button variant="danger" icon={<Trash2 size={16} />} onClick={() => setConfirm("all")}>Papierkorb leeren</Button>} />
      <div className="file-list">
        {items.length === 0 ? <Empty icon={<Trash2 size={26} />} title="Der Papierkorb ist leer" /> : items.map((t) => (
          <div className="frow trash-row" key={t.id}>
            <span className="fname"><FileIcon item={{ name: t.name, type: t.type, size: t.size, mtime: 0, mime: null }} />
              <span className="grow" style={{ minWidth: 0 }}>
                <span className="ellipsis" style={{ display: "block" }}>{t.name}</span>
                <span className="faint small">aus „{t.from || "Meine Dateien"}“ · gelöscht {relTime(t.deleted_at)} · {t.size != null ? bytes(t.size) : "Ordner"}</span>
              </span>
            </span>
            <span className="hide-sm faint small">weg am {date(t.purge_at)}</span>
            <span className="row" style={{ gap: 4 }}>
              <Button size="sm" icon={<RotateCcw size={15} />} disabled={busy}
                title="Wiederherstellen" onClick={() => act(() => be.restore(t.id), `„${t.name}“ wiederhergestellt.`)}><span className="hide-xs">Wiederherstellen</span></Button>
              <Button size="sm" variant="ghost" icon={<X size={15} />} aria-label="Endgültig löschen" onClick={() => setConfirm(t)} />
            </span>
          </div>
        ))}
      </div>

      <Dialog open={!!confirm} onClose={() => !busy && setConfirm(null)} title="Endgültig löschen?"
        footer={<>
          <Button onClick={() => setConfirm(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} onClick={() => confirm === "all"
            ? act(() => be.emptyTrash(), "Papierkorb geleert.")
            : confirm && act(() => be.purge(confirm.id), `„${confirm.name}“ endgültig gelöscht.`)}>
            Endgültig löschen
          </Button>
        </>}>
        <p className="muted" style={{ margin: 0 }}>
          {confirm === "all" ? (items.length === 1 ? "Das eine Element im Papierkorb wird" : `Alle ${items.length} Elemente im Papierkorb werden`)
            : confirm ? `„${confirm.name}“ wird` : ""} endgültig gelöscht.
          Das kann nicht rückgängig gemacht werden.
        </p>
      </Dialog>
    </>
  );
}
