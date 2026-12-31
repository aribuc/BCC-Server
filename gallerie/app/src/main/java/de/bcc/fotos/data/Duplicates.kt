package de.bcc.fotos.data

/**
 * Exakte Duplikate (gleiche Prüfsumme) im selben Bereich. Behalten wird je Gruppe ein Foto:
 * Favorit vor Nicht-Archiv vor zuerst Hinzugefügtem vor kürzestem Pfad. Zurück kommen nur die
 * überzähligen Kopien. Kopien im Familienbereich (geteilte Alben) zählen nicht als Duplikat.
 */
fun extraCopies(items: List<NasMedia>): List<NasMedia> =
    items.filter { it.sha256 != null }
        .groupBy { it.space to it.sha256 }
        .values
        .filter { it.size > 1 }
        .flatMap { group ->
            val keep = group.minWith(
                compareBy<NasMedia>({ !it.favorite }, { it.archived }, { it.added }, { it.path.length }, { it.path }),
            )
            group.filter { it !== keep }
        }

/**
 * Gleicher Dateiname im selben Bereich, aber anderer Inhalt (nur zum Ansehen, nichts wird gelöscht).
 * Gruppen nach Name sortiert, in der Gruppe das neueste zuerst.
 */
fun sameNameGroups(items: List<NasMedia>): List<List<NasMedia>> =
    items.groupBy { it.space to it.path.substringAfterLast('/') }
        .filter { (_, g) -> g.map { it.sha256 }.distinct().size > 1 }
        .toSortedMap(compareBy<Pair<String, String>>({ it.second.lowercase() }, { it.second }, { it.first }))
        .values
        .map { g -> g.sortedByDescending { it.taken ?: it.mtime } }
