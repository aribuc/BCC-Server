package de.bcc.fotos.data

// Same as platform/web/apps/nas/src/photos/gallery.ts (editedName, withEdits).

private val EDITED = Regex("""_bearbeitet(_[0-9]+)?$""")

/** Name of the edited version: "stem_bearbeitet.jpg", then _2, _3 … (`taken` in lower case). */
fun editedName(name: String, taken: Set<String>, ext: String = "jpg"): String {
    val dot = name.lastIndexOf('.')
    val stem = (if (dot > 0) name.substring(0, dot) else name).replace(EDITED, "")
    var out = "${stem}_bearbeitet.$ext"
    var i = 2
    while (out.lowercase() in taken) out = "${stem}_bearbeitet_${i++}.$ext"
    return out
}

/** Hides originals that a version has replaced (only as long as the version exists) and sets canRevert. */
fun withEdits(items: List<NasMedia>): List<NasMedia> {
    val ids = items.mapTo(HashSet()) { it.id }
    return items.filter { it.hiddenBy == null || it.hiddenBy !in ids }
        .map { if (it.orig != null) it.copy(canRevert = it.orig in ids) else it }
}

/** Formats that our own editor opens (others: "Mit anderer App bearbeiten"). */
val EDIT_MIMES = setOf("image/jpeg", "image/png", "image/webp")

/** Name of a still from a video: clip.mp4 -> clip_standbild.jpg, then _standbild_2 … (`taken` in lower case). */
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

/** Videos only in one's own area: the new video is made in a private temporary file that the vault must never have. */
fun canEditVideoHere(nas: NasMedia?): Boolean =
    nas != null && isVideo(nas) && nas.space != SPACE_FAMILY && nas.space != SPACE_SHARED && !nas.space.startsWith("locked:") &&
        nas.mime in VIDEO_EDIT_MIMES

/** Still from a video: own videos; not the family, not the locked folder (there only viewing and moving). */
fun canFrameHere(nas: NasMedia?): Boolean = nas != null && isVideo(nas) && nas.space != SPACE_FAMILY && nas.space != SPACE_SHARED &&
    !nas.space.startsWith("locked:")

/**
 * Our own editor only for own NAS photos (like the website), not in the locked folder: no family photos – "Ersetzen" would otherwise
 * hide somebody else's original for everybody. No videos, only JPEG/PNG/WebP.
 */
fun canEditHere(nas: NasMedia?): Boolean =
    nas != null && nas.space != SPACE_FAMILY && nas.space != SPACE_SHARED && !nas.space.startsWith("locked:") &&
        nas.kind != "video" && !nas.mime.startsWith("video/") && nas.mime in EDIT_MIMES

/** The same for any photo: one that is only on this phone can be edited too, the result is a new file next to it. */
fun canEditHere(p: Photo): Boolean = if (p.nas != null) canEditHere(p.nas) else !p.video && p.local?.mime in EDIT_MIMES

/** What saving does in the store (like editPlan on the website): base of the new version, who is hidden, what goes to the trash. */
data class EditPlan(val orig: Long, val hide: Long?, val trash: Long?)

/** Only link to the original as long as it exists (canRevert); otherwise the version shown is the new base. */
fun editPlan(photo: NasMedia, replace: Boolean): EditPlan {
    val fromOrig = photo.orig != null && photo.canRevert
    val orig = if (fromOrig) photo.orig else photo.id
    return if (!replace) EditPlan(orig, null, null) else EditPlan(orig, orig, if (fromOrig) photo.id else null)
}
