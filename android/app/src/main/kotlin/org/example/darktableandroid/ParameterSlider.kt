/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import org.example.darktableandroid.nativecore.stepKelvin

/** Range mapping is UI only; all image processing and validation remain native.
 * Normalizing in Double avoids Float range overflow for very large native ranges.
 * onValue updates a local draft; callers commit only onFinished or explicit Apply. */
@Composable
internal fun ParameterSlider(label: String, value: Double?, minimum: Double, maximum: Double,
                             editable: Boolean, onValue: (Double) -> Unit,
                             onFinished: () -> Unit = {}, kelvin: Boolean = false) {
    if(!minimum.isFinite() || !maximum.isFinite() || maximum <= minimum) return
    val finite = value?.takeIf { it.isFinite() }
    val current = (finite ?: minimum).coerceIn(minimum, maximum)
    val fraction = ((current - minimum) / (maximum - minimum)).toFloat().coerceIn(0f, 1f)
    val description = stringResource(R.string.parameter_slider_description, label)
    val slider: @Composable (Modifier) -> Unit = { modifier ->
        Slider(value = fraction, valueRange = 0f..1f,
            colors = SliderDefaults.colors(thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primaryContainer),
            onValueChange = { position ->
                // Use the exact range endpoint rather than accumulating arithmetic error.
                onValue(when {
                    position <= 0f -> minimum
                    position >= 1f -> maximum
                    else -> minimum + position.toDouble() * (maximum - minimum)
                })
            }, onValueChangeFinished = onFinished, enabled = editable,
            modifier = modifier.semantics {
                contentDescription = description
                stateDescription = finite?.toString().orEmpty()
            })
    }
    if(!kelvin || minimum <= 0.0) {
        slider(Modifier.fillMaxWidth())
        return
    }

    val step by rememberUpdatedState<(Int) -> Unit> { direction ->
        val target = stepKelvin(current, direction, minimum, maximum)
        if(target != current) {
            onValue(target)
            onFinished()
        }
    }
    val controls = if(!editable) Modifier else Modifier.onPreviewKeyEvent { event ->
        val direction = when(event.key) {
            Key.DirectionRight, Key.DirectionUp -> 1
            Key.DirectionLeft, Key.DirectionDown -> -1
            else -> return@onPreviewKeyEvent false
        }
        if(event.type == KeyEventType.KeyDown) step(direction)
        true
    }.pointerInput(Unit) {
        awaitPointerEventScope {
            while(true) {
                val event = awaitPointerEvent()
                if(event.type != PointerEventType.Scroll) continue
                val change = event.changes.first()
                if(change.isConsumed || change.scrollDelta.y == 0f) continue
                step(if(change.scrollDelta.y < 0f) 1 else -1)
                change.consume()
            }
        }
    }
    val lower = stringResource(R.string.temperature_decrease)
    val higher = stringResource(R.string.temperature_increase)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { step(-1) }, enabled = editable && current > minimum,
            modifier = Modifier.semantics { contentDescription = lower }) { Text("−") }
        slider(Modifier.weight(1f).then(controls))
        IconButton(onClick = { step(1) }, enabled = editable && current < maximum,
            modifier = Modifier.semantics { contentDescription = higher }) { Text("+") }
    }
}
