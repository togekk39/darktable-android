/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal const val BENCHMARK_TRIALS = 20
internal const val PHONE_SCHEMA = "darktable.android.on-device.v2"
internal const val LEGACY_PHONE_SCHEMA = "darktable.android.on-device.v1"

internal enum class BenchmarkMode(val trials: Int) {
    QUICK(1), FULL(BENCHMARK_TRIALS);

    val total get() = trials * BenchmarkInput.entries.size
}

internal fun JSONObject.benchmarkMode() =
    if(optString("mode") == "quick") BenchmarkMode.QUICK else BenchmarkMode.FULL

internal fun JSONObject.completedTrials() = BenchmarkInput.entries.sumOf {
    optJSONObject("benchmarks")?.optJSONObject(it.format)?.optJSONArray("trials")?.length() ?: 0
}

internal fun JSONObject.canResume(): Boolean =
    optString("schema") == PHONE_SCHEMA && optString("phase") in setOf("cancelled", "interrupted", "failed") &&
        optString("mode") in setOf("quick", "full") && has("apkSha256") && has("powerSource") &&
        completedTrials() in 1 until benchmarkMode().total

internal fun JSONObject.compatibleWith(apkHash: String, device: JSONObject): Boolean {
    val original = optJSONObject("device") ?: return false
    return canResume() && optString("apkSha256") == apkHash &&
        listOf("model", "api", "abi", "pageSize").all {
            original.has(it) && original.optString(it) == device.optString(it)
        }
}

internal data class BenchmarkReading(
    val temperature: Int,
    val plugged: Int,
    val overheating: Boolean,
    val thermalStatus: Int = -1,
    val lowMemory: Boolean = false,
    val nativeBytes: Long = 0,
    val totalBytes: Long = 0,
) {
    // Limit retained allocations between sessions. A full-size render can legitimately
    // use more than this while its native session is active.
    private val retainedLimit get() = minOf(totalBytes / 4, 1L shl 30)

    fun checkSafe(powerSource: Int, betweenSessions: Boolean) {
        if(overheating || thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) throw Overheating(this)
        if(plugged != powerSource) throw PowerChanged(this)
        if(lowMemory || (betweenSessions && retainedLimit > 0 && nativeBytes >= retainedLimit))
            throw MemoryPressure(this)
    }

    fun toJson(): JSONObject = JSONObject().put("batteryDeciC", temperature).put("plugged", plugged)
        .put("batteryOverheat", overheating).put("thermalStatus", thermalStatus).put("lowMemory", lowMemory)
        .put("nativeHeapBytes", nativeBytes).put("retainedLimitBytes", retainedLimit)
}

internal sealed class BenchmarkStop(val reason: String, val reading: BenchmarkReading) : IllegalStateException()
internal class PowerChanged(reading: BenchmarkReading) : BenchmarkStop("power", reading)
internal class Overheating(reading: BenchmarkReading) : BenchmarkStop("heat", reading)
internal class MemoryPressure(reading: BenchmarkReading) : BenchmarkStop("memory", reading)

private val times = listOf("firstPreview", "exposure", "undo", "redo", "export", "workflow")
    .flatMap { listOf(it + "Ns", it + "CpuMs") }
private val resources = listOf("peakRssKiB", "sampledPeakPssKiB", "sampledPeakNativeBytes", "samples",
    "cacheBeforeBytes", "cacheAfterBytes", "freeBeforeBytes", "freeAfterBytes")

private fun summarize(trials: JSONArray): JSONObject {
    check(trials.length() == BENCHMARK_TRIALS)
    val rows = List(trials.length()) { trials.getJSONObject(it) }
    fun percentiles(keys: List<String>, read: (JSONObject, String) -> Long) = JSONObject().apply {
        for(key in keys) {
            val values = rows.map { read(it, key) }.sorted()
            fun rank(p: Int) = values[(p * values.size + 99) / 100 - 1]
            put(key, JSONObject().put("p50", rank(50)).put("p95", rank(95)))
        }
    }
    return JSONObject().put("n", rows.size)
        .put("control", percentiles(times) { row, key -> row.getJSONObject("control").getLong(key) })
        .put("diagnostics", percentiles(times + resources) { row, key -> row.getJSONObject("diagnostics").getLong(key) })
        .put("pairedOverhead", percentiles(times) { row, key ->
            row.getJSONObject("diagnostics").getLong(key) - row.getJSONObject("control").getLong(key)
        })
}

