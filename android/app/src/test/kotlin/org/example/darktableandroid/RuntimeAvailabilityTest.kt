/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.content.ContextWrapper
import android.content.res.Resources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RuntimeAvailabilityTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test fun dependencyOnlyBuildStopsBeforeRuntimeSetup() {
        val result = initializeEditorRuntime(context) { 0 }
        assertFalse(result.available || result.checking)
        assertEquals(context.getString(R.string.engine_unavailable), result.message)
    }

    @Test fun linkerErrorDoesNotLeaveInitializationPending() {
        val result = initializeEditorRuntime(context) { throw UnsatisfiedLinkError("missing JNI library") }
        assertFalse(result.available || result.checking)
        assertEquals("missing JNI library", result.message)
    }

    @Test fun engineWithoutRuntimeDataReportsTheMissingAsset() {
        val empty = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getAssets() = Resources.getSystem().assets
        }
        val result = initializeEditorRuntime(empty) { 3 }
        assertFalse(result.available || result.checking)
        assertTrue(result.message.orEmpty().contains("darktablerc"))
    }
}
