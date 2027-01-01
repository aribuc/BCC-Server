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
      toast("ok", "Moved to the trash.");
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
      <PageHead title="Phone backup" sub="Photos and folders the BCC app backs up from your phones. Look at them and download them. They count towards your storage. What you no longer need can go to the trash." />
      <nav className="crumbs small" style={{ marginBottom: 10 }} aria-label="Path">
        <button className={parts.length ? "" : "current"} onClick={() => setPath("")}><Smartphone size={15} /> All devices</button>
        {parts.map((p, i) => (
          <span key={i} className="row" style={{ gap: 2 }}>
            <ChevronRight size={14} className="faint" />
            <button className={i === parts.length - 1 ? "current" : ""} onClick={() => setPath(parts.slice(0, i + 1).join("/"))}>{p}</button>
          </span>
        ))}
      </nav>
      {error ? <Alert>{error}</Alert> : !data ? <Loading /> : data.items.length === 0 ? (
        <Empty icon={<Smartphone size={26} />} title={path ? "This folder is empty" : "No phone backup yet"}
          text={path ? undefined : <>In the BCC app, open <strong>Backup &amp; photo sync</strong> and back up photos or folders.</>} />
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
              <button className="dots" title="Move to the trash" aria-label={`Move “${it.name}” to the trash`}
                onClick={(e) => { e.stopPropagation(); setDeleting(it); }}><Trash2 size={17} /></button>
            </div>
          ))}
        </div>
      )}
      <Dialog open={!!deleting} onClose={() => !busy && setDeleting(null)} title="Move to the trash?"
        footer={<>
          <Button onClick={() => setDeleting(null)} disabled={busy}>Cancel</Button>
          <Button variant="danger" loading={busy} onClick={remove}>Delete</Button>
        </>}>
        {deleting && (
          <p className="muted" style={{ margin: 0 }}>
            {!path && deleting.type === "dir" ? <>The whole backup of “{deleting.name}” is</> : <>“{deleting.name}” is</>} moved to the trash
                                                                                                                                and deleted there for good after 30 days. Until then you can restore it.
            {deleting.type === "dir" && " The phone does not upload photos again that were already backed up."}
          </p>
        )}
      </Dialog>
      <Preview item={preview} path={preview ? be.backupPath(join(preview.name)) : ""} onClose={() => setPreview(null)} />
    </>
  );
}
