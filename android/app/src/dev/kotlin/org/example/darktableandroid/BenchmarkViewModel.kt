/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

internal data class BenchmarkState(
    val running: Boolean = false,
    val mode: BenchmarkMode = BenchmarkMode.QUICK,
    val stopping: Boolean = false,
    val saving: Boolean = false,
    val stage: Int = R.string.b1_prepare,
    val fixture: String = "",
    val completed: Int = 0,
    val report: JSONObject? = null,
    val message: Int? = null,
)

internal class BenchmarkStore(file: File) {
    private val checkpoint = AtomicFile(file)

    fun save(report: JSONObject) {
        val bytes = report.toString().toByteArray()
        val output = checkpoint.startWrite()
        try {
            output.write(bytes)
            checkpoint.finishWrite(output)
        } catch(failure: IOException) {
            checkpoint.failWrite(output)
            throw failure
        }
    }

    fun restore(exitReason: (JSONObject) -> String? = { null }): JSONObject? {
        if(!checkpoint.baseFile.exists()) return null
        val report = JSONObject(String(checkpoint.readFully(), Charsets.UTF_8))
        check(report.getString("schema") in setOf(PHONE_SCHEMA, LEGACY_PHONE_SCHEMA))
        if(report.getString("phase") == "running") {
            report.put("phase", "interrupted").put("androidExecution", "INCOMPLETE")
            exitReason(report)?.let { report.put("exitReason", it) }
            report.remove("pid")
            report.remove("started")
            save(report)
        }
        return report
    }
}

