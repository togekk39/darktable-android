/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.content.Context
import java.io.File
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal enum class BenchmarkInput(
    val format: String, val width: Int, val height: Int, val bytes: Long, val hash: String,
) {
    GPR("gpr", 3104, 3000, 3056384, "c03eccdc334dc5b35cf6385799b219f4c9a0bc18ccbe70fe433237d98f352247"),
    DNG("dng", 4000, 3000, 24014780, "d97c8abefea87ed522f9d5d723632685daf1708e5722ae92facbeab4f2032a51"),
    RAF("raf", 6240, 4160, 30844144, "53c4f64a9bb9d25eec1919721f5b4d8dfd9c7d7d3fe7b726a31888f74b209cd9");

    fun file(directory: File) = File(directory, "sample.$format")

    suspend fun prepare(context: Context, directory: File) {
        val target = file(directory)
        if(target.length() == bytes && benchmarkSha256(target) == hash) return
        when(this) {
            GPR -> context.resources.openRawResource(R.raw.b1_fusion).use { install(it, target) }
            DNG -> context.resources.openRawResource(R.raw.b1_hero7).use { install(it, target) }
            RAF -> {
                val url = URL("https://raw.githubusercontent.com/darktable-org/darktable-tests/" +
                    "d5757af80c68cee8efdf073c509d9c961d52ac5b/images/xtransIV.raf")
                val connection = url.openConnection() as HttpsURLConnection
                try {
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 20_000
                    connection.instanceFollowRedirects = false
                    check(connection.responseCode == 200)
                    connection.inputStream.use { install(it, target) }
                } finally {
                    connection.disconnect()
                }
            }
        }
    }

    suspend fun install(input: InputStream, target: File) {
        val part = File.createTempFile("sample-", ".part", target.parentFile)
        try {
            part.outputStream().buffered().use { output ->
                val buffer = ByteArray(65536)
                var total = 0L
                while(true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if(count < 0) break
                    total += count
                    check(total <= bytes)
                    output.write(buffer, 0, count)
                }
                check(total == bytes)
            }
            check(benchmarkSha256(part) == hash)
            currentCoroutineContext().ensureActive()
            check(part.renameTo(target))
        } finally {
            part.delete()
        }
    }
}
