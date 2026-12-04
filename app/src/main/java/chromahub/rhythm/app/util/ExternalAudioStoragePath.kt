package chromahub.rhythm.app.util

private val removableMount = Regex("""/mnt/(?:media_rw/|(?:user|pass_through)/\d+/)([0-9a-fA-F]{4}-[0-9a-fA-F]{4})/(.+)""")
private val emulatedMount = Regex("""/mnt/(?:user|pass_through)/(\d+)/emulated/\1/(.+)""")

/** Maps Android's per-user FUSE descriptor path to the path indexed by MediaStore. */
internal fun externalAudioStoragePath(path: String): String? {
    if (path.endsWith(" (deleted)") || path.split('/').any { it == ".." || it == "." }) return null
    if (path.startsWith("/storage/")) return path
    emulatedMount.matchEntire(path)?.destructured?.let { (user, relative) ->
        return "/storage/emulated/$user/$relative"
    }
    removableMount.matchEntire(path)?.destructured?.let { (volume, relative) ->
        return "/storage/$volume/$relative"
    }
    return null
}
