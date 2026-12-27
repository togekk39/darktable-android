/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Debug
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import androidx.annotation.Keep
import androidx.core.content.FileProvider
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

internal object BenchmarkExport {
    external fun exportImage(handle: Long, path: String, format: String, quality: Int, modules: ModuleTimings): LongArray
    external fun renderPreview(handle: Long, width: Int, height: Int, dimensions: IntArray, modules: ModuleTimings): ByteArray
}

// JNI calls record on the dispatching thread after each completed module.
// Build the JSON after the measured draw, keeping repeated operations in order.
@Keep
internal class ModuleTimings {
    private class Entry(val op: String, val instance: Int, val ns: Long, val reused: Boolean, val parts: LongArray)
    private val rows = ArrayList<Entry>()

    fun record(op: String, instance: Int, ns: Long, reused: Boolean, parts: LongArray) {
        rows.add(Entry(op, instance, ns, reused, parts))
    }

    fun report() = JSONArray().apply {
        for(row in rows) {
            val p = row.parts
            check((p.size == 11 || p.size == 25) && p.all { it >= 0 })
            val stages = JSONObject().put("inputNs", p[0]).put("processNs", p[1]).put("finishNs", p[2])
                .put("copyNs", p[3]).put("lookupNs", p[4]).put("calls", p[9]).put("bands", p[10])
            val process = JSONObject()
            if(row.op == "demosaic") process.put("interpolateNs", p[5]).put("borderNs", p[6])
                .put("resampleNs", p[7]).put("storeNs", p[8])
            if(p.size == 25) {
                stages.put("inputDetails", JSONObject().put("transformNs", p[11]).put("histogramNs", p[12]))
                    .put("finishDetails", JSONObject().put("blendNs", p[14])).put("directBands", p[15])
                process.put("kernelNs", p[13])
                when(row.op) {
                    "demosaic" -> {
                        process.put("skippedRows", p[16])
                        // Concurrent tile times are separate from elapsed module time.
                        if((17..21).any { p[it] > 0 }) stages.put("tileWorkers", JSONObject()
                            .put("loadNs", p[17]).put("greenNs", p[18]).put("refineNs", p[19])
                            .put("derivativeNs", p[20]).put("selectNs", p[21]))
                    }
                    "colorin" -> process.put("profileNs", p[22]).put("dngLookNs", p[23])
                    "colorout" -> process.put("profileNs", p[22]).put("encodeNs", p[24])
                }
            }
            if(process.length() > 0) stages.put("processDetails", process)
            put(JSONObject().put("op", row.op).put("instance", row.instance)
                .put("elapsedNs", row.ns).put("reused", row.reused).put("stages", stages))
        }
    }

    fun previewReport(trace: PreviewMeasurement) = JSONObject().apply {
        for((key, value) in trace.durations) put(key, value)
        put("previewReused", !trace.rendered)
        put("controlsReused", trace.controlsReused)
        put("modules", report())
    }
}

internal fun moduleDurations(stage: JSONObject?, step: String? = null): Map<String, Long> {
    val rows = stage?.optJSONArray("modules") ?: return emptyMap()
    val result = linkedMapOf<String, Long>()
    for(i in 0 until rows.length()) {
        val row = rows.getJSONObject(i)
        val instance = row.getInt("instance")
        val id = row.getString("op") + if(instance == 0) "" else "@$instance"
        val ns = if(step == null) row.getLong("elapsedNs") else {
            val stages = row.optJSONObject("stages") ?: continue
            val source = if(stages.has(step)) stages else
                listOf("inputDetails", "processDetails", "finishDetails", "tileWorkers")
                    .firstNotNullOfOrNull { key -> stages.optJSONObject(key)?.takeIf { it.has(step) } } ?: continue
            source.getLong(step)
        }
        result[id] = (result[id] ?: 0L) + ns
    }
    return result
}

