package de.bcc.fotos.e2e

/*
 * An edited photo is one photo for the person, but two files on the NAS: the edited version (x.orig) and the original hidden behind
 * it (x.hiddenBy). They are locked, deleted and brought back together. Same rules as web/apps/nas/src/e2e/names.ts.
 */

/** Most photos have no such link: their details are not even parsed (100 000 photos). */
private fun Node.link(k: String): String? =
    if ("\"$k\"" !in metaText) null else meta.optJSONObject("x")?.optString(k)?.takeIf { it.isNotEmpty() }

/** The originals hidden behind [list] (same space, not in [list]). Not those that another version needs that is still there. */
fun hiddenOriginals(list: List<Node>, all: List<Node>): List<Node> {
    if (list.none { it.link("orig") != null }) return emptyList()
    val chosen = list.associateBy { it.id }
    val found = LinkedHashMap<String, Node>()
    val needed = HashSet<String>()
    for (n in all) {
        if (n.id in chosen || n.dir) continue
        if (n.deletedAt == null) n.link("orig")?.let { needed += it }
        val v = n.link("hiddenBy")?.let { chosen[it] } ?: continue
        if (v.space == n.space && v.link("orig") == n.id) found[n.id] = n
    }
    return found.values.filter { it.id !in needed }
}

/** Is [n] an original in the trash whose edited version lies there, too? Then the trash shows only that one. */
fun behindVersion(n: Node, node: (String) -> Node?): Boolean {
    val v = n.link("hiddenBy")?.let(node) ?: return false
    return v.deletedAt != null && v.space == n.space && v.link("orig") == n.id
}

/** What is to be seen of [list] (locked folder): not the originals whose edited version is in [list], too. They come out together. */
fun withoutOriginals(list: List<Node>): List<Node> {
    val ids = list.mapTo(HashSet()) { it.id }
    return list.filter { n -> n.link("hiddenBy").let { it == null || it !in ids } }
}

/**
 * Everything of these photos that must not stay readable when they get locked: the hidden original, and older versions (or the
 * original) in the trash. First what is not to be seen anyway, the chosen ones last. Other photos in the time line stay.
 */
fun wholePhotos(list: List<Node>, all: List<Node>): List<Node> {
    val byId = HashMap<String, Node>()
    val byOrig = HashMap<String, MutableList<Node>>()
    for (n in all) {
        if (n.dir) continue
        byId[n.id] = n
        n.link("orig")?.let { byOrig.getOrPut(it) { ArrayList() } += n }
    }
    val out = LinkedHashMap<String, Node>()
    list.forEach { out[it.id] = it }
    val todo = ArrayDeque(list)
    while (todo.isNotEmpty()) {
        val n = todo.removeLast()
        val root = n.link("orig")
        val near = (byOrig[n.id].orEmpty() + root?.let { byOrig[it] }.orEmpty()).filterTo(ArrayList()) { it.deletedAt != null }
        root?.let { byId[it] }?.takeIf { it.deletedAt != null || it.link("hiddenBy") == n.id }?.let { near += it }
        for (x in near) if (x.space == n.space && x.id !in out) { out[x.id] = x; todo += x }
    }
    return out.values.drop(list.distinctBy { it.id }.size) + list
}
