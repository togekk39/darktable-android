/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun testMeasurement(input: BenchmarkInput, enabled: Boolean, index: Int = 1): JSONObject {
    val metrics = JSONObject()
    for(step in listOf("firstPreview", "exposure", "undo", "redo", "export", "workflow")) {
        metrics.put(step + "Ns", (index + if(enabled) 2 else 0) * if(step == "workflow") 6 else 1)
        metrics.put(step + "CpuMs", 0)
    }
    if(enabled) metrics.put("samples", 3).put("peakRssKiB", 12345)
        .put("sampledPeakPssKiB", 1024).put("sampledPeakNativeBytes", 32768)
        .put("cacheBeforeBytes", 0).put("cacheAfterBytes", 4096)
        .put("freeBeforeBytes", 9000).put("freeAfterBytes", 8000)
    return JSONObject().put("sourceSha256", input.hash).put("diagnostics", enabled)
        .put("width", input.width).put("height", input.height)
        .put("previewWidth", 2048).put("previewHeight", 1536).put("exposure", 0.0)
        .put("baseline", "a".repeat(64)).put("edited", "b".repeat(64)).put("modules", "c".repeat(64))
        .put("metrics", metrics)
}

class BenchmarkSuiteTest {
    @get:Rule val folder = TemporaryFolder()
    private val normal = BatteryReading(300, 0, false)

    @Test fun eachFixtureHasOneWarmupAndTwentyAlternatingPairsWithNearestRankSummaries() {
        val modes = mutableListOf<Boolean>()
        val counts = mutableListOf<Int>()
        val report = JSONObject()
        runBlocking {
            runBenchmarkSuite(report, { normal }, { input, diagnostics ->
                val index = modes.size % 41
                modes += diagnostics
                testMeasurement(input, diagnostics, if(index == 0) 999 else (index + 1) / 2)
            }, counts::add)
        }
        assertEquals(60, counts.last())
        assertEquals(listOf(false) + List(10) { listOf(false, true, true, false) }.flatten(), modes.take(41))
        assertEquals(123, modes.size)
        assertFalse(report.has("activeFixture"))
        for(input in BenchmarkInput.entries) {
            val case = report.getJSONObject("benchmarks").getJSONObject(input.format)
            assertEquals(input.hash, case.getString("fixtureSha256"))
            assertEquals(20, case.getJSONArray("trials").length())
            val summary = case.getJSONObject("summary")
            val timing = summary.getJSONObject("control").getJSONObject("firstPreviewNs")
            assertEquals(10L, timing.getLong("p50"))
            assertEquals(19L, timing.getLong("p95"))
            assertEquals(2L, summary.getJSONObject("pairedOverhead").getJSONObject("exportNs").getLong("p95"))
        }
    }

    @Test fun cancelledRunKeepsOnlyCompletePairsAndEarlierSummaries() {
        val report = JSONObject()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                runBenchmarkSuite(report, { normal }, { input, diagnostics ->
                    if(input == BenchmarkInput.DNG && diagnostics) throw CancellationException()
                    testMeasurement(input, diagnostics)
                }) {}
            }
        }
        val cases = report.getJSONObject("benchmarks")
        assertTrue(cases.getJSONObject("gpr").has("summary"))
        assertEquals(0, cases.getJSONObject("dng").getJSONArray("trials").length())
        assertFalse(cases.getJSONObject("dng").has("summary"))
        assertFalse(cases.has("raf"))
    }

    @Test fun invalidPixelDigestsDimensionsAndSamplingFailBeforePercentiles() {
        for(change in listOf<(JSONObject) -> Unit>(
            { it.put("baseline", "b".repeat(64)) }, { it.put("edited", "e".repeat(64)) },
            { it.put("width", 512) }, { it.put("previewWidth", 96) }, { it.put("sourceSha256", "other") },
            { it.getJSONObject("metrics").put("samples", 0) },
        )) {
            val report = JSONObject()
            assertThrows(IllegalStateException::class.java) {
                runBlocking {
                    runBenchmarkSuite(report, { normal }, { input, diagnostics ->
                        testMeasurement(input, diagnostics).also { if(diagnostics) change(it) }
                    }) {}
                }
            }
            assertFalse(report.getJSONObject("benchmarks").getJSONObject("gpr").has("summary"))
        }
    }

    @Test fun rejectHeatAndPowerChangesBeforeProcessingAnImage() {
        for(reading in listOf(normal.copy(overheating = true), normal.copy(plugged = 2))) {
            var first = true
            assertThrows(if(reading.overheating) Overheating::class.java else PowerChanged::class.java) {
                runBlocking {
                    runBenchmarkSuite(JSONObject(), { if(first) normal.also { first = false } else reading },
                        { _, _ -> error("unexpected measurement") }) {}
                }
            }
        }
    }

    @Test fun aBadDownloadCannotReplaceACachedFixtureOrLeavePartialFiles() {
        val target = File(folder.root, "sample.gpr").apply { writeText("original") }
        for(length in listOf(1, BenchmarkInput.GPR.bytes.toInt(), BenchmarkInput.GPR.bytes.toInt() + 1)) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { BenchmarkInput.GPR.install(ByteArrayInputStream(ByteArray(length)), target) }
            }
            assertEquals("original", target.readText())
            assertEquals(listOf(target), folder.root.listFiles()?.toList())
        }
    }
}