internal fun ExportMeasurement.report(bytes: Long): JSONObject {
    check(stages.size == 6 && stages.all { it >= 0 } && stages[4] <= 1 && stages[5] > 0)
    return JSONObject().put("nativeNs", nativeNs).put("pipelineNs", stages[0])
        .put("packNs", stages[1]).put("pngEncodeNs", stages[2]).put("tempWriteNs", stages[3])
        .put("packedInPlace", stages[4] == 1L).put("pngWorkers", stages[5])
        .put("publishNs", publishNs).put("outputBytes", bytes)
}

internal class EditorBenchmark(
    private val context: Context,
    private val editor: EditorViewModel,
    // the external instrumentation runner requires its original metric set
    private val profilePipeline: Boolean = false,
) {
    private lateinit var metrics: JSONObject
    private var onDraw: ((EditorState) -> Unit)? = null

    fun drawn(frame: EditorState) {
        if(frame === editor.state.value) onDraw?.invoke(frame)
    }

    suspend fun sample(input: File, hash: String, diagnostics: Boolean, step: (String) -> Unit = {}): JSONObject {
        step("verifyInput")
        check(benchmarkSha256(input) == hash)
        metrics = JSONObject()
        val report = JSONObject().put("diagnostics", diagnostics).put("metrics", metrics)
        val output = File.createTempFile("export-", ".png", input.parentFile)
        try {
            val cpu = Process.getElapsedCpuTime()
            val start = SystemClock.elapsedRealtimeNanos()
            measureResources(diagnostics) { edit(input, output, report, step) }
            metrics.put("workflowNs", SystemClock.elapsedRealtimeNanos() - start)
            metrics.put("workflowCpuMs", Process.getElapsedCpuTime() - cpu)
            step("verifyOutput")
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(output.path, options)
            check(options.outMimeType == "image/png" && options.outWidth > 0 && options.outHeight > 0)
            report.put("width", options.outWidth).put("height", options.outHeight)
            options.inJustDecodeBounds = false
            options.inSampleSize = 8
            checkNotNull(BitmapFactory.decodeFile(output.path, options)).recycle()
            check(benchmarkSha256(input) == hash)
            check(benchmarkSha256(File(editor.sourceCache, "$hash.${input.extension}")) == hash)
            return report.put("sourceSha256", hash)
        } finally {
            // A cancelled native export can still own the destination.
            withContext(NonCancellable) {
                editor.closeSession()
                check(output.delete() || !output.exists())
            }
        }
    }

    private suspend fun edit(input: File, output: File, report: JSONObject, step: (String) -> Unit) {
        fun uri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.benchmark", file)
        val source = uri(input)
        val target = uri(output)
        val profile = profilePipeline && report.getBoolean("diagnostics")
        val previews = if(profile) JSONObject() else null
        val first = measure("firstPreview", step, previews) { open(source) }
        check(first.history?.position == 0 && first.modules.any { it.operation == "demosaic" && it.enabled })
        val exposure = first.modules.single { it.operation == "exposure" }.parameters.single { it.name == "exposure" }
        val baseline = digest(first.preview)
        report.put("previewWidth", first.preview.width).put("previewHeight", first.preview.height)
            .put("baseline", baseline).put("exposure", exposure.value)
            .put("modules", digest(first.modules.filter { it.enabled }.joinToString(",") { it.operation }.toByteArray()))
        val edited = measure("exposure", step, previews) { setParameter("exposure", "exposure", exposure.value + 1.0) }
        check(edited.modules.single { it.operation == "exposure" }.parameters.single { it.name == "exposure" }
            .value.toFloat() == (exposure.value + 1.0).toFloat())
        val changed = digest(edited.preview)
        check(edited.history?.position == 1 && baseline != changed)
        report.put("edited", changed)
        val undo = measure("undo", step, previews) { undo() }
        check(undo.history?.position == 0 && digest(undo.preview) == baseline)
        val redo = measure("redo", step, previews) { redo() }
        check(redo.history?.position == 1 && digest(redo.preview) == changed)
        val png = redo.exportFormats.single { it.id == "png" }
        val modules = if(profile) ModuleTimings() else null
        val measurement = modules?.let {
            ExportMeasurement { handle, path, format, quality ->
                BenchmarkExport.exportImage(handle, path, format, quality, it)
            }
        }
        val exported = measure("export", step) {
            if(measurement == null) export(target, png, 95, redo.sessionId, source)
            else export(target, png, 95, redo.sessionId, source, measurement)
        }
        check(exported.notice == context.getString(R.string.export_complete) && output.length() > 0)
        if(measurement != null) {
            metrics.put("previewStages", previews)
            metrics.put("exportStages", measurement.report(output.length()).put("modules", modules.report()))
        }
    }

    // stop at the draw containing the new state, excluding the pixel checks
    private suspend fun measure(name: String, step: (String) -> Unit, previews: JSONObject? = null,
                                action: EditorViewModel.() -> Unit): EditorState.Ready =
        withContext(Dispatchers.Main) {
            step(name)
            val drawn = CompletableDeferred<EditorState.Ready>()
            val modules = if(previews != null) ModuleTimings() else null
            val trace = modules?.let {
                PreviewMeasurement { handle, width, height, dimensions ->
                    BenchmarkExport.renderPreview(handle, width, height, dimensions, it)
                }
            }
            val cpu = Process.getElapsedCpuTime()
            val start = SystemClock.elapsedRealtimeNanos()
            if(trace == null) editor.action() else editor.measurePreview(trace, action)
            check(editor.state.value is EditorState.Working)
            onDraw = { frame ->
                if(frame is EditorState.Ready || frame is EditorState.Failed) {
                    onDraw = null
                    metrics.put("${name}Ns", SystemClock.elapsedRealtimeNanos() - start)
                    metrics.put("${name}CpuMs", Process.getElapsedCpuTime() - cpu)
                    if(frame is EditorState.Ready && frame.previewCurrent && (name == "export" || frame.notice == null))
                        drawn.complete(frame)
                    else drawn.completeExceptionally(IllegalStateException("$name failed"))
                }
            }
            try {
                val result = withTimeout(300_000) { drawn.await() }
                if(trace != null) previews?.put(name, modules.previewReport(trace))
                result
            } finally {
                onDraw = null
            }
        }

    private suspend fun measureResources(enabled: Boolean, block: suspend () -> Unit) = coroutineScope {
        if(!enabled) return@coroutineScope block()
        fun cacheBytes() = context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        fun freeBytes() = StatFs(context.filesDir.path).availableBytes
        metrics.put("cacheBeforeBytes", cacheBytes()).put("freeBeforeBytes", freeBytes())
        var samples = 0
        var peakPss = 0L
        var peakNative = 0L
        val sampler = launch(Dispatchers.IO) {
            while(true) {
                peakPss = maxOf(peakPss, Debug.getPss())
                peakNative = maxOf(peakNative, Debug.getNativeHeapAllocatedSize())
                samples++
                delay(250)
            }
        }
        try {
            block()
        } finally {
            sampler.cancelAndJoin()
        }
        val rss = File("/proc/self/status").useLines { lines ->
            lines.first { it.startsWith("VmHWM:") }.split(Regex("\\s+"))[1].toLong()
        }
        metrics.put("peakRssKiB", rss).put("sampledPeakPssKiB", peakPss)
            .put("sampledPeakNativeBytes", peakNative).put("samples", samples)
            .put("cacheAfterBytes", cacheBytes()).put("freeAfterBytes", freeBytes())
    }

    private fun digest(bitmap: Bitmap): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val row = IntArray(bitmap.width)
        val bytes = ByteBuffer.allocate(row.size * 4)
        val pixels = bytes.asIntBuffer()
        for(y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            pixels.rewind()
            pixels.put(row)
            hash.update(bytes.array())
        }
        return hex(hash.digest())
    }

    private fun digest(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
}

internal fun benchmarkSha256(file: File): String {
    val hash = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { stream ->
        val bytes = ByteArray(65536)
        while(true) {
            val size = stream.read(bytes)
            if(size < 0) break
            hash.update(bytes, 0, size)
        }
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}
