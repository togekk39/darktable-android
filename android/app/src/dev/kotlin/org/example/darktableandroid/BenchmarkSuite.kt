/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal const val BENCHMARK_TRIALS = 20
internal const val PHONE_SCHEMA = "darktable.android.on-device.v1"

internal data class BatteryReading(val temperature: Int, val plugged: Int, val overheating: Boolean)
internal class PowerChanged : IllegalStateException()
internal class Overheating : IllegalStateException()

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
    else check(keys.all { workload.get(it) == result.get(it) })
    val metrics = result.getJSONObject("metrics")
    for(key in if(diagnostics) times + resources else times) {
        val allowZero = key.endsWith("CpuMs") || key.startsWith("cache") || key.startsWith("free")
        check(metrics.getLong(key) >= if(allowZero) 0L else 1L)
    }
    return metrics
}

internal suspend fun runBenchmarkSuite(
    report: JSONObject,
    readBattery: () -> BatteryReading,
    measure: suspend (BenchmarkInput, Boolean) -> JSONObject,
    checkpoint: (completedPairs: Int) -> Unit,
) {
    val cases = JSONObject()
    val plugged = readBattery().plugged
    report.put("benchmarks", cases).put("powerSource", plugged).put("iterations", BENCHMARK_TRIALS)
    var completed = 0
    for(input in BenchmarkInput.entries) {
        val trials = JSONArray()
        val case = JSONObject().put("format", input.format).put("fixtureSha256", input.hash)
            .put("fullSize", JSONArray().put(input.width).put(input.height)).put("pixels", input.width * input.height)
            .put("previewLimit", 2048).put("trials", trials)
        cases.put(input.format, case)
        report.put("activeFixture", input.format)
        fun temperature(): Int {
            val reading = readBattery()
            if(reading.plugged != plugged) throw PowerChanged()
            if(reading.overheating) throw Overheating()
            return reading.temperature
        }
        report.put("activeMode", "setup")
        report.remove("activeTrial")
        checkpoint(completed)
        temperature()
        input.validate(measure(input, false), false, case)
        repeat(BENCHMARK_TRIALS) { index ->
            report.put("activeTrial", index + 1)
            val temperatures = JSONArray()
            val trial = JSONObject().put("batteryDeciC", temperatures)
            // Alternate order to balance the effect of warming up during a pair.
            for(diagnostics in listOf(index % 2 == 1, index % 2 == 0)) {
                currentCoroutineContext().ensureActive()
                val mode = if(diagnostics) "diagnostics" else "control"
                report.put("activeMode", mode)
                temperatures.put(temperature())
                trial.put(mode, input.validate(measure(input, diagnostics), diagnostics, case))
                temperatures.put(temperature())
            }
            trials.put(trial)
            if(trials.length() == BENCHMARK_TRIALS) case.put("summary", summarize(trials))
            checkpoint(++completed)
        }
    }
    for(key in listOf("activeFixture", "activeTrial", "activeMode")) report.remove(key)
}
