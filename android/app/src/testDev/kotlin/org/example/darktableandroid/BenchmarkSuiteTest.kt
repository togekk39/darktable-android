/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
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
    @Test fun moduleTimingsPreserveOrderInstancesAndDistinguishBothCacheLayers() {
        val trace = PreviewMeasurement { _, _, _, _ -> error("unused") }
        trace.durations["controlsNs"] = 9_000_000L
        trace.controlsReused = true
        val timings = ModuleTimings()
        val hit = timings.previewReport(trace)
        assertTrue(hit.getBoolean("previewReused"))
        assertTrue(hit.getBoolean("controlsReused"))
        assertEquals(0, hit.getJSONArray("modules").length())
        assertEquals(9_000_000L, hit.getLong("controlsNs"))
        trace.rendered = true
        trace.controlsReused = false
        timings.record("demosaic", 0, 3_500_000_000L, true, LongArray(11).apply { this[4] = 3_400_000_000L })
        timings.record("exposure", 0, 312_000, false, LongArray(11))
        timings.record("exposure", 2, 401_000, false, LongArray(11))
        val fresh = timings.previewReport(trace)
        assertFalse(fresh.getBoolean("previewReused"))
        assertFalse(fresh.getBoolean("controlsReused"))
        val rows = fresh.getJSONArray("modules")
        assertEquals(3, rows.length())
        assertEquals("demosaic", rows.getJSONObject(0).getString("op"))
        assertEquals(3_500_000_000L, rows.getJSONObject(0).getLong("elapsedNs"))
        assertTrue(rows.getJSONObject(0).getBoolean("reused"))
        assertEquals(3_400_000_000L, rows.getJSONObject(0).getJSONObject("stages").getLong("lookupNs"))
        assertFalse(rows.getJSONObject(1).getBoolean("reused"))
        assertEquals(2, rows.getJSONObject(2).getInt("instance"))
        assertEquals(0, hit.getJSONArray("modules").length())
        timings.record("exposure", 0, 23_000, false, LongArray(11))
        val totals = moduleDurations(timings.previewReport(trace))
        assertEquals(listOf("demosaic", "exposure", "exposure@2"), totals.keys.toList())
        assertEquals(335_000L, totals.getValue("exposure"))
        assertEquals(401_000L, totals.getValue("exposure@2"))
        assertTrue(moduleDurations(JSONObject()).isEmpty())
        assertTrue(moduleDurations(null).isEmpty())
    }

    @Test fun separatesModuleStagesFromNestedDemosaicDetails() {
        val sample = ModuleTimings()
        sample.record("demosaic", 0, 400, false, longArrayOf(12, 350, 15, 2, 1, 240, 7, 90, 3, 1, 6))
        sample.record("colorout", 0, 175, false, longArrayOf(20, 110, 9, 30, 0, 0, 0, 0, 0, 12, 12))
        val modules = sample.report()
        val raw = modules.getJSONObject(0).getJSONObject("stages")
        assertEquals(6, raw.getInt("bands"))
        assertEquals(350L, raw.getLong("processNs"))
        val details = raw.getJSONObject("processDetails")
        assertEquals(240L, details.getLong("interpolateNs"))
        assertEquals(7L, details.getLong("borderNs"))
        assertEquals(90L, details.getLong("resampleNs"))
        assertEquals(3L, details.getLong("storeNs"))
        val output = modules.getJSONObject(1).getJSONObject("stages")
        assertFalse(output.has("processDetails"))
        assertEquals(12, output.getInt("calls"))
        assertEquals(20L, output.getLong("inputNs"))
        assertEquals(110L, output.getLong("processNs"))
        assertEquals(9L, output.getLong("finishNs"))
        assertEquals(30L, output.getLong("copyNs"))
        val report = JSONObject().put("modules", modules)
        assertEquals(mapOf("demosaic" to 240L), moduleDurations(report, "interpolateNs"))
        assertEquals(110L, moduleDurations(report, "processNs").getValue("colorout"))
        assertTrue(moduleDurations(report, "absent").isEmpty())
    }

    @Test fun keepsParallelTileWorkSeparateFromModuleWallTimeAndColorSteps() {
        val sample = ModuleTimings()
        val parts = longArrayOf(21, 350, 15, 0, 0, 240, 7, 90, 3, 1, 50, 16, 1, 348, 8, 0, 1176,
            90, 110, 150, 100, 220, 0, 0, 0)
        sample.record("demosaic", 0, 400, false, parts)
        val color = LongArray(25).apply {
            this[0] = 20
            this[9] = 6
            this[10] = 6
            this[11] = 19
            this[15] = 6
            this[22] = 55
            this[24] = 4
        }
        sample.record("colorout", 0, 92, false, color)
        sample.record("colorin", 1, 31, false, LongArray(25).apply { this[22] = 18; this[23] = 9 })
        val trace = PreviewMeasurement { _, _, _, _ -> error("unused") }
        trace.durations["controlsGeometryNs"] = 10L
        val report = sample.previewReport(trace)
        assertEquals(10L, report.getLong("controlsGeometryNs"))
        fun value(key: String) = moduleDurations(report, key)
        assertEquals(400L, moduleDurations(report).getValue("demosaic"))
        assertEquals(1176L, value("skippedRows").getValue("demosaic"))
        assertEquals(mapOf("demosaic" to 220L), value("selectNs"))
        assertEquals(348L, value("kernelNs").getValue("demosaic"))
        assertEquals(8L, value("blendNs").getValue("demosaic"))
        assertEquals(19L, value("transformNs").getValue("colorout"))
        assertEquals(6L, value("directBands").getValue("colorout"))
        assertEquals(mapOf("colorout" to 55L, "colorin@1" to 18L), value("profileNs"))
        assertEquals(mapOf("colorout" to 4L), value("encodeNs"))
        assertEquals(mapOf("colorin@1" to 9L), value("dngLookNs"))
        sample.record("demosaic", 1, 0, false, LongArray(24))
        assertTrue(runCatching { sample.report() }.isFailure)
    }

    @Test fun exportStagesPreserveNanosecondsAndRejectIncompleteMeasurements() {
        val sample = ExportMeasurement { _, _, _, _ -> error("unused") }
        sample.nativeNs = 6_200_000_000L
        sample.publishNs = 165_000_000L
        sample.stages = longArrayOf(4_500_000_000L, 37_000_000, 980_000_000, 92_000_000, 1, 4)
        val stages = sample.report(30_000_000)
        assertEquals(sample.nativeNs, stages.getLong("nativeNs"))
        assertEquals(sample.publishNs, stages.getLong("publishNs"))
        assertEquals(4_500_000_000L, stages.getLong("pipelineNs"))
        assertEquals(37_000_000L, stages.getLong("packNs"))
        assertEquals(980_000_000L, stages.getLong("pngEncodeNs"))
        assertEquals(92_000_000L, stages.getLong("tempWriteNs"))
        assertEquals(30_000_000L, stages.getLong("outputBytes"))
        assertTrue(stages.getBoolean("packedInPlace"))
        assertEquals(4, stages.getInt("pngWorkers"))
        sample.stages = LongArray(6)
        assertThrows(IllegalStateException::class.java) { sample.report(1) }
    }

    @get:Rule val folder = TemporaryFolder()
    private val normal = BenchmarkReading(300, 0, false)

    @Test fun quickCheckRunsThreeSampledWorkflowsWithoutClaimingPercentiles() {
        val report = JSONObject().put("mode", "quick")
        val inputs = mutableListOf<BenchmarkInput>()
        var heap = 100L
        runBlocking {
            runBenchmarkSuite(report, { normal.copy(nativeBytes = heap) }, { input, diagnostics ->
                assertTrue(diagnostics)
                inputs += input
                heap += 10
                testMeasurement(input, diagnostics)
            }) {}
        }
        assertEquals(BenchmarkInput.entries, inputs)
        assertEquals(3, report.completedTrials())
        assertEquals(1, report.getInt("iterations"))
        for(input in inputs) {
            val item = report.getJSONObject("benchmarks").getJSONObject(input.format)
            assertFalse(item.has("summary"))
            val trial = item.getJSONArray("trials").getJSONObject(0)
            assertFalse(trial.has("control"))
            val metrics = trial.getJSONObject("diagnostics")
            assertEquals(10L, metrics.getLong("nativeAfterCloseBytes") - metrics.getLong("nativeBeforeOpenBytes"))
        }
    }

    @Test fun heatDuringSixthRafPairResumesAtThatPairAndKeepsTheFirstFortyFive() {
        val device = JSONObject().put("model", "phone").put("api", 35).put("abi", "arm64-v8a").put("pageSize", 4096L)
        val report = JSONObject().put("schema", PHONE_SCHEMA).put("mode", "full").put("segment", 1)
            .put("device", device).put("apkSha256", "first").put("phase", "running")
        var reading = normal
        var checkpoint = ""
        assertThrows(Overheating::class.java) {
            runBlocking {
                runBenchmarkSuite(report, { reading }, { input, diagnostics ->
                    if(input == BenchmarkInput.RAF && report.optInt("activeTrial") == 6 && diagnostics)
                        reading = normal.copy(thermalStatus = 2)
                    testMeasurement(input, diagnostics)
                }) { if(it == 45) checkpoint = report.toString() }
            }
        }
        val saved = JSONObject(checkpoint).put("phase", "interrupted")
        assertEquals(45, saved.completedTrials())
        assertEquals("raf", saved.getString("activeFixture"))
        assertEquals(6, saved.getInt("activeTrial"))
        assertEquals("diagnostics", saved.getString("activeMode"))
        assertTrue(saved.compatibleWith("first", device))
        assertFalse(saved.compatibleWith("second", device))
        assertFalse(saved.compatibleWith("first", JSONObject(device.toString()).put("api", 36)))
        assertFalse(JSONObject(saved.toString()).put("schema", LEGACY_PHONE_SCHEMA).canResume())
        assertThrows(PowerChanged::class.java) {
            runBlocking {
                runBenchmarkSuite(saved, { normal.copy(plugged = 1) }, { _, _ -> error("unexpected sample") }) {}
            }
        }
        val modes = mutableListOf<Boolean>()
        saved.put("segment", 2)
        runBlocking {
            runBenchmarkSuite(saved, { normal }, { input, diagnostics ->
                assertEquals(BenchmarkInput.RAF, input)
                modes += diagnostics
                testMeasurement(input, diagnostics)
            }) {}
        }
        assertEquals(31, modes.size)
        assertEquals(listOf(false, true, false), modes.take(3))
        assertEquals(60, saved.completedTrials())
        assertFalse(saved.canResume())
        val raf = saved.getJSONObject("benchmarks").getJSONObject("raf")
        assertEquals(1, raf.getJSONArray("trials").getJSONObject(4).getInt("segment"))
        assertEquals(2, raf.getJSONArray("trials").getJSONObject(5).getInt("segment"))
        assertEquals(20, raf.getJSONObject("summary").getInt("n"))
    }

    @Test fun thermalWarningCancelsAnInFlightWorkflowAndRunsCleanup() {
        val report = JSONObject().put("mode", "quick")
        var reads = 0
        var cleaned = false
        val stop = assertThrows(Overheating::class.java) {
            runBlocking {
                runBenchmarkSuite(report, {
                    if(++reads > 2) normal.copy(thermalStatus = 2) else normal
                }, { _, _ ->
                    try {
                        delay(10_000)
                        error("monitor missed the warning")
                    } finally {
                        cleaned = true
                    }
                }) {}
            }
        }
        assertTrue(cleaned)
        assertEquals(2, stop.reading.toJson().getInt("thermalStatus"))
        assertEquals(0, report.completedTrials())
    }

    @Test fun heapLimitAppliesBetweenSessionsAndLowMemoryAlsoAppliesDuringARender() {
        val high = normal.copy(nativeBytes = 1L shl 30, totalBytes = 8L shl 30)
        high.checkSafe(0, betweenSessions = false)
        assertThrows(MemoryPressure::class.java) { high.checkSafe(0, betweenSessions = true) }
        assertThrows(MemoryPressure::class.java) {
            high.copy(nativeBytes = 512L shl 20, totalBytes = 2L shl 30).checkSafe(0, betweenSessions = true)
        }
        assertThrows(MemoryPressure::class.java) {
            normal.copy(lowMemory = true).checkSafe(0, betweenSessions = false)
        }
    }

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
