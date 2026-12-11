/* SPDX-License-Identifier: GPL-3.0-or-later */
package chromahub.rhythm.app.util

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.io.File
import java.io.InputStream

internal object ArtistArtworkFiles {
    const val CACHE = "artist_images"
    const val SELECTED = "artist_selections"

    /** Old releases mixed picks with downloads. Do not guess the provenance of existing files. */
    fun current(files: File, name: String): File? {
        val leaf = fileName(name)
        val picked = File(File(files, SELECTED), leaf)
        return if (picked.isFile) picked else File(File(files, CACHE), leaf).takeIf { it.isFile }
    }

    fun saveSelection(files: File, name: String, input: InputStream): File {
        val directory = File(files, SELECTED)
        check(directory.isDirectory || directory.mkdirs())
        val target = File(directory, fileName(name))
        val pending = File.createTempFile("pick_", ".tmp", directory)
        try {
            pending.outputStream().use { out ->
                check(input.copyTo(out) > 0L) { "Empty artist image" }
                out.fd.sync()
            }
            check(pending.renameTo(target)) { "Unable to save artist image" }
            return target
        } finally {
            pending.delete()
        }
    }

    fun key(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFKC).trim().lowercase(Locale.ROOT)
    fun fileName(name: String): String {
        val canonical = key(name)
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }.take(16)
        val slug = canonical.map { if (it.isLetterOrDigit() || it in "._-") it else '_' }
            .joinToString("").take(40).trim('.', '_').ifBlank { "artist" }
        return "${slug}_$hash.jpg"
    }
    fun legacyName(name: String): String = (name + ".jpg").map {
        if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-") it else '_'
    }.joinToString("")
    fun legacyOwners(names: List<String>): Map<String, Set<String>> =
        names.groupBy(::legacyName).mapValues { (_, values) -> values.map(::key).toSet() }
    fun canMigrate(name: String, owners: Set<String>): Boolean =
        owners == setOf(key(name)) && legacyName(name).removeSuffix(".jpg").any { it != '_' }
    fun isLegacyFile(name: String, file: File, cacheDirectory: File): Boolean =
        file.parentFile?.absolutePath == cacheDirectory.absolutePath && file.name == legacyName(name)
}