private fun BenchmarkInput.validate(result: JSONObject, diagnostics: Boolean, case: JSONObject): JSONObject {
    check(result.getString("sourceSha256") == hash && result.getBoolean("diagnostics") == diagnostics)
    check(result.getInt("width") == width && result.getInt("height") == height)
    val previewWidth = result.getInt("previewWidth")
    val previewHeight = result.getInt("previewHeight")
    check(minOf(previewWidth, previewHeight) > 0 && maxOf(previewWidth, previewHeight) in 2047..2048)
    check(result.getString("baseline") != result.getString("edited"))
    val keys = listOf("previewWidth", "previewHeight", "baseline", "edited", "modules", "exposure")
    val workload = case.optJSONObject("workload")
    if(workload == null) case.put("workload", JSONObject(result, keys.toTypedArray()))
    else check(keys.all {
        if(it == "exposure") workload.getDouble(it) == result.getDouble(it)
        else workload.get(it) == result.get(it)
    })
    val metrics = result.getJSONObject("metrics")
    for(key in if(diagnostics) times + resources else times) {
        val allowZero = key.endsWith("CpuMs") || key.startsWith("cache") || key.startsWith("free")
        check(metrics.getLong(key) >= if(allowZero) 0L else 1L)
    }
    return metrics
}

internal suspend fun runBenchmarkSuite(
    report: JSONObject,
    readDevice: () -> BenchmarkReading,
    measure: suspend (BenchmarkInput, Boolean) -> JSONObject,
    checkpoint: (completedTrials: Int) -> Unit,
) {
    val profile = report.benchmarkMode()
    val quick = profile == BenchmarkMode.QUICK
    val cases = report.optJSONObject("benchmarks") ?: JSONObject()
    val plugged = if(report.has("powerSource")) report.getInt("powerSource") else readDevice().plugged
    report.put("benchmarks", cases).put("powerSource", plugged).put("iterations", profile.trials)
    var completed = report.completedTrials()

    suspend fun run(input: BenchmarkInput, diagnostics: Boolean, case: JSONObject, trial: JSONObject?) {
        currentCoroutineContext().ensureActive()
        val mode = if(trial == null) "setup" else if(diagnostics) "diagnostics" else "control"
        report.put("activeMode", mode)
        checkpoint(completed)
        val before = readDevice()
        before.checkSafe(plugged, betweenSessions = true)
        val result = coroutineScope {
            // A single RAF workflow can run for nearly a minute. Don't wait for
            // the next pair to notice a thermal warning or low memory.
            val monitor = launch(Dispatchers.IO) {
                while(true) {
                    delay(2_000)
                    readDevice().checkSafe(plugged, betweenSessions = false)
                }
            }
            try {
                measure(input, diagnostics)
            } finally {
                monitor.cancelAndJoin()
            }
        }
        val after = readDevice()
        after.checkSafe(plugged, betweenSessions = false)
        val metrics = input.validate(result, diagnostics, case)
        if(trial != null) {
            trial.getJSONArray("batteryDeciC").put(before.temperature).put(after.temperature)
            trial.getJSONArray("thermalStatus").put(before.thermalStatus).put(after.thermalStatus)
            metrics.put("nativeBeforeOpenBytes", before.nativeBytes)
                .put("nativeAfterCloseBytes", after.nativeBytes)
            trial.put(mode, metrics)
        }
    }

    for(input in BenchmarkInput.entries) {
        val case = cases.optJSONObject(input.format) ?: JSONObject()
            .put("format", input.format).put("fixtureSha256", input.hash)
            .put("fullSize", JSONArray().put(input.width).put(input.height)).put("pixels", input.width * input.height)
            .put("previewLimit", 2048).put("trials", JSONArray())
        check(case.getString("fixtureSha256") == input.hash)
        val trials = case.getJSONArray("trials")
        check(trials.length() <= profile.trials)
        if(trials.length() == profile.trials) continue
        cases.put(input.format, case)
        report.put("activeFixture", input.format)
        report.remove("activeTrial")
        if(!quick) run(input, false, case, null)
        for(index in trials.length() until profile.trials) {
            report.put("activeTrial", index + 1)
            val trial = JSONObject().put("batteryDeciC", JSONArray()).put("thermalStatus", JSONArray())
                .put("segment", report.optInt("segment", 1))
            // A quick check is a single sampled workflow. Only full runs collect
            // matched controls and calculate percentiles from all twenty pairs.
            if(quick) run(input, true, case, trial)
            else {
                run(input, index % 2 == 1, case, trial)
                run(input, index % 2 == 0, case, trial)
            }
            trials.put(trial)
            if(!quick && trials.length() == BENCHMARK_TRIALS) case.put("summary", summarize(trials))
            checkpoint(++completed)
        }
    }
    check(completed == profile.total)
    for(key in listOf("activeFixture", "activeTrial", "activeMode")) report.remove(key)
}
