/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@LargeTest
class EditorBenchmarkTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var editor: EditorViewModel
    private val metrics = JSONObject()
    private var onDraw: ((EditorState) -> Unit)? = null

    @Test
    fun rawWorkflow() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("benchmarkInput"))
        val run = requireNotNull(args.getString("runId"))
        val name = requireNotNull(args.getString("benchmarkInput"))
        require(run.matches(Regex("[a-f0-9]{32}")) && name.matches(Regex("[a-f0-9]{32}\\.[a-z0-9]{2,5}")))
        val diagnostics = requireNotNull(args.getString("diagnostics")).toBooleanStrict()
        val input = File(context.filesDir, "engine-benchmark/$name")
        val hash = sha256(input)
        check(hash == args.getString("expectedSha256"))
        val report = JSONObject().put("runId", run).put("diagnostics", diagnostics).put("metrics", metrics)
        val output = File(input.parentFile, "$run.png")
        check(output.createNewFile())
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    editor = ViewModelProvider(activity)[EditorViewModel::class.java]
                    activity.setContent {
                        val state by editor.state.collectAsStateWithLifecycle()
                        val runtime by editor.runtime.collectAsStateWithLifecycle()
                        val catalog by rememberEditorCatalog()
                        val frame = state
                        val display = remember(frame, catalog) { frame.forDisplay(catalog) }
                        DarktableTheme {
                            Box(Modifier.drawWithContent {
                                drawContent()
                                if(frame === editor.state.value) onDraw?.invoke(frame)
                            }) {
                                EditorWorkspace(display, runtime, {}, {}, editor::undo, editor::redo,
                                    editor::cancel, editor::open, editor::selectModule, editor::setModuleEnabled
                                ) { module, query ->
                                    ModuleControls(module, module.enabled, true, editor::selectModule,
                                        editor::newInstance, editor::setModuleEnabled, editor::setParameter,
                                        editor::setCurve, editor::setCrop, editor::setRgbCurveOptions,
                                        editor::setWhiteBalanceGains, editor::setWhiteBalanceSetting,
                                        editor::setWhiteBalanceTemperature, editor::setTextParameter,
                                        controlQuery = query, showHeader = false)
                                }
                            }
                        }
                    }
                }
                runBlocking {
                    withTimeout(120_000) { check(editor.runtime.first { !it.checking }.available) }
                    instrumentation.waitForIdleSync()
                    val cpu = Process.getElapsedCpuTime()
                    val start = SystemClock.elapsedRealtimeNanos()
                    measureResources(diagnostics) { edit(input, output, report) }
                    metrics.put("workflowNs", SystemClock.elapsedRealtimeNanos() - start)
                    metrics.put("workflowCpuMs", Process.getElapsedCpuTime() - cpu)
                }
            }
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(output.path, options)
            check(options.outMimeType == "image/png" && options.outWidth > 0 && options.outHeight > 0)
            report.put("width", options.outWidth).put("height", options.outHeight)
            options.inJustDecodeBounds = false
            options.inSampleSize = 8
            checkNotNull(BitmapFactory.decodeFile(output.path, options)).recycle()
            check(sha256(input) == hash)
            check(sha256(File(context.cacheDir, "raw-sources/$hash.${input.extension}")) == hash)
            report.put("sourceSha256", hash)
        } finally {
            check(output.delete() || !output.exists())
        }
        instrumentation.sendStatus(2, Bundle().apply { putString("darktableBenchmark", report.toString()) })
    }

    private suspend fun edit(input: File, output: File, report: JSONObject) {
        fun uri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.benchmark", file)
        val source = uri(input)
        val target = uri(output)
        val first = measure("firstPreview") { open(source) }
        check(first.history?.position == 0 && first.modules.any { it.operation == "demosaic" && it.enabled })
        val exposure = first.modules.single { it.operation == "exposure" }.parameters.single { it.name == "exposure" }
        val baseline = digest(first.preview)
        report.put("previewWidth", first.preview.width).put("previewHeight", first.preview.height)
            .put("baseline", baseline).put("exposure", exposure.value)
            .put("modules", digest(first.modules.filter { it.enabled }.joinToString(",") { it.operation }.toByteArray()))
        val edited = measure("exposure") { setParameter("exposure", "exposure", exposure.value + 1.0) }
        check(edited.modules.single { it.operation == "exposure" }.parameters.single { it.name == "exposure" }
            .value.toFloat() == (exposure.value + 1.0).toFloat())
        val changed = digest(edited.preview)
        check(edited.history?.position == 1 && baseline != changed)
        report.put("edited", changed)
        val undo = measure("undo") { undo() }
        check(undo.history?.position == 0 && digest(undo.preview) == baseline)
        val redo = measure("redo") { redo() }
        check(redo.history?.position == 1 && digest(redo.preview) == changed)
        val png = redo.exportFormats.single { it.id == "png" }
        val exported = measure("export") { export(target, png, 95, redo.sessionId, source) }
        check(exported.notice == context.getString(R.string.export_complete) && output.length() > 0)
    }

    // stop at the draw containing the new state, excluding the pixel checks
    private suspend fun measure(name: String, action: EditorViewModel.() -> Unit): EditorState.Ready =
        withContext(Dispatchers.Main) {
            val drawn = CompletableDeferred<EditorState.Ready>()
            val cpu = Process.getElapsedCpuTime()
            val start = SystemClock.elapsedRealtimeNanos()
            editor.action()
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
                withTimeout(300_000) { drawn.await() }
            } finally {
                onDraw = null
            }
        }

    private suspend fun measureResources(enabled: Boolean, block: suspend () -> Unit) = coroutineScope {
        if(!enabled) return@coroutineScope block()
        fun cacheBytes() = context.cacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        metrics.put("cacheBeforeBytes", cacheBytes()).put("freeBeforeBytes", context.filesDir.usableSpace)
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
            .put("cacheAfterBytes", cacheBytes()).put("freeAfterBytes", context.filesDir.usableSpace)
    }

    private fun sha256(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val bytes = ByteArray(65536)
            while(true) {
                val size = stream.read(bytes)
                if(size < 0) break
                hash.update(bytes, 0, size)
            }
        }
        return hex(hash.digest())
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
