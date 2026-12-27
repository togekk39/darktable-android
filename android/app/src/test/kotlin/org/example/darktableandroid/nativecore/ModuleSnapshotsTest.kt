/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid.nativecore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.json.JSONException

class ModuleSnapshotsTest {
    private val cache = ModuleSnapshots()
    private fun edit(ev: Int) = """[{"operation":"exposure","name":"exposure","enabled":true,
        "parameters":[{"name":"exposure","type":"float","value":$ev}]}]""".toByteArray()

    @Test fun reusesExactSnapshotsAndEvictsDiscardedRedo() {
        val start = cache.read(edit(0))
        val edited = cache.read(edit(1))
        assertSame(start, cache.read(edit(0)))
        assertSame(edited, cache.read(edit(1)))
        assertSame(start, cache.read(edit(0)))
        val branch = cache.read(edit(2))
        assertEquals(2.0, branch.single().parameters.single().value, 0.0)
        assertSame(start, cache.read(edit(0)))
        assertNotSame(edited, cache.read(edit(1)))
    }

    @Test fun snapshotsDoNotCrossSessionsOrHideParseErrors() {
        val start = cache.read(edit(0))
        assertNotSame(start, ModuleSnapshots().read(edit(0)))
        assertThrows(JSONException::class.java) { cache.read("[".toByteArray()) }
        assertSame(start, cache.read(edit(0)))
        cache.clear()
        assertNotSame(start, cache.read(edit(0)))
    }

    @Test fun largeSnapshotsAreParsedWithoutRetention() {
        val large = edit(0) + ByteArray(512 * 1024) { 32 }
        assertNotSame(cache.read(large), cache.read(large))
    }

    @Test fun comparesUtf8BytesBeforeDecodingAndReportsReuse() {
        val bytes = edit(0).decodeToString().replace("exposure", "曝光📷").toByteArray()
        val first = cache.read(bytes)
        assertEquals("曝光📷", first.single().name)
        assertEquals(false, cache.reused)
        assertSame(first, cache.read(bytes.copyOf()))
        assertEquals(true, cache.reused)
        cache.read(edit(1))
        assertEquals(false, cache.reused)
        cache.clear()
        assertNotSame(first, cache.read(bytes))
    }
}
