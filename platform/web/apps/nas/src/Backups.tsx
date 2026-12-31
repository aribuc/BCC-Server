import { useEffect, useState } from "react";
import { ChevronRight, Download, Smartphone, Trash2 } from "lucide-react";
import * as be from "./backend";
import { Alert, Button, Dialog, Empty, Loading, useToast } from "@ui/components";
import { PageHead } from "@ui/shell";
import { bytes, relTime } from "@ui/format";
import { FileIcon, Preview } from "./parts";
import { kindOf, previewable } from "./lib";
import type { Item, Listing } from "./lib";
import { saveOne } from "./save";

const fileUrl = (p: string) => be.fileUrl(be.backupPath(p));

function RowIcon({ item, path }: { item: Item; path: string }) {
  const [failed, setFailed] = useState(false);
  const k = kindOf(item);
  const src = k === "image" || k === "video" ? be.thumbUrl(be.backupPath(path), 128) : null;
  if (src && !failed)
    return <img className="row-thumb" src={src} alt="" loading="lazy" onError={() => setFailed(true)} />;
  return <FileIcon item={item} />;
}

/** The phone backups (made by the BCC app): Gerät › Ordner › … - view, download, move to the trash. */
export default function Backups() {
  const [path, setPath] = useState("");
  const [data, setData] = useState<Listing | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [preview, setPreview] = useState<Item | null>(null);
  const [deleting, setDeleting] = useState<Item | null>(null);
  const [busy, setBusy] = useState(false);
  const [reload, setReload] = useState(0);
  const toast = useToast();

  useEffect(() => {
    setData(null);
    be.backups(path).then((l) => { setData(l); setError(null); }).catch((e) => setError(e.message));
  }, [path, reload]);

  const parts = path ? path.split("/") : [];
  const join = (n: string) => (path ? `${path}/${n}` : n);

  const remove = async () => {
    if (!deleting) return;
    setBusy(true);
    try {
      await be.remove([be.backupPath(join(deleting.name))]);
      toast("ok", "In den Papierkorb verschoben.");
      setDeleting(null);
      setReload((r) => r + 1);
    } catch (e) {
      toast("bad", (e as Error).message);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <PageHead title="Handy-Backup" sub="Fotos und Ordner, die die BCC-App von deinen Handys sichert. Ansehen und herunterladen – sie zählen zu deinem Speicher. Nicht mehr Gebrauchtes kannst du in den Papierkorb legen." />
      <nav className="crumbs small" style={{ marginBottom: 10 }} aria-label="Pfad">
        <button className={parts.length ? "" : "current"} onClick={() => setPath("")}><Smartphone size={15} /> Alle Geräte</button>
        {parts.map((p, i) => (
          <span key={i} className="row" style={{ gap: 2 }}>
            <ChevronRight size={14} className="faint" />
            <button className={i === parts.length - 1 ? "current" : ""} onClick={() => setPath(parts.slice(0, i + 1).join("/"))}>{p}</button>
          </span>
        ))}
      </nav>
      {error ? <Alert>{error}</Alert> : !data ? <Loading /> : data.items.length === 0 ? (
        <Empty icon={<Smartphone size={26} />} title={path ? "Dieser Ordner ist leer" : "Noch kein Handy-Backup"}
          text={path ? undefined : <>In der BCC-App <strong>Backup &amp; Foto-Sync</strong> öffnen und Fotos oder Ordner sichern lassen.</>} />
      ) : (
        <div className="file-list">
          {data.items.map((it) => (
            <div key={it.name} className="frow search-row backup-row" onClick={() => (it.type === "dir" ? setPath(join(it.name)) : previewable(kindOf(it)) ? setPreview(it) : saveOne(fileUrl(join(it.name)), it.name))}>
              <span className="fname"><RowIcon item={it} path={join(it.name)} />
                <span className="grow">
                  <span className="ellipsis" style={{ display: "block" }}>{it.name}</span>
                  <span className="fsub faint">{relTime(it.mtime)}{it.type === "file" && ` · ${bytes(it.size)}`}</span>
                </span>
              </span>
              <span className="hide-sm faint small">{relTime(it.mtime)}</span>
              <span className="hide-sm faint small right">{it.type === "dir" ? "—" : <span className="row" style={{ justifyContent: "flex-end", gap: 6 }}>{bytes(it.size)} <Download size={14} /></span>}</span>
              <button className="dots" title="In den Papierkorb" aria-label={`„${it.name}“ in den Papierkorb`}
                onClick={(e) => { e.stopPropagation(); setDeleting(it); }}><Trash2 size={17} /></button>
            </div>
          ))}
        </div>
      )}
      <Dialog open={!!deleting} onClose={() => !busy && setDeleting(null)} title="In den Papierkorb verschieben?"
        footer={<>
          <Button onClick={() => setDeleting(null)} disabled={busy}>Abbrechen</Button>
          <Button variant="danger" loading={busy} onClick={remove}>Löschen</Button>
        </>}>
        {deleting && (
          <p className="muted" style={{ margin: 0 }}>
            {!path && deleting.type === "dir" ? <>Das ganze Backup von „{deleting.name}“ wird</> : <>„{deleting.name}“ wird</>} in den Papierkorb verschoben
            und dort nach 30 Tagen endgültig gelöscht. Bis dahin kannst du es wiederherstellen.
            {deleting.type === "dir" && " Schon gesicherte Fotos lädt das Handy nicht noch einmal hoch."}
          </p>
        )}
      </Dialog>
      <Preview item={preview} path={preview ? be.backupPath(join(preview.name)) : ""} onClose={() => setPreview(null)} />
    </>
  );
}
