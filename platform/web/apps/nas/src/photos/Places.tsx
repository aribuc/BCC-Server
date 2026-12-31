/** Orte: one big tile per place, and the photos of one place. */
import { useMemo } from "react";
import { Link, useParams } from "react-router-dom";
import { ArrowLeft, MapPin } from "lucide-react";
import { Empty, Loading } from "@ui/components";
import * as d from "./data";
import type { Photo } from "./gallery";
import { Grid } from "./Grid";
import { Cover, count } from "./media";
import { landOf, placeOf, usePlaces } from "./geo";
import { countBy } from "./search";

const none = <Empty icon={<MapPin size={26} />} title="Noch keine Orte" text="Orte kommen aus den Standortdaten der Gallerie-App. Du kannst einen Ort auch selbst eintragen: Foto öffnen, „Infos“, „Infos bearbeiten“." />;

export function Places({ photos }: { photos: Photo[] }) {
  const list = useMemo(() => d.timeline(photos), [photos]);
  const known = usePlaces(list);
  const places = useMemo(() => countBy(list, placeOf), [list, known]);   // eslint-disable-line react-hooks/exhaustive-deps
  return (
    <>
      <div className="phead"><div className="grow"><h1>Orte</h1>{places.length > 0 && <p>{count(places.length, "Ort", "Orte")}</p>}</div></div>
      {places.length ? (
        <div className="pplaces" data-glide="cards">
          {places.map((x, i) => (
            <Link key={x.label} to={`/fotos/orte/${encodeURIComponent(x.label)}`} className={`pcard pcover ${i === 0 && places.length > 4 ? "big" : ""}`}>
              <Cover p={x.cover} />
              <span className="pcard-text"><strong>{x.label}</strong><span>{[landOf(x.cover), count(x.n, "Element", "Elemente")].filter(Boolean).join(" · ")}</span></span>
            </Link>
          ))}
        </div>
      ) : known < 0 ? <Loading label="Orte werden gesucht…" /> : none}
      <p className="faint small pcredit" data-glide="self">Die Orte sucht dieser Browser selbst, deine Standorte verlassen ihn nicht. Ortsdaten: GeoNames (geonames.org), CC BY 4.0.</p>
    </>
  );
}

export function PlaceView({ photos, reload }: { photos: Photo[]; reload: () => void }) {
  const { id = "" } = useParams();
  const list = useMemo(() => d.timeline(photos), [photos]);
  const known = usePlaces(list);
  const here = useMemo(() => list.filter((p) => placeOf(p) === id), [list, id, known]);   // eslint-disable-line react-hooks/exhaustive-deps
  return (
    <>
      <Link to="/fotos/orte" className="pback"><ArrowLeft size={18} />Orte</Link>
      {known < 0 && !here.length ? <Loading label="Orte werden gesucht…" /> : <Grid items={here} reload={reload} lockable title={id} note={`${here[0] && landOf(here[0]) ? `${landOf(here[0])} · ` : ""}${count(here.length, "Element", "Elemente")}`} empty={none} />}
    </>
  );
}
