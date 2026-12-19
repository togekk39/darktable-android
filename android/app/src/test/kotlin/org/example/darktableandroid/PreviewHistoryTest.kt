/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.graphics.Bitmap
import android.net.Uri
import org.example.darktableandroid.nativecore.EditHistory
import org.example.darktableandroid.nativecore.EditorModule
import org.example.darktableandroid.nativecore.ModuleParameter
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PreviewHistoryTest {
    private val cache = PreviewHistory()
    private fun frame(value: Int) = Bitmap.createBitmap(intArrayOf(value), 1, 1, Bitmap.Config.ARGB_8888)
    private fun modules(ev: Double) = listOf(EditorModule("exposure", "Exposure", true, true,
        listOf(ModuleParameter("exposure", "Exposure", "float", ev, -2.0, 2.0, emptyList()))))
    private val start = EditorState.Ready(Uri.EMPTY, 1, frame(1), modules(0.0), emptyList(),
        history = EditHistory(false, false, 0, 0))
    private val undone = EditHistory(false, true, 0, 1)
    private val applied = EditHistory(true, false, 1, 1)

    private fun applyExposure(): EditorState.Ready {
        val edited = frame(2)
        assertSame(edited, cache.render(start, modules(1.0), applied, false) { edited })
        return start.copy(preview = edited, modules = modules(1.0), history = applied)
    }

    @Test fun flipsBetweenNeighborsAndReplacesDiscardedRedoBranch() {
        val edited = applyExposure()
        val before = cache.render(edited, modules(0.0), undone, true) { error("rendered on undo") }
        assertSame(start.preview, before)
        val restored = start.copy(history = undone, preview = before)
        assertSame(edited.preview, cache.render(restored, modules(1.0), applied, true) { error("rendered on redo") })
        assertSame(before, cache.render(edited, modules(0.0), undone, true) { error("rendered on undo") })
        val replacement = frame(3)
        assertSame(replacement, cache.render(restored, modules(1.0), applied, false) { replacement })
        val branch = edited.copy(preview = replacement)
        assertSame(before, cache.render(branch, modules(0.0), undone, true) { error("rendered on undo") })
        assertSame(replacement, cache.render(restored, modules(1.0), applied, true) { error("rendered on redo") })
    }

    @Test fun requiresSameImageCurrentFrameAndMatchingRestoredControls() {
        val fresh = frame(4)
        assertSame(fresh, cache.render(applyExposure().copy(sessionId = 2), start.modules, undone, true) { fresh })
        assertSame(fresh, cache.render(applyExposure().copy(preview = frame(5)), start.modules, undone, true) { fresh })
        assertSame(fresh, cache.render(applyExposure().copy(previewCurrent = false), start.modules, undone, true) { fresh })
        assertSame(fresh, cache.render(applyExposure(), modules(0.5), undone, true) { fresh })
        assertSame(fresh, cache.render(applyExposure(), start.modules, null, true) { fresh })
        val watermark = start.modules.single().copy(operation = "watermark")
        val dynamic = applyExposure().copy(modules = listOf(watermark))
        assertSame(fresh, cache.render(dynamic, start.modules, undone, true) { fresh })
    }

    @Test fun refreshFailureAndExplicitReleaseDiscardTheOldFrame() {
        val fresh = frame(6)
        val edited = applyExposure()
        assertSame(fresh, cache.render(edited, edited.modules, applied, false) { fresh })
        assertSame(fresh, cache.render(edited, start.modules, undone, true) { fresh })
        val failed = applyExposure()
        assertThrows(IllegalStateException::class.java) {
            cache.render(failed, modules(0.5), undone, true) { error("failed") }
        }
        assertSame(fresh, cache.render(failed, start.modules, undone, true) { fresh })
        val released = applyExposure()
        cache.clear()
        assertSame(fresh, cache.render(released, start.modules, undone, true) { fresh })
    }
}
