import { useEffect, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import { Search as SearchIcon } from "lucide-react";
import * as be from "./backend";
import { Empty, Loading } from "@ui/components";
import { PageHead } from "@ui/shell";
import { bytes, relTime } from "@ui/format";
import { FileIcon, Preview } from "./parts";
import { folderRoute, kindOf, parent, previewable } from "./lib";
import type { Item } from "./lib";
import { saveOne } from "./save";

export default function SearchPage() {
  const [params] = useSearchParams();
  const nav = useNavigate();
  const [results, setResults] = useState<Item[] | null | undefined>(null);  // undefined = loading
  const [preview, setPreview] = useState<Item | null>(null);
  const query = params.get("q") ?? "";

  useEffect(() => {
    if (query.length < 2) { setResults(null); return; }
    let alive = true;
    setResults(undefined);
    be.search(query).then((r) => alive && setResults(r)).catch(() => alive && setResults([]));
    return () => { alive = false; };
  }, [query]);

  const open = (it: Item) => {
    const p = it.path ?? it.name;
    if (it.type === "dir") nav(folderRoute(p));
    else if (previewable(kindOf(it))) setPreview(it);
    else saveOne(be.fileUrl(p), it.name);
  };

  return (
    <>
      <PageHead title={query ? <>Search results for “{query}”</> : "Search"} sub="Searches your files and the family folder by name." />
      {query.length < 2 ? <Empty icon={<SearchIcon size={26} />} title="What are you looking for?" text="Type at least 2 characters in the search field at the top." />
        : results === undefined ? <Loading label="Searching…" /> : (
        <div className="file-list">
          {!results || results.length === 0 ? <Empty icon={<SearchIcon size={26} />} title="Nothing found" text={`No file contains “${query}”.`} /> :
            results.map((it) => (
              <div className="frow search-row" key={it.path} onClick={() => open(it)}>
                <span className="fname"><FileIcon item={it} />
                  <span className="grow" style={{ minWidth: 0 }}>
                    <span className="ellipsis" style={{ display: "block" }}>{it.name}</span>
                    <span className="faint small ellipsis" style={{ display: "block" }}>{parent(it.path ?? "") || "My files"}</span>
                  </span>
                </span>
                <span className="hide-sm faint small">{relTime(it.mtime)}</span>
                <span className="hide-sm faint small right">{it.type === "dir" ? "—" : bytes(it.size)}</span>
              </div>
            ))}
        </div>
      )}
      <Preview item={preview} path={preview?.path ?? ""} onClose={() => setPreview(null)} />
    </>
  );
}
