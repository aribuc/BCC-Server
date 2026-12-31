package de.bcc.fotos.data

// Same as bcc-platform/web/apps/nas/src/photos/gallery.ts (editedName, withEdits).

private val EDITED = Regex("""_bearbeitet(_[0-9]+)?$""")

/** Name der bearbeiteten Fassung: „stamm_bearbeitet.jpg“, dann _2, _3 … (`taken` klein geschrieben). */
fun editedName(name: String, taken: Set<String>, ext: String = "jpg"): String {
    val dot = name.lastIndexOf('.')
    val stem = (if (dot > 0) name.substring(0, dot) else name).replace(EDITED, "")
    var out = "${stem}_bearbeitet.$ext"
    var i = 2
    while (out.lowercase() in taken) out = "${stem}_bearbeitet_${i++}.$ext"
    return out
}

/** Versteckt Originale, die eine Fassung ersetzt hat (nur solange es die Fassung gibt), und setzt canRevert. */
fun withEdits(items: List<NasMedia>): List<NasMedia> {
    val ids = items.mapTo(HashSet()) { it.id }
    return items.filter { it.hiddenBy == null || it.hiddenBy !in ids }
        .map { if (it.orig != null) it.copy(canRevert = it.orig in ids) else it }
}

/** Formate, die der eigene Editor öffnet (andere: „Mit anderer App bearbeiten“). */
val EDIT_MIMES = setOf("image/jpeg", "image/png", "image/webp")

/** Name eines Standbilds aus einem Video: clip.mp4 -> clip_standbild.jpg, dann _standbild_2 … (`taken` klein geschrieben). */
fun frameName(name: String, taken: Set<String>): String {
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    var out = "${stem}_standbild.jpg"
    var i = 2
    while (out.lowercase() in taken) out = "${stem}_standbild_${i++}.jpg"
    return out
}

val VIDEO_EDIT_MIMES = setOf("video/mp4", "video/quicktime", "video/3gpp", "video/webm")

private fun isVideo(nas: NasMedia) = nas.kind == "video" || nas.mime.startsWith("video/")

/** Videos nur im eigenen Bereich: das neue Video entsteht in einer privaten Zwischendatei, die der Tresor nie haben darf. */
fun canEditVideoHere(nas: NasMedia?): Boolean =
    nas != null && isVideo(nas) && nas.space != SPACE_FAMILY && nas.space != SPACE_SHARED && !nas.space.startsWith("locked:") &&
        nas.mime in VIDEO_EDIT_MIMES

/** Standbild aus einem Video: eigene Videos; nicht Familie, nicht der gesperrte Ordner (dort nur ansehen und verschieben). */
fun canFrameHere(nas: NasMedia?): Boolean = nas != null && isVideo(nas) && nas.space != SPACE_FAMILY && nas.space != SPACE_SHARED &&
    !nas.space.startsWith("locked:")

/**
 * Eigener Editor nur für eigene NAS-Fotos (wie die Website), nicht im gesperrten Ordner: keine Familienfotos – „Ersetzen“ würde sonst das Original
 * eines anderen für alle verstecken. Keine Videos, nur JPEG/PNG/WebP.
 */
fun canEditHere(nas: NasMedia?): Boolean =
    nas != null && nas.space != SPACE_FAMILY && nas.space != SPACE_SHARED && !nas.space.startsWith("locked:") &&
        nas.kind != "video" && !nas.mime.startsWith("video/") && nas.mime in EDIT_MIMES

/** The same for any photo: one that is only on this phone can be edited too, the result is a new file next to it. */
fun canEditHere(p: Photo): Boolean = if (p.nas != null) canEditHere(p.nas) else !p.video && p.local?.mime in EDIT_MIMES

/** Was Speichern im Store tut (wie editPlan auf der Website): Basis der neuen Fassung, wer versteckt wird, was in den Papierkorb kommt. */
data class EditPlan(val orig: Long, val hide: Long?, val trash: Long?)

/** Mit dem Original nur verketten, solange es da ist (canRevert); sonst ist die gezeigte Fassung die neue Basis. */
fun editPlan(photo: NasMedia, replace: Boolean): EditPlan {
    val fromOrig = photo.orig != null && photo.canRevert
    val orig = if (fromOrig) photo.orig else photo.id
    return if (!replace) EditPlan(orig, null, null) else EditPlan(orig, orig, if (fromOrig) photo.id else null)
}
