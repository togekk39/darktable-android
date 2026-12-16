/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@LargeTest
class EditorBenchmarkTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private lateinit var editor: EditorViewModel
    private lateinit var benchmark: EditorBenchmark

    @Test
    fun rawWorkflow() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("benchmarkInput"))
        val run = requireNotNull(args.getString("runId"))
        val name = requireNotNull(args.getString("benchmarkInput"))
        require(run.matches(Regex("[a-f0-9]{32}")) && name.matches(Regex("[a-f0-9]{32}\\.[a-z0-9]{2,5}")))
        val diagnostics = requireNotNull(args.getString("diagnostics")).toBooleanStrict()
        val input = File(context.filesDir, "engine-benchmark/$name")
        val hash = requireNotNull(args.getString("expectedSha256"))
        val report = ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                editor = ViewModelProvider(activity)[EditorViewModel::class.java]
                benchmark = EditorBenchmark(context, editor)
                activity.setContent {
                    val state by editor.state.collectAsStateWithLifecycle()
                    val runtime by editor.runtime.collectAsStateWithLifecycle()
                    val catalog by rememberEditorCatalog()
                    val frame = state
                    val display = remember(frame, catalog) { frame.forDisplay(catalog) }
                    DarktableTheme {
                        Box(Modifier.drawWithContent {
                            drawContent()
                            benchmark.drawn(frame)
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
                benchmark.sample(input, hash, diagnostics).put("runId", run)
            }
        }
        instrumentation.sendStatus(2, Bundle().apply { putString("darktableBenchmark", report.toString()) })
    }
}
