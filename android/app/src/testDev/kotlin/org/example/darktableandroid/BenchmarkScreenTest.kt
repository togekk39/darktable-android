/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.content.Context
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.example.darktableandroid.storage.UriCache
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BenchmarkScreenTest {
    private val compose = createComposeRule()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    @get:Rule val rules: TestRule = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            shadowOf(context.packageManager).addOrUpdateActivity(ActivityInfo().apply {
                name = ComponentActivity::class.java.name
                packageName = context.packageName
                applicationInfo = context.applicationInfo
                theme = android.R.style.Theme_Material_Light_NoActionBar
                enabled = true
                exported = true
            })
        }
    }).around(compose)

    private fun label(id: Int) = compose.onNodeWithText(context.getString(id))

    @Test fun launchOnlyFromAnEmptyEditorWithAnAvailableEngine() {
        var available by mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                EditorWorkspace(EditorState.Empty, RuntimeAvailability(false, available),
                    {}, {}, {}, {}, {}, {}, {}, { _, _ -> }) { _, _ -> }
            }
        }
        label(R.string.b1_title).assertDoesNotExist()
        compose.runOnIdle { available = true }
        label(R.string.b1_title).performScrollTo().performClick()
        val intent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(BenchmarkActivity::class.java.name, intent.component?.className)
    }

    @Test fun startCancelAndSaveWithAllThreeResults() {
        var state by mutableStateOf(BenchmarkState())
        var saves = 0
        compose.setContent {
            MaterialTheme {
                BenchmarkScreen(state, { mode ->
                    assertEquals(BenchmarkMode.QUICK, mode)
                    state = BenchmarkState(running = true, fixture = "GPR")
                },
                    { state = BenchmarkState(report = JSONObject().put("phase", "cancelled")) },
                    { saves++ }, {}, {}) {}
            }
        }
        label(R.string.b1_start).assertIsDisplayed().performClick()
        label(R.string.b1_save).assertDoesNotExist()
        label(R.string.cancel).performClick()
        label(R.string.b1_cancelled).assertIsDisplayed()
        val report = JSONObject()
        runBlocking {
            runBenchmarkSuite(report, { BenchmarkReading(300, 0, false) }, { sample, enabled ->
                testMeasurement(sample, enabled)
            }) {}
        }
        compose.runOnIdle { state = BenchmarkState(report = report.put("phase", "complete")) }
        label(R.string.b1_complete).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.b1_result, "RAF", 20)).performScrollTo().assertIsDisplayed()
        label(R.string.b1_save).assertIsDisplayed().performClick()
        assertEquals(1, saves)
    }

    @Test fun quickCheckShowsSingleMeasurementsAndOffersResumeOnlyForPartialRuns() {
        val report = JSONObject().put("schema", PHONE_SCHEMA).put("mode", "quick").put("apkSha256", "first")
        val reading = BenchmarkReading(300, 0, false)
        runBlocking {
            runBenchmarkSuite(report, { reading }, { input, enabled -> testMeasurement(input, enabled) }) {}
        }
        var state by mutableStateOf(BenchmarkState(report = report.put("phase", "complete")))
        var resumed = false
        var selected: BenchmarkMode? = null
        compose.setContent {
            MaterialTheme {
                BenchmarkScreen(state, { selected = it }, {}, {}, {}, { resumed = true }) {}
            }
        }
        label(R.string.b1_quick_complete).assertIsDisplayed()
        compose.onNodeWithText("p95").assertDoesNotExist()
        compose.onNodeWithText("RAF").performScrollTo().assertIsDisplayed()
        label(R.string.b1_full).performScrollTo().performClick()
        assertEquals(BenchmarkMode.FULL, selected)
        val partial = JSONObject(report.toString()).put("phase", "failed").put("error", "heat")
        partial.getJSONObject("benchmarks").remove("raf")
        compose.runOnIdle { state = BenchmarkState(report = partial) }
        label(R.string.b1_heat).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.b1_resume, 2, 3)).performScrollTo().performClick()
        assertTrue(resumed)
    }

    @Test fun processLossRestoresAnIncompleteReportWithoutRerunning() {
        val file = File(context.noBackupFilesDir, "saved.json")
        val store = BenchmarkStore(file)
        assertNull(store.restore())
        store.save(JSONObject().put("schema", PHONE_SCHEMA).put("phase", "running").put("activeFixture", "dng")
            .put("pid", 12).put("started", 123L))
        val restored = checkNotNull(BenchmarkStore(file).restore { "lowMemory" })
        assertEquals("interrupted", restored.getString("phase"))
        assertEquals("INCOMPLETE", restored.getString("androidExecution"))
        assertEquals("dng", restored.getString("activeFixture"))
        assertEquals("lowMemory", restored.getString("exitReason"))
        assertTrue(restored.isNull("pid") && restored.isNull("started"))
        assertEquals("lowMemory", store.restore()?.getString("exitReason"))
        store.save(JSONObject().put("schema", LEGACY_PHONE_SCHEMA).put("phase", "failed"))
        assertEquals("failed", store.restore()?.getString("phase"))
        store.save(JSONObject().put("schema", PHONE_SCHEMA).put("phase", "complete"))
        assertEquals("complete", store.restore()?.getString("phase"))
    }

    @Test fun providerCopiesOnlyBenchmarkInputsIntoTheSeparateEditorCache() {
        val input = File(context.cacheDir, "b1/inputs/sample.gpr")
        input.parentFile!!.mkdirs()
        input.writeText("test sample")
        val authority = "${context.packageName}.benchmark"
        val uri = FileProvider.getUriForFile(context, authority, input)
        val directory = File(context.cacheDir, "b1/sources")
        val cached = UriCache(context).copyInto(uri, directory) { false }
        assertEquals(File(directory, "${benchmarkSha256(input)}.gpr"), cached.file)
        assertEquals("test sample", cached.file.readText())
        assertThrows(IllegalArgumentException::class.java) {
            FileProvider.getUriForFile(context, authority, File(context.cacheDir, "raw-sources/photo.gpr"))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BenchmarkActivityTest {
    @get:Rule val compose = createAndroidComposeRule<BenchmarkActivity>()

    @Test fun missingArmRuntimeProducesAnExportableIncompleteReport() {
        val activity = compose.activity
        val start = hasText(activity.getString(R.string.b1_start)) and isEnabled()
        compose.waitUntil(10_000) { compose.onAllNodes(start).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(start).performClick()
        val save = hasText(activity.getString(R.string.b1_save)) and isEnabled()
        compose.waitUntil(10_000) { compose.onAllNodes(save).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(activity.getString(R.string.workspace_runtime_missing)).assertIsDisplayed()
        val report = JSONObject(File(activity.noBackupFilesDir, "b1-latest.json").readText())
        assertEquals("INCOMPLETE", report.getString("androidExecution"))
        assertEquals("runtime", report.getString("error"))
        assertTrue(report.isNull("benchmarks"))
    }
}
