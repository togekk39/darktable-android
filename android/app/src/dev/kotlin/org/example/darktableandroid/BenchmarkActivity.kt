/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java.io.File
import org.json.JSONObject

@Composable
internal fun DevelopmentTools() {
    val context = LocalContext.current
    OutlinedButton(onClick = { context.startActivity(Intent(context, BenchmarkActivity::class.java)) },
        shape = MaterialTheme.shapes.small) {
        Text(stringResource(R.string.b1_title))
    }
}

class BenchmarkActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) = super.attachBaseContext(AppLanguages.wrap(newBase))

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(AppThemes.selected(this).platformTheme)
        super.onCreate(savedInstanceState)
        setContent {
            val editor = viewModel { EditorViewModel(application, File(cacheDir, "b1/sources")) }
            val model = viewModel { BenchmarkViewModel(application, editor) }
            val state by model.state.collectAsStateWithLifecycle()
            val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
                uri -> if(uri != null) model.saveTo(uri)
            }
            BackHandler(state.running) { model.cancel() }
            LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
                if(!isChangingConfigurations) model.cancel()
            }
            DarktableTheme {
                BenchmarkScreen(state, model::start, model::cancel, { picker.launch("b1.json") }, ::finish) {
                    val frame by editor.state.collectAsStateWithLifecycle()
                    val current = frame
                    val view = LocalView.current
                    DisposableEffect(view) {
                        val previous = view.keepScreenOn
                        view.keepScreenOn = true
                        onDispose { view.keepScreenOn = previous }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f).drawWithContent {
                        drawContent()
                        model.benchmark.drawn(current)
                    }, contentAlignment = Alignment.Center) {
                        val ready = current as? EditorState.Ready ?: (current as? EditorState.Working)?.previous
                        if(ready != null) Image(ready.preview.asImageBitmap(), null, Modifier.fillMaxSize())
                        else Text(state.fixture, style = MaterialTheme.typography.headlineMedium)
                    }
                }
            }
        }
    }
}

@Composable
internal fun BenchmarkScreen(
    state: BenchmarkState,
    start: () -> Unit,
    cancel: () -> Unit,
    save: () -> Unit,
    close: () -> Unit,
    preview: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.b1_title), style = MaterialTheme.typography.titleLarge)
        if(state.running) {
            val total = BenchmarkInput.entries.size * BENCHMARK_TRIALS
            Text(stringResource(state.stage, state.fixture, state.completed, total))
            if(state.stage == R.string.b1_prepare) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { state.completed.toFloat() / total },
                modifier = Modifier.fillMaxWidth())
            preview()
            Text(stringResource(R.string.b1_running), style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = cancel, enabled = !state.stopping, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if(state.stopping) R.string.stage_cancelling else R.string.cancel))
            }
        } else {
            val report = state.report
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if(report != null) {
                    Text(stringResource(report.statusLabel()), style = MaterialTheme.typography.titleMedium)
                    val cases = report.optJSONObject("benchmarks")
                    BenchmarkInput.entries.forEach { input ->
                        val case = cases?.optJSONObject(input.format) ?: return@forEach
                        val summary = case.optJSONObject("summary")
                        if(summary == null) Text(stringResource(R.string.b1_partial, input.name,
                            case.getJSONArray("trials").length(), BENCHMARK_TRIALS))
                        else BenchmarkResult(input.name, summary)
                    }
                    HorizontalDivider()
                }
                Text(stringResource(R.string.b1_scope))
                Text(stringResource(R.string.b1_conditions), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.b1_limits), style = MaterialTheme.typography.bodySmall)
            }
            state.message?.let { Text(stringResource(it)) }
            if(report != null) Button(onClick = save, enabled = !state.saving, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.b1_save))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(onClick = close, enabled = !state.saving) { Text(stringResource(R.string.done)) }
                Button(onClick = start, enabled = !state.saving, modifier = Modifier.weight(1f)) {
                    Text(stringResource(if(report == null) R.string.b1_start else R.string.b1_again))
                }
            }
        }
    }
}

private fun JSONObject.statusLabel() = when(optString("phase")) {
    "complete" -> R.string.b1_complete
    "cancelled" -> R.string.b1_cancelled
    "interrupted" -> R.string.b1_interrupted
    else -> when(optString("error")) {
        "power" -> R.string.b1_power
        "heat" -> R.string.b1_heat
        "raf" -> R.string.b1_raf_error
        "storage" -> R.string.b1_storage_error
        "runtime" -> R.string.workspace_runtime_missing
        else -> R.string.b1_error
    }
}

@Composable
private fun BenchmarkResult(name: String, summary: JSONObject) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.b1_result, name, summary.getInt("n")),
                style = MaterialTheme.typography.titleMedium)
            MetricRow(stringResource(R.string.b1_times), "p50", "p95")
            HorizontalDivider()
            val times = summary.getJSONObject("control")
            for((key, label) in listOf("firstPreviewNs" to R.string.b1_preview, "exposureNs" to R.string.b1_exposure,
                "undoNs" to R.string.undo, "redoNs" to R.string.redo, "exportNs" to R.string.b1_export)) {
                val data = times.getJSONObject(key)
                MetricRow(stringResource(label), "%.1f".format(data.getLong("p50") / 1e6),
                    "%.1f".format(data.getLong("p95") / 1e6))
            }
            val memory = summary.getJSONObject("diagnostics").getJSONObject("sampledPeakPssKiB")
            MetricRow(stringResource(R.string.b1_pss), "%.1f".format(memory.getLong("p50") / 1024.0),
                "%.1f".format(memory.getLong("p95") / 1024.0))
        }
    }
}

@Composable
private fun MetricRow(label: String, median: String, tail: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1.6f), style = MaterialTheme.typography.bodyMedium)
        Text(median, Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium)
        Text(tail, Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium)
    }
}