internal class BenchmarkViewModel(
    private val app: Application,
    private val editor: EditorViewModel,
) : ViewModel() {
    val benchmark = EditorBenchmark(app, editor, profilePipeline = true)
    val state = MutableStateFlow(BenchmarkState(saving = true))
    private val store = BenchmarkStore(File(app.noBackupFilesDir, "b1-latest.json"))
    private var run: Job? = null

    init {
        require(editor.sourceCache == File(app.cacheDir, "b1/sources"))
        viewModelScope.launch(Dispatchers.IO) {
            state.value = try {
                BenchmarkState(report = store.restore(::exitReason))
            } catch(_: Exception) {
                BenchmarkState(message = R.string.b1_storage_error)
            }
        }
    }

    // Only associate an OS exit record with the process that wrote a running
    // checkpoint. No stack trace, log, PID or absolute timestamp is exported.
    private fun exitReason(report: JSONObject): String? {
        if(Build.VERSION.SDK_INT < 30) return null
        val pid = report.optInt("pid")
        val started = report.optLong("started")
        if(pid <= 0 || started <= 0) return null
        val exits = runCatching {
            app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(app.packageName, pid, 4)
        }.getOrNull() ?: return null
        val exit = exits.firstOrNull {
            it.pid == pid && it.processName == app.packageName && it.timestamp >= started
        } ?: return null
        return when(exit.reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "lowMemory"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "nativeCrash"
            ApplicationExitInfo.REASON_CRASH -> "crash"
            ApplicationExitInfo.REASON_ANR -> "anr"
            else -> "other"
        }
    }

    fun resume() {
        val previous = state.value.report ?: return
        if(previous.canResume()) start(previous.benchmarkMode(), previous)
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun start(mode: BenchmarkMode, previous: JSONObject? = null) {
        if(state.value.running || state.value.saving || run?.isActive == true) return
        state.value = BenchmarkState(running = true, mode = mode, completed = previous?.completedTrials() ?: 0)
        // Even an immediate Back press must reach the final checkpoint and clear running.
        run = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            val report = previous?.let { JSONObject(it.toString()) }
                ?: JSONObject().put("schema", PHONE_SCHEMA).put("package", "NOT AUDITED")
                    .put("mode", mode.name.lowercase()).put("segment", 1)
                    .put("variant", if(BuildConfig.DEBUG) "devDebug" else "devRelease")
                    .put("process", "shared").put("diagnostics", true)
                    .put("unmeasured", JSONArray(listOf("coldStart", "warmStart", "systemCrashAndAnrEvents")))
                    .put("edit", "exposure +1 EV").put("export", "PNG full size, quality 95")
            var failure = "runtime"
            val directory = File(app.cacheDir, "b1/inputs")
            var compatible = previous == null
            try {
                ensureActive()
                withTimeout(120_000) { check(editor.runtime.first { !it.checking }.available) }
                val device = JSONObject().put("model", Build.MODEL).put("api", Build.VERSION.SDK_INT)
                    .put("abi", Build.SUPPORTED_ABIS.first()).put("pageSize", Os.sysconf(OsConstants._SC_PAGESIZE))
                val hash = benchmarkSha256(File(app.applicationInfo.sourceDir))
                if(previous != null) {
                    if(!report.compatibleWith(hash, device)) return@launch
                    compatible = true
                    report.put("segment", report.getInt("segment") + 1)
                    report.put("previousStop", JSONObject(report, arrayOf("phase", "error", "exitReason",
                        "stopReading", "activeFixture", "activeTrial", "activeMode", "activeStep")))
                    for(key in listOf("error", "exitReason", "stopReading")) report.remove(key)
                }
                report.put("phase", "running").put("androidExecution", "IN PROGRESS")
                    .put("pid", Process.myPid()).put("started", System.currentTimeMillis())
                    .put("device", device).put("apkSha256", hash)
                for(key in listOf("activeStep", "activeMode", "activeTrial")) report.remove(key)
                store.save(report)
                val initial = reading()
                initial.checkSafe(report.optInt("powerSource", initial.plugged), betweenSessions = true)
                check(directory.isDirectory || directory.mkdirs())
                directory.listFiles()?.filter { it.extension in setOf("part", "png") }?.forEach { check(it.delete()) }
                for(input in BenchmarkInput.entries) {
                    if(report.optJSONObject("benchmarks")?.optJSONObject(input.format)
                        ?.optJSONArray("trials")?.length() == mode.trials) continue
                    failure = if(input == BenchmarkInput.RAF) "raf" else "fixtures"
                    state.update { it.copy(fixture = input.name) }
                    report.put("activeFixture", input.format)
                    input.prepare(app, directory)
                }
                failure = "measurement"
                runBenchmarkSuite(report, ::reading, { input, diagnostics ->
                    benchmark.sample(input.file(directory), input.hash, diagnostics) { step ->
                        report.put("activeStep", step)
                    }.also { report.remove("activeStep") }
                }) { count ->
                    ensureActive()
                    store.save(report)
                    state.update { it.copy(completed = count, stage = R.string.b1_measuring,
                        fixture = report.getString("activeFixture").uppercase()) }
                }
                ensureActive()
                report.put("phase", "complete").put("androidExecution", when {
                    mode == BenchmarkMode.QUICK -> "QUICK CHECK"
                    report.getInt("segment") > 1 -> "SEGMENTED"
                    else -> "PASS"
                })
            } catch(error: Exception) {
                val reason = if(!isActive) "cancelled" else when(error) {
                    is TimeoutCancellationException -> "timeout"
                    is CancellationException -> "cancelled"
                    is BenchmarkStop -> {
                        report.put("stopReading", error.reading.toJson())
                        error.reason
                    }
                    is IOException -> if(failure == "raf") "raf" else "storage"
                    else -> failure
                }
                report.put("phase", if(reason == "cancelled") "cancelled" else "failed")
                    .put("androidExecution", "INCOMPLETE").put("error", reason)
            } finally {
                if(!compatible) {
                    state.value = BenchmarkState(report = previous, message = R.string.b1_incompatible)
                } else {
                    for(input in BenchmarkInput.entries) {
                        File(editor.sourceCache, "${input.hash}.${input.format}").delete()
                    }
                    report.remove("pid")
                    report.remove("started")
                    val message = try {
                        store.save(report)
                        null
                    } catch(_: IOException) {
                        R.string.b1_storage_error
                    }
                    state.value = BenchmarkState(report = report, message = message)
                }
            }
        }
    }

    fun cancel() {
        if(!state.value.running) return
        state.update { if(it.running) it.copy(stopping = true) else it }
        run?.cancel()
    }

    fun saveTo(uri: Uri) {
        val snapshot = state.value
        val report = snapshot.report ?: return
        if(snapshot.running || snapshot.saving) return
        state.value = snapshot.copy(saving = true, message = null)
        viewModelScope.launch(Dispatchers.IO) {
            val message = try {
                require(uri.scheme == "content")
                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                    it.write(report.toString(2).toByteArray())
                }
                R.string.b1_saved
            } catch(_: Exception) {
                R.string.b1_save_error
            }
            state.update { it.copy(saving = false, message = message) }
        }
    }

    private fun reading(): BenchmarkReading {
        val status = checkNotNull(app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))
        check(status.hasExtra(BatteryManager.EXTRA_TEMPERATURE) && status.hasExtra(BatteryManager.EXTRA_PLUGGED))
        val thermalStatus = if(Build.VERSION.SDK_INT >= 29)
            app.getSystemService(PowerManager::class.java).currentThermalStatus else -1
        val memory = ActivityManager.MemoryInfo()
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        return BenchmarkReading(status.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0),
            status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
            status.getIntExtra(BatteryManager.EXTRA_HEALTH, 0) == BatteryManager.BATTERY_HEALTH_OVERHEAT,
            thermalStatus, memory.lowMemory, Debug.getNativeHeapAllocatedSize(), memory.totalMem)
    }
}
