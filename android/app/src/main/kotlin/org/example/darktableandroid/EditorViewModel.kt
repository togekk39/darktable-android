/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.example.darktableandroid.nativecore.EditorModule
import org.example.darktableandroid.nativecore.EditHistory
import org.example.darktableandroid.nativecore.CurvePoint
import org.example.darktableandroid.nativecore.CropRect
import org.example.darktableandroid.nativecore.curveCoordinates
import org.example.darktableandroid.nativecore.ExportFormat
import org.example.darktableandroid.nativecore.ExportSettings
import org.example.darktableandroid.nativecore.NativeCore
import org.example.darktableandroid.nativecore.RuntimeAssets
import org.example.darktableandroid.nativecore.parseExportFormats
import org.example.darktableandroid.nativecore.parseEditHistory
import org.example.darktableandroid.nativecore.ModuleSnapshots
import org.example.darktableandroid.nativecore.instanceSource
import org.example.darktableandroid.nativecore.retainModuleSelection
import org.example.darktableandroid.nativecore.previewArgbPixels
import org.example.darktableandroid.nativecore.accepts
import org.example.darktableandroid.nativecore.textParameterForWrite
import org.example.darktableandroid.nativecore.MaskPhotoPoints
import org.example.darktableandroid.nativecore.parseMaskPhotoPoints
import org.example.darktableandroid.storage.IMAGE_COPY_BUFFER_SIZE
import org.example.darktableandroid.storage.UriCache
import org.example.darktableandroid.storage.ToolAssetCache

sealed interface EditorState {
    data object Empty : EditorState
    data class Working(val stage: Stage, val previous: Ready? = null) : EditorState
    data class Ready(
        val source: Uri,
        val sessionId: Long,
        val preview: Bitmap,
        val modules: List<EditorModule>,
        val exportFormats: List<ExportFormat>,
        val notice: String? = null,
        val history: EditHistory? = null,
        val selectedModule: String? = null,
        val toneSample: ToneEqualizerSample? = null,
        val previewCurrent: Boolean = true,
        val maskPhotoSelection: MaskPhotoSelection? = null,
        val sourceName: String? = null,
    ) : EditorState
    data class Failed(val source: Uri?, val message: String) : EditorState
    enum class Stage { COPYING, DECODING, RENDERING, SAMPLING, MASK_LOADING, TONE_ADJUSTING, EDITING, EXPORTING, CANCELLING }
}

data class RuntimeAvailability(val checking: Boolean = true, val available: Boolean = false, val message: String? = null)

// owned by one diagnostic request, read after the completed export is drawn
internal class ExportMeasurement(val exportImage: (Long, String, String, Int) -> LongArray) {
    lateinit var stages: LongArray
    var nativeNs = 0L
    var publishNs = 0L
}

internal class PreviewMeasurement(val renderPreview: (Long, Int, Int, IntArray) -> ByteArray) {
    val durations = mutableMapOf<String, Long>()
    var rendered = false
    var controlsReused = false
}

private inline fun <T> PreviewMeasurement?.timed(key: String, block: () -> T): T {
    if(this == null) return block()
    val start = SystemClock.elapsedRealtimeNanos()
    return block().also { durations[key] = SystemClock.elapsedRealtimeNanos() - start }
}

internal fun initializeEditorRuntime(context: Context, capabilities: () -> Int = { NativeCore.capabilities() }): RuntimeAvailability {
    val initialization = runCatching {
        check(capabilities() and 1 != 0) { context.getString(R.string.engine_unavailable) }
        RuntimeAssets.initializeNative(context)
    }
    return RuntimeAvailability(checking = false, available = initialization.isSuccess,
        message = initialization.exceptionOrNull()?.let { it.message ?: context.getString(R.string.operation_failed) })
}

