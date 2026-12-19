/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.graphics.Bitmap
import org.example.darktableandroid.nativecore.EditHistory
import org.example.darktableandroid.nativecore.EditorModule
import kotlin.math.abs

/** One adjacent immutable frame per open image, accessed on the native dispatcher. */
internal class PreviewHistory {
    private class Neighbor(
        val sessionId: Long,
        val anchor: Bitmap,
        val position: Int,
        val modules: List<EditorModule>,
        val preview: Bitmap,
    )

    private var neighbor: Neighbor? = null

    fun clear() { neighbor = null }

    // only reuse self-contained edits. Tools such as watermarks and overlays
    // can produce different pixels from the same history and controls
    private fun List<EditorModule>.stable() = all {
        !it.enabled || when(it.operation.substringBefore('@')) {
            "rawprepare", "temperature", "highlights", "demosaic", "flip", "exposure",
            "colorin", "channelmixerrgb", "sigmoid", "filmicrgb", "colorout" -> true
            else -> false
        }
    }

    fun render(current: EditorState.Ready, modules: List<EditorModule>, history: EditHistory?,
               historyMove: Boolean, renderFresh: () -> Bitmap): Bitmap {
        // native history and controls have already been restored. A new edit
        // can reuse a discarded redo position, so only navigation can hit
        val before = current.history
        if(!current.previewCurrent || current.preview.isRecycled || current.preview.isMutable ||
            before == null || history == null || abs(history.position - before.position) != 1 ||
            (historyMove && history.length != before.length) ||
            !current.modules.stable() || !modules.stable()) {
            clear()
            return renderFresh()
        }
        val restored = neighbor?.takeIf {
            historyMove && it.sessionId == current.sessionId && it.anchor === current.preview &&
                it.position == history.position && !it.preview.isRecycled &&
                it.modules == modules.filter { module -> module.enabled }
        }?.preview
        clear()
        val next = restored ?: renderFresh()
        if(!next.isMutable && !next.isRecycled)
            neighbor = Neighbor(current.sessionId, next, before.position, current.modules.filter { it.enabled },
                current.preview)
        return next
    }
}
