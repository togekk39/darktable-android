/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.content.Context
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import org.example.darktableandroid.nativecore.ExportFormat
import org.example.darktableandroid.nativecore.ExportSettings
import org.junit.Assert.assertEquals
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
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EditorControlsTest {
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

    @OptIn(ExperimentalTestApi::class)
    @Test fun kelvinButtonAndArrowCommitOneStepEach() {
        var kelvin by mutableStateOf(5000.0)
        val commits = mutableListOf<Double>()
        compose.setContent {
            MaterialTheme {
                ParameterSlider("Kelvin", kelvin, 1901.0, 25000.0, true,
                    onValue = { kelvin = it }, onFinished = { commits += kelvin }, kelvin = true)
            }
        }
        compose.onNodeWithContentDescription(context.getString(R.string.temperature_increase)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.parameter_slider_description, "Kelvin"))
            .requestFocus().performKeyInput { pressKey(Key.DirectionLeft) }
        compose.runOnIdle { assertEquals(listOf(5025.0, 5000.0), commits) }
    }

    @Test fun originalNameTracksEncoderAndInvalidPatternBlocksPicker() {
        val jpeg = ExportFormat("jpeg", "JPEG", "jpg", "image/jpeg", 8)
        val png = ExportFormat("png", "PNG", "png", "image/png", 8)
        var selected: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                // Keep the activity laid out behind the dialog, as in the editor.
                Box(Modifier.fillMaxSize()) {
                    ExportDialog("IMG.1.dng", listOf(jpeg, png), jpeg.id, ExportSettings(), true,
                        onDismiss = {}, onChoose = { format, _, name -> selected = format.id to name })
                }
            }
        }
        val choose = compose.onNodeWithText(context.getString(R.string.choose_destination))
        compose.onNodeWithText("edited").performTextReplacement("../invalid")
        choose.assertIsNotEnabled()
        compose.onNodeWithText(context.getString(R.string.export_filename_original)).performScrollTo().performClick()
        compose.onNodeWithText("IMG.1.jpg").assertExists()
        compose.onNodeWithText("JPEG").performScrollTo().performClick()
        compose.onNodeWithText("PNG").performClick()
        compose.onNodeWithText("IMG.1.png").assertExists()
        choose.performClick()
        compose.runOnIdle { assertEquals("png" to "IMG.1.png", selected) }
    }
}