class EditorViewModel internal constructor(application: Application, internal val sourceCache: File) :
    AndroidViewModel(application) {
    constructor(application: Application) : this(application, File(application.cacheDir, "raw-sources"))

    private val mutableState = MutableStateFlow<EditorState>(EditorState.Empty)
    val state: StateFlow<EditorState> = mutableState.asStateFlow()
    private val mutableRuntime = MutableStateFlow(RuntimeAvailability())
    val runtime: StateFlow<RuntimeAvailability> = mutableRuntime.asStateFlow()
    // A separate owner scope lets cleanup finish after Android clears the ViewModel.
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val nativeDispatcher = Dispatchers.IO.limitedParallelism(1)
    private var work: Job? = null
    private var session: NativeSession? = null
    private var pendingSource: Uri? = null
    private val generation = AtomicLong(UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE)
    private val toneSelections = AtomicLong()
    private val toneTargets = ToneAdjustmentQueue()
    private var toneWorker: Job? = null

    init {
        engineScope.launch {
            val runtime = withContext(nativeDispatcher) { initializeEditorRuntime(getApplication()) }
            mutableRuntime.value = runtime
            pendingSource?.let { pendingSource = null; if(runtime.available) open(it) }
        }
    }

    // capture the measurement when dispatching a single action on the main
    // thread. Its asynchronous work only reads the captured reference
    private var previewMeasurement: PreviewMeasurement? = null

    internal fun measurePreview(measurement: PreviewMeasurement, action: EditorViewModel.() -> Unit) {
        check(previewMeasurement == null)
        previewMeasurement = measurement
        try {
            action()
        } finally {
            previewMeasurement = null
        }
    }

    fun open(uri: Uri) {
        if(mutableRuntime.value.checking) { pendingSource = uri; return }
        if(!mutableRuntime.value.available) return
        val trace = previewMeasurement
        toneTargets.clear()
        val request = generation.incrementAndGet()
        val previousWork = work
        val previousSession = session
        session = null
        previousSession?.cancel()
        previousWork?.cancel()
        mutableState.value = EditorState.Working(EditorState.Stage.COPYING)
        work = engineScope.launch {
            var opened: NativeSession? = null
            var retained = false
            try {
                releaseAfter(previousWork, previousSession)
                ensureActive()
                val cached = trace.timed("copyNs") {
                    withContext(Dispatchers.IO) {
                        UriCache(getApplication()).copyInto(uri, sourceCache) { request != generation.get() }
                    }
                }
                ensureActive()
                mutableState.value = EditorState.Working(EditorState.Stage.DECODING)
                // Keep ownership of a returned handle even if cancellation happens during open.
                val active = trace.timed("openNs") {
                    withContext(NonCancellable) {
                        withContext(nativeDispatcher) { NativeSession(NativeCore.open(cached.file.absolutePath),
                            File(getApplication<Application>().cacheDir, "tool-assets/${UUID.randomUUID()}")) }
                    }
                }
                opened = active
                ensureActive()
                if(request != generation.get()) throw CancellationException()
                session = active
                mutableState.value = EditorState.Working(EditorState.Stage.RENDERING)
                val result = withContext(nativeDispatcher) {
                    val handle = active.handle()
                    val preview = trace.timed("previewNs") { render(handle, trace) }
                    val modules = active.controls(handle, trace)
                    EditorState.Ready(uri, request, preview, modules,
                        parseExportFormats(NativeCore.listExportFormats(handle)),
                        history = parseEditHistory(NativeCore.history(handle)), sourceName = cached.displayName)
                }
                ensureActive()
                if(request == generation.get()) {
                    retained = true
                    mutableState.value = result
                }
            } catch(_: CancellationException) {
                // The replacing request owns the screen.
            } catch(failure: Throwable) {
                if(request == generation.get()) mutableState.value = EditorState.Failed(uri, errorMessage(failure))
            } finally {
                if(!retained || request != generation.get()) {
                    if(session === opened) session = null
                    nativeCleanup { opened?.close() }
                }
            }
        }
    }

    fun setParameter(operation: String, parameter: String, value: Double) {
        if(!value.isFinite()) return
        edit { NativeCore.setParameter(it, operation, parameter, value) }
    }

    fun sampleToneEqualizer(operation: String, x: Float, y: Float, expectedSessionId: Long, expectedPreview: Bitmap) {
        val current = mutableState.value as? EditorState.Ready ?: return
        if(!current.previewCurrent || current.sessionId != expectedSessionId || current.preview !== expectedPreview ||
            !x.isFinite() || !y.isFinite() || x < 0f || x >= 1f || y < 0f || y >= 1f ||
            current.selectedModule != operation || operation.substringBefore('@') != "toneequal" ||
            current.modules.singleOrNull { it.operation == operation }?.enabled != true) return
        val active = session ?: return
        val request = generation.get()
        toneTargets.clear()
        mutableState.value = EditorState.Working(EditorState.Stage.SAMPLING,
            current.copy(toneSample = null, maskPhotoSelection = null))
        work = engineScope.launch {
            try {
                val (exposure, output) = withContext(nativeDispatcher) {
                    val handle = active.handle()
                    val input = NativeCore.sampleToneEqualizer(handle, operation, x.toDouble(), y.toDouble())
                    input to NativeCore.toneEqualizerOutput(handle, operation, input)
                }
                check(exposure.isFinite() && output.isFinite()) { "The selected area has no usable tone exposure" }
                if(request == generation.get()) {
                    val selection = toneSelections.incrementAndGet()
                    toneTargets.reset(selection)
                    mutableState.value = current.copy(notice = null, maskPhotoSelection = null,
                        toneSample = ToneEqualizerSample(current.sessionId, operation, current.preview, x, y, exposure,
                            selectionId = selection, selectedExposure = output))
                }
            } catch(_: CancellationException) {
            } catch(failure: Throwable) {
                if(request == generation.get()) mutableState.value = current.copy(toneSample = null, notice = errorMessage(failure))
            }
        }
    }

    private fun toneReady(): EditorState.Ready? = when(val current = mutableState.value) {
        is EditorState.Ready -> current
        is EditorState.Working -> current.previous.takeIf { current.stage == EditorState.Stage.TONE_ADJUSTING }
        else -> null
    }

    fun adjustToneEqualizer(sample: ToneEqualizerSample, target: Double, gesture: Long, finished: Boolean) {
        val current = toneReady() ?: return
        val selected = current.toneSample ?: return
        // The selection survives its own preview updates. Other image/tool/mask
        // changes revoke it, so an old gesture cannot affect another selection.
        if(!current.previewCurrent || selected.selectionId != sample.selectionId || sample.sessionId != current.sessionId ||
            current.selectedModule != sample.module || sample.module.substringBefore('@') != "toneequal" ||
            selected.module != sample.module || selected.exposure != sample.exposure ||
            current.modules.singleOrNull { it.operation == sample.module }?.enabled != true ||
            !sample.exposure.isFinite() || !target.isFinite() || target < sample.exposure - 2 || target > sample.exposure + 2 ||
            gesture <= 0) return
        val active = session ?: return
        if(!toneTargets.offer(selected.selectionId, target, gesture, finished)) return
        mutableState.value = EditorState.Working(EditorState.Stage.TONE_ADJUSTING,
            current.copy(toneSample = selected.copy(pendingExposure = toneTargets.pendingTarget), notice = null))
        if(toneWorker?.isActive == true) return
        val requestGeneration = generation.get()
        val worker = engineScope.launch {
            while(requestGeneration == generation.get()) {
                val request = toneTargets.take() ?: break
                val before = toneReady() ?: break
                val point = before.toneSample?.takeIf { it.selectionId == request.selectionId } ?: break
                var changed = false
                try {
                    val updated = withContext(nativeDispatcher) {
                        val handle = active.handle()
                        active.previews.clear()
                        val output = NativeCore.setToneEqualizerTarget(handle, point.module, point.exposure,
                            request.target, request.gestureId)
                        changed = true
                        check(output.isFinite()) { "The tone adjustment produced an invalid exposure" }
                        val modules = active.controls(handle)
                        val preview = render(handle)
                        before.copy(preview = preview, previewCurrent = true, modules = modules,
                            history = parseEditHistory(NativeCore.history(handle)), notice = null,
                            toneSample = point.copy(preview = preview, selectedExposure = output,
                                pendingExposure = null, feedbackRevision = request.sequence))
                    }
                    if(requestGeneration != generation.get()) break
                    if(!toneTargets.complete(request)) break
                    val ready = updated.copy(toneSample = updated.toneSample?.copy(pendingExposure = toneTargets.pendingTarget))
                    mutableState.value = if(toneTargets.hasPending)
                        EditorState.Working(EditorState.Stage.TONE_ADJUSTING, ready) else ready
                } catch(_: CancellationException) {
                    break
                } catch(failure: Throwable) {
                    if(requestGeneration == generation.get()) {
                        toneTargets.clear()
                        val recovered = withContext(nativeDispatcher) {
                            runCatching {
                                val handle = active.handle()
                                val modules = active.controls(handle)
                                val output = NativeCore.toneEqualizerOutput(handle, point.module, point.exposure)
                                before.copy(modules = modules, history = parseEditHistory(NativeCore.history(handle)),
                                    previewCurrent = before.previewCurrent && !changed,
                                    toneSample = point.takeUnless { changed }?.copy(selectedExposure = output,
                                        pendingExposure = null, feedbackRevision = request.sequence))
                            }.getOrElse { before.copy(history = null, toneSample = null,
                                previewCurrent = before.previewCurrent && !changed) }
                        }
                        recovered.toneSample?.let { toneTargets.reset(it.selectionId) }
                        mutableState.value = recovered.copy(notice = errorMessage(failure))
                    }
                    break
                }
            }
        }
        toneWorker = worker
        work = worker
    }

    fun setModuleEnabled(operation: String, enabled: Boolean) {
        edit { NativeCore.setModuleEnabled(it, operation, enabled) }
    }

    fun loadMaskPhoto(operation: String, expectedSessionId: Long, expectedPreview: Bitmap) {
        val current = mutableState.value as? EditorState.Ready ?: return
        if(!current.previewCurrent || current.sessionId != expectedSessionId || current.preview !== expectedPreview ||
            current.selectedModule != operation || current.modules.singleOrNull { it.operation == operation }?.enabled != true) return
        val active = session ?: return
        val request = generation.get()
        toneTargets.clear()
        mutableState.value = EditorState.Working(EditorState.Stage.MASK_LOADING,
            current.copy(toneSample = null, maskPhotoSelection = null))
        work = engineScope.launch {
            try {
                val points = withContext(nativeDispatcher) {
                    checkNotNull(parseMaskPhotoPoints(NativeCore.maskPhotoPoints(active.handle(), operation))) {
                        "The native mask positions are invalid"
                    }
                }
                if(request == generation.get()) mutableState.value = current.copy(toneSample = null, notice = null,
                    maskPhotoSelection = MaskPhotoSelection(current.sessionId, operation, current.preview, points))
            } catch(_: CancellationException) {
            } catch(failure: Throwable) {
                if(request == generation.get()) mutableState.value = current.copy(toneSample = null,
                    maskPhotoSelection = MaskPhotoSelection(current.sessionId, operation, current.preview, MaskPhotoPoints(emptyList())),
                    notice = errorMessage(failure))
            }
        }
    }

    fun placeMaskPhoto(target: MaskPhotoTarget, x: Float, y: Float) {
        val current = mutableState.value as? EditorState.Ready ?: return
        val selection = current.maskPhotoSelection ?: return
        if(!current.previewCurrent || target.sessionId != current.sessionId || target.preview !== current.preview ||
            target.module != current.selectedModule || selection.module != target.module ||
            selection.sessionId != target.sessionId || selection.preview !== target.preview ||
            !x.isFinite() || !y.isFinite() || x < 0f || x >= 1f || y < 0f || y >= 1f ||
            current.modules.singleOrNull { it.operation == target.module }?.enabled != true) return
        val form = selection.points.forms.singleOrNull { it.id == target.formId } ?: return
        if((if(target.source) form.source else form.center) == null) return
        editWithSelection(retainMaskPhotoModule = target.module) { handle ->
            NativeCore.placeMaskPhoto(handle, target.module, target.formId, target.source, x.toDouble(), y.toDouble())
            null
        }
    }

    fun setTextParameter(operation: String, parameter: String, value: String) {
        val current = mutableState.value as? EditorState.Ready ?: return
        val control = current.modules.singleOrNull { it.operation == operation }
            ?.textParameterForWrite(parameter, value) ?: return
        if(control.accepts(value)) edit { NativeCore.setTextParameter(it, operation, parameter, value) }
    }

    fun importToolFile(operation: String, parameter: String, uri: Uri, expectedSessionId: Long) {
        val current = mutableState.value as? EditorState.Ready ?: return
        if(current.sessionId != expectedSessionId) return
        val active = session ?: return
        val control = current.modules.singleOrNull { it.operation == operation }
            ?.textParameters?.singleOrNull { it.name == parameter && it.isFile } ?: return
        val request = generation.get()
        edit { handle ->
            val file = ToolAssetCache(getApplication()).copyForNative(uri, active.assetsDirectory, control.extensions) {
                request != generation.get()
            }
            check(request == generation.get()) { "The image changed during file import" }
            check(control.accepts(file.absolutePath)) { "The imported file path exceeds the native tool buffer" }
            NativeCore.setTextParameter(handle, operation, parameter, file.absolutePath)
        }
    }

    fun selectModule(operation: String?) {
        val current = mutableState.value as? EditorState.Ready ?: return
        val selected = retainModuleSelection(current.modules, operation)
        if(operation != null && selected == null) return
        if(selected != current.selectedModule) toneTargets.clear()
        mutableState.value = current.copy(selectedModule = selected,
            maskPhotoSelection = current.maskPhotoSelection.takeIf { selected == current.selectedModule },
            toneSample = current.toneSample.takeIf { selected == current.selectedModule })
    }

    fun newInstance(operation: String) {
        val current = mutableState.value as? EditorState.Ready ?: return
        if(current.modules.instanceSource(operation) == null) return
        editWithSelection { NativeCore.newInstance(it, operation) }
    }

    fun setCurve(operation: String, channel: Int, interpolation: Int, nodes: List<CurvePoint>) {
        val coordinates = curveCoordinates(nodes)
        edit { NativeCore.setCurve(it, operation, channel, interpolation, coordinates) }
    }

    fun setCrop(operation: String, bounds: CropRect) {
        edit { NativeCore.setCrop(it, operation, bounds.left, bounds.top, bounds.right, bounds.bottom) }
    }

    fun setRgbCurveOptions(operation: String, mode: Int, preserveColors: Int) {
        val current = mutableState.value as? EditorState.Ready ?: return
        val options = current.modules.firstOrNull { it.operation == operation }?.rgbCurveOptions ?: return
        if(options.accepts(mode, preserveColors)) edit { NativeCore.setRgbCurveOptions(it, operation, mode, preserveColors) }
    }

    fun setWhiteBalanceGains(operation: String, gains: FloatArray) {
        val current = mutableState.value as? EditorState.Ready ?: return
        val balance = current.modules.firstOrNull { it.operation == operation }?.whiteBalance ?: return
        val captured = gains.copyOf()
        if(balance.acceptsGains(captured)) edit { NativeCore.setWhiteBalanceGains(it, operation, captured) }
    }

    fun setWhiteBalanceSetting(operation: String, setting: Int) {
        val current = mutableState.value as? EditorState.Ready ?: return
        val balance = current.modules.firstOrNull { it.operation == operation }?.whiteBalance ?: return
        if(balance.acceptsSetting(setting)) edit { NativeCore.setWhiteBalanceSetting(it, operation, setting) }
    }

    fun setWhiteBalancePreset(operation: String, preset: Int, tuning: Int) {
        val current = mutableState.value as? EditorState.Ready ?: return
        val balance = current.modules.singleOrNull { it.operation == operation }?.whiteBalance ?: return
        if(balance.acceptsPreset(preset, tuning)) edit { NativeCore.setWhiteBalancePreset(it, operation, preset, tuning) }
    }

    fun setWhiteBalanceTemperature(operation: String, kelvin: Double, tint: Double) {
        val current = mutableState.value as? EditorState.Ready ?: return
        val temperature = current.modules.firstOrNull { it.operation == operation }?.whiteBalance?.temperature ?: return
        if(temperature.accepts(kelvin, tint)) edit { NativeCore.setWhiteBalanceTemperature(it, operation, kelvin, tint) }
    }

    fun undo() {
        if((mutableState.value as? EditorState.Ready)?.history?.canUndo != true) return
        editWithSelection(historyMove = true) { NativeCore.undo(it); null }
    }

    fun redo() {
        if((mutableState.value as? EditorState.Ready)?.history?.canRedo != true) return
        editWithSelection(historyMove = true) { NativeCore.redo(it); null }
    }

    fun refreshPreview() = editWithSelection(changesNativeState = false) { null }

    private fun edit(change: (Long) -> Unit) = editWithSelection { handle -> change(handle); null }

    private fun editWithSelection(changesNativeState: Boolean = true, retainMaskPhotoModule: String? = null,
                                  historyMove: Boolean = false,
                                  change: (Long) -> String?) {
        val trace = previewMeasurement
        val current = mutableState.value as? EditorState.Ready ?: return
        val currentSession = session ?: return
        toneTargets.clear()
        val request = generation.get()
        mutableState.value = EditorState.Working(EditorState.Stage.EDITING, current)
        work = engineScope.launch {
            var preferredSelection: String? = null
            var changed = false
            try {
                val updated = withContext(nativeDispatcher) {
                    val handle = currentSession.handle()
                    preferredSelection = trace.timed("changeNs") { change(handle) }
                    changed = changesNativeState
                    val modules = currentSession.controls(handle, trace)
                    val history = trace.timed("historyNs") { parseEditHistory(NativeCore.history(handle)) }
                    val preview = trace.timed("previewNs") {
                        currentSession.previews.render(current, modules, history, historyMove) {
                            render(handle, trace)
                        }
                    }
                    val maskSelection = retainMaskPhotoModule?.let { operation ->
                        runCatching {
                            parseMaskPhotoPoints(NativeCore.maskPhotoPoints(handle, operation))?.let { points ->
                                MaskPhotoSelection(current.sessionId, operation, preview, points)
                            }
                        }.getOrNull()
                    }
                    current.copy(preview = preview, previewCurrent = true, modules = modules,
                        toneSample = null, maskPhotoSelection = maskSelection,
                        history = history, notice = null,
                        selectedModule = retainModuleSelection(modules, preferredSelection ?: current.selectedModule))
                }
                if(request == generation.get()) mutableState.value = updated
            } catch(_: CancellationException) {
            } catch(failure: Throwable) {
                if(request == generation.get()) {
                    // A native edit may have committed before preview rendering failed.
                    // Keep history controls and tool values aligned with that session.
                    val recovered = withContext(nativeDispatcher) {
                        currentSession.previews.clear()
                        runCatching {
                            val handle = currentSession.handle()
                            val modules = currentSession.controls(handle)
                            current.copy(modules = modules, history = parseEditHistory(NativeCore.history(handle)),
                                maskPhotoSelection = current.maskPhotoSelection.takeUnless { changed },
                                toneSample = current.toneSample.takeUnless { changed },
                                previewCurrent = current.previewCurrent && !changed,
                                selectedModule = retainModuleSelection(modules, preferredSelection ?: current.selectedModule))
                        }.getOrElse { current.copy(history = null, toneSample = current.toneSample.takeUnless { changed },
                            maskPhotoSelection = current.maskPhotoSelection.takeUnless { changed },
                            previewCurrent = current.previewCurrent && !changed) }
                    }
                    if(request == generation.get()) {
                        recovered.toneSample?.let { toneTargets.reset(it.selectionId) }
                        mutableState.value = recovered.copy(notice = errorMessage(failure))
                    }
                }
            }
        }
    }

    /** target must be the new document returned by this app's ACTION_CREATE_DOCUMENT request. */
    fun export(target: Uri, format: ExportFormat, quality: Int, expectedSessionId: Long, expectedSource: Uri) =
        export(target, format, quality, null, false, expectedSessionId, expectedSource)

    internal fun export(target: Uri, format: ExportFormat, quality: Int, expectedSessionId: Long,
                        expectedSource: Uri, measurement: ExportMeasurement) =
        export(target, format, quality, null, false, expectedSessionId, expectedSource, measurement)

    /** Decode now so a caller cannot mutate settings while the export job is queued. */
    fun export(target: Uri, format: ExportFormat, settings: IntArray, expectedSessionId: Long, expectedSource: Uri) =
        export(target, format, 95, ExportSettings.fromNativeArray(settings), true, expectedSessionId, expectedSource)

    private fun export(target: Uri, format: ExportFormat, quality: Int, settings: ExportSettings?,
                       extended: Boolean, expectedSessionId: Long, expectedSource: Uri,
                       measurement: ExportMeasurement? = null) {
        val current = mutableState.value as? EditorState.Ready
        val currentSession = session
        if(target == expectedSource || target == current?.source) {
            if(current != null) mutableState.value = current.copy(
                notice = getApplication<Application>().getString(R.string.source_overwrite))
            return
        }
        if(current == null || currentSession == null || current.sessionId != expectedSessionId || current.source != expectedSource) {
            engineScope.launch { removeNewExport(target) }
            if(current != null) mutableState.value = current.copy(
                notice = getApplication<Application>().getString(R.string.export_source_changed))
            return
        }
        val request = generation.get()
        mutableState.value = EditorState.Working(EditorState.Stage.EXPORTING, current)
        work = engineScope.launch {
            var temporary: File? = null
            var committed = false
            var failureMessage: String? = null
            try {
                withContext(nativeDispatcher) {
                    currentSession.previews.clear()
                    // Reuse the current session's advertised encoder, not metadata reconstructed
                    // after a document-picker or activity recreation.
                    val installed = checkNotNull(current.exportFormats.firstOrNull { it.id == format.id }) {
                        "The selected export format is unavailable"
                    }
                    if(extended) check(settings != null && installed.options?.isValid(settings) == true) {
                        "The selected export settings are unavailable"
                    }
                    val extension = installed.extension.filter(Char::isLetterOrDigit).take(12).ifEmpty { "export" }
                    temporary = File.createTempFile("darktable-export-", ".$extension", getApplication<Application>().cacheDir)
                    val start = if(measurement != null) SystemClock.elapsedRealtimeNanos() else 0L
                    if(extended) NativeCore.exportWithSettings(currentSession.handle(), temporary!!.absolutePath,
                        installed.id, checkNotNull(settings).toNativeArray())
                    else if(measurement != null) measurement.stages = measurement.exportImage(
                        currentSession.handle(), temporary!!.absolutePath, installed.id, quality.coerceIn(0, 100))
                    else NativeCore.exportImage(currentSession.handle(), temporary!!.absolutePath,
                        installed.id, quality.coerceIn(0, 100))
                    if(measurement != null) measurement.nativeNs = SystemClock.elapsedRealtimeNanos() - start
                    ensureActive()
                    check(temporary!!.length() > 0L) { "The export encoder produced an empty file" }
                    val publishStart = if(measurement != null) SystemClock.elapsedRealtimeNanos() else 0L
                    getApplication<Application>().contentResolver.openOutputStream(target, "wt").use { output ->
                        checkNotNull(output) { "The document provider returned no output stream" }
                        temporary!!.inputStream().buffered().use { input ->
                            val buffer = ByteArray(IMAGE_COPY_BUFFER_SIZE)
                            while(true) {
                                ensureActive()
                                val count = input.read(buffer)
                                if(count < 0) break
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    if(measurement != null) measurement.publishNs = SystemClock.elapsedRealtimeNanos() - publishStart
                    ensureActive()
                    committed = true
                }
            } catch(_: CancellationException) {
            } catch(failure: Throwable) {
                failureMessage = errorMessage(failure)
            } finally {
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { temporary?.delete() }
                    if(!committed) removeNewExport(target)
                    if(request == generation.get()) mutableState.value = current.copy(
                        notice = if(committed) getApplication<Application>().getString(R.string.export_complete)
                                 else failureMessage)
                }
            }
        }
    }

    private suspend fun removeNewExport(target: Uri) = withContext(NonCancellable + Dispatchers.IO) {
        // Providers can reject deletion; never attempt to delete a source or any unrelated document.
        runCatching { DocumentsContract.deleteDocument(getApplication<Application>().contentResolver, target) }
        Unit
    }

    fun cancel(showState: Boolean = true) {
        if(showState) {
            val active = mutableState.value as? EditorState.Working ?: return
            if(active.stage == EditorState.Stage.CANCELLING) return
            if(active.stage == EditorState.Stage.EXPORTING) {
                // mobile/core/dt_mobile.c:483 cancels the entire session permanently
                // keep the history and discard the private export when the encoder returns
                mutableState.value = EditorState.Working(EditorState.Stage.CANCELLING, active.previous)
                work?.cancel()
                return
            }
        }
        pendingSource = null
        toneTargets.clear()
        val request = generation.incrementAndGet()
        val previousWork = work
        val previousSession = session
        session = null
        previousSession?.cancel()
        previousWork?.cancel()
        if(showState) mutableState.value = EditorState.Working(EditorState.Stage.CANCELLING)
        work = engineScope.launch {
            releaseAfter(previousWork, previousSession)
            if(showState && request == generation.get()) mutableState.value = EditorState.Empty
        }
    }

    internal suspend fun closeSession() = withContext(Dispatchers.Main.immediate) {
        cancel(false)
        work?.join()
        mutableState.value = EditorState.Empty
    }

    private fun render(handle: Long, trace: PreviewMeasurement? = null): Bitmap {
        val dimensions = IntArray(2)
        val rgba = if(trace == null) NativeCore.renderPreview(handle, 2048, 2048, dimensions)
        else {
            trace.rendered = true
            trace.renderPreview(handle, 2048, 2048, dimensions)
        }
        val width = dimensions[0]
        val height = dimensions[1]
        check(width in 1..2048 && height in 1..2048 && rgba.size.toLong() == width.toLong() * height * 4) {
            "The native renderer returned invalid preview dimensions"
        }
        return Bitmap.createBitmap(previewArgbPixels(rgba), width, height, Bitmap.Config.ARGB_8888)
    }

    private suspend fun releaseAfter(previousWork: Job?, previousSession: NativeSession?) = withContext(NonCancellable) {
        previousWork?.join()
        withContext(nativeDispatcher) { previousSession?.close() }
    }

    private suspend fun nativeCleanup(block: () -> Unit) = withContext(NonCancellable) {
        withContext(nativeDispatcher) { block() }
    }

    private fun errorMessage(failure: Throwable) = failure.message ?: getApplication<Application>().getString(R.string.operation_failed)

    override fun onCleared() {
        cancel(false)
        work?.invokeOnCompletion { engineScope.cancel() }
        super.onCleared()
    }
}

/** Only the owning job uses the handle; close waits for that job to finish. */
private class NativeSession(private var pointer: Long, val assetsDirectory: File) {
    val previews = PreviewHistory()
    private val modules = ModuleSnapshots()
    fun controls(handle: Long, trace: PreviewMeasurement? = null) = trace.timed("controlsNs") {
        val parts = if(trace != null) LongArray(6) else null
        val bytes = NativeCore.moduleBytes(handle, parts)
        val result = trace.timed("controlsReadNs") { modules.read(bytes) }
        if(trace != null && parts != null) {
            trace.durations["controlsBuildNs"] = parts[0]
            trace.durations["controlsCopyNs"] = parts[1]
            trace.durations["controlsGeometryNs"] = parts[2]
            trace.durations["controlsScalarNs"] = parts[3]
            trace.durations["controlsBlendingNs"] = parts[4]
            trace.durations["controlsDetailNs"] = parts[5]
            trace.controlsReused = modules.reused
        }
        result
    }
    init { check(pointer != 0L) { "The native engine returned an invalid session" } }
    @Synchronized fun handle(): Long = pointer.also { check(it != 0L) { "The image session is closed" } }
    @Synchronized fun cancel() { if(pointer != 0L) NativeCore.cancel(pointer) }
    @Synchronized fun close() {
        previews.clear()
        modules.clear()
        if(pointer != 0L) {
            val closing = pointer
            pointer = 0L
            try { NativeCore.close(closing) } finally { assetsDirectory.deleteRecursively() }
        }
    }
}
