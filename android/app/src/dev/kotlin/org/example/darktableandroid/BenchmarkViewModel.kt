/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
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

    fun restore(): JSONObject? {
        if(!checkpoint.baseFile.exists()) return null
        val report = JSONObject(String(checkpoint.readFully(), Charsets.UTF_8))
        check(report.getString("schema") == PHONE_SCHEMA)
        if(report.getString("phase") == "running") {
            report.put("phase", "interrupted").put("androidExecution", "INCOMPLETE")
            save(report)
        }
        return report
    }
}

internal class BenchmarkViewModel(
    private val app: Application,
    private val editor: EditorViewModel,
) : ViewModel() {
    val benchmark = EditorBenchmark(app, editor)
    val state = MutableStateFlow(BenchmarkState(saving = true))
    private val store = BenchmarkStore(File(app.noBackupFilesDir, "b1-latest.json"))
    private var run: Job? = null

    init {
        require(editor.sourceCache == File(app.cacheDir, "b1/sources"))
        viewModelScope.launch(Dispatchers.IO) {
            state.value = try {
                BenchmarkState(report = store.restore())
            } catch(_: Exception) {
                BenchmarkState(message = R.string.b1_storage_error)
            }
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun start() {
        if(state.value.running || state.value.saving || run?.isActive == true) return
        state.value = BenchmarkState(running = true)
        // Even an immediate Back press must reach the final checkpoint and clear running.
        run = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            val report = JSONObject().put("schema", PHONE_SCHEMA).put("phase", "running")
                .put("androidExecution", "IN PROGRESS").put("package", "NOT AUDITED")
                .put("variant", if(BuildConfig.DEBUG) "devDebug" else "devRelease")
                .put("process", "shared").put("diagnostics", true)
                .put("unmeasured", JSONArray(listOf("coldStart", "warmStart", "systemCrashAndAnrEvents")))
                .put("edit", "exposure +1 EV").put("export", "PNG full size, quality 95")
            var failure = "runtime"
            val directory = File(app.cacheDir, "b1/inputs")
            try {
                ensureActive()
                store.save(report)
                withTimeout(120_000) { check(editor.runtime.first { !it.checking }.available) }
                report.put("device", JSONObject().put("model", Build.MODEL).put("api", Build.VERSION.SDK_INT)
                    .put("abi", Build.SUPPORTED_ABIS.first()).put("pageSize", Os.sysconf(OsConstants._SC_PAGESIZE)))
                report.put("apkSha256", benchmarkSha256(File(app.applicationInfo.sourceDir)))
                check(directory.isDirectory || directory.mkdirs())
                // Only this screen writes to this private folder. Remove interrupted copies and exports.
                directory.listFiles()?.filter { it.extension in setOf("part", "png") }?.forEach { check(it.delete()) }
                for(input in BenchmarkInput.entries) {
                    failure = if(input == BenchmarkInput.RAF) "raf" else "fixtures"
                    state.update { it.copy(fixture = input.name) }
                    report.put("activeFixture", input.format)
                    input.prepare(app, directory)
                }
                failure = "measurement"
                runBenchmarkSuite(report, ::battery, { input, diagnostics ->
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
                report.put("phase", "complete").put("androidExecution", "PASS")
            } catch(error: Exception) {
                val reason = if(!isActive) "cancelled" else when(error) {
                    is TimeoutCancellationException -> "timeout"
                    is CancellationException -> "cancelled"
                    is Overheating -> "heat"
                    is PowerChanged -> "power"
                    is IOException -> if(failure == "raf") "raf" else "storage"
                    else -> failure
                }
                report.put("phase", if(reason == "cancelled") "cancelled" else "failed")
                    .put("androidExecution", "INCOMPLETE").put("error", reason)
            } finally {
                for(input in BenchmarkInput.entries) {
                    File(editor.sourceCache, "${input.hash}.${input.format}").delete()
                }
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

    private fun battery(): BatteryReading {
        val status = checkNotNull(app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))
        check(status.hasExtra(BatteryManager.EXTRA_TEMPERATURE) && status.hasExtra(BatteryManager.EXTRA_PLUGGED))
        val severe = Build.VERSION.SDK_INT >= 29 &&
            app.getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        return BatteryReading(status.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0),
            status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0), severe ||
                status.getIntExtra(BatteryManager.EXTRA_HEALTH, 0) == BatteryManager.BATTERY_HEALTH_OVERHEAT)
    }
}
