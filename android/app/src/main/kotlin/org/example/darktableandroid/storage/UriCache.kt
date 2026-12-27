/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid.storage

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.security.MessageDigest
import java.util.Locale

// amortize provider I/O on large RAW files and full-size exports
internal const val IMAGE_COPY_BUFFER_SIZE = 64 * 1024

class UriCache(private val context: Context, private val maxBytes: Long = 512L * 1024 * 1024) {
    data class CachedSource(val file: File, val sha256: String, val displayName: String?)

    private companion object {
        // Every instance writes to the same cache directory within this process.
        val copyLock = Any()
    }

    fun retainPermission(uri: Uri, flags: Int) {
        val allowed = flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (allowed != 0) runCatching { context.contentResolver.takePersistableUriPermission(uri, allowed) }
    }

    fun copyForNative(uri: Uri, isCancelled: () -> Boolean = { false }): CachedSource =
        copyInto(uri, File(context.cacheDir, "raw-sources"), isCancelled)

    internal fun copyInto(uri: Uri, directory: File, isCancelled: () -> Boolean): CachedSource = synchronized(copyLock) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) { "Only content URIs are accepted" }
        directory.mkdirs()
        pruneCache(directory, maxBytes)
        val name = displayName(uri)
        val extension = safeExtension(name)
        val temporary = File.createTempFile("incoming-", ".$extension.part", directory)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Provider returned no input stream" }
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(IMAGE_COPY_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        check(!isCancelled()) { "Copy cancelled" }
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > maxBytes) error("Source exceeds the ${maxBytes / (1024 * 1024)} MiB cache limit")
                        digest.update(buffer, 0, count); output.write(buffer, 0, count)
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val stable = File(directory, "$hash.$extension")
            if (!stable.exists()) check(temporary.renameTo(stable)) { "Unable to finalize cached source" } else temporary.delete()
            pruneCache(directory, maxBytes, stable)
            CachedSource(stable, hash, name)
        } catch (failure: Throwable) { temporary.delete(); throw failure }
    }

    private fun displayName(uri: Uri): String? = context.contentResolver.query(
        uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
    )?.use { cursor -> if(cursor.moveToFirst()) cursor.getString(0) else null }
}

internal fun safeExtension(displayName: String?): String {
    val candidate = displayName?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
    return candidate.takeIf { it.length in 1..10 && it.all(Char::isLetterOrDigit) } ?: "raw"
}

internal fun pruneCache(directory: File, maxBytes: Long, retained: File? = null) {
    val files = directory.listFiles()?.sortedBy { it.lastModified() } ?: return
    var size = files.sumOf { it.length() }
    for (file in files) {
        if (size <= maxBytes) break
        val fileSize = file.length()
        if (file != retained && file.delete()) size -= fileSize
    }
    check(size <= maxBytes) { "Unable to reduce source cache to its configured limit" }
}
