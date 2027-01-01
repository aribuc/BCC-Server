package de.bcc.fotos.data

/**
 * Exact duplicates (same checksum) in the same area. One photo per group is kept:
 * favourite before not archived before added first before the shortest path. Only the
 * surplus copies are returned. Copies in the family area (shared albums) do not count as duplicates.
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
 * Same file name in the same area, but different content (only for looking at, nothing is deleted).
 * Groups sorted by name, the newest first within the group.
 */
fun sameNameGroups(items: List<NasMedia>): List<List<NasMedia>> =
    items.groupBy { it.space to it.path.substringAfterLast('/') }
        .filter { (_, g) -> g.map { it.sha256 }.distinct().size > 1 }
        .toSortedMap(compareBy<Pair<String, String>>({ it.second.lowercase() }, { it.second }, { it.first }))
        .values
        .map { g -> g.sortedByDescending { it.taken ?: it.mtime } }
