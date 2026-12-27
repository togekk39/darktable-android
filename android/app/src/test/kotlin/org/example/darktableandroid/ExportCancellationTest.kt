/* SPDX-License-Identifier: GPL-3.0-or-later */
package org.example.darktableandroid

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.example.darktableandroid.nativecore.NativeCore
import org.example.darktableandroid.nativecore.RuntimeAssets
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ExportCancellationTest.Engine::class, ExportCancellationTest.Assets::class])
class ExportCancellationTest {
    // hold the synchronous encoder open so cancellation and cleanup can be ordered deterministically
    @Implements(NativeCore::class, isInAndroidSdk = false)
    @Suppress("UNUSED_PARAMETER")
    class Engine {
        companion object {
            @JvmStatic @Implementation fun __staticInitializer__() = Unit
        }

        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var canceled = false
        var edited = true
        lateinit var output: File

        @Implementation fun capabilities() = 1
        @Implementation fun open(path: String) = 1L
        @Implementation fun moduleBytes(handle: Long, timings: LongArray?) = "[]".toByteArray()
        @Implementation fun listExportFormats(handle: Long) = """[{"name":"png","extension":"png"}]"""
        @Implementation fun renderPreview(handle: Long, width: Int, height: Int, size: IntArray): ByteArray {
            size[0] = 1
            size[1] = 1
            return ByteArray(4)
        }
        @Implementation fun history(handle: Long) =
            """{"position":${if(edited) 1 else 0},"length":1,"canUndo":$edited,"canRedo":${!edited}}"""
        @Implementation fun undo(handle: Long) { edited = false }
        @Implementation fun exportImage(handle: Long, path: String, format: String, quality: Int) {
            output = File(path).apply { writeText("encoded") }
            started.countDown()
            check(finish.await(10, TimeUnit.SECONDS))
        }
        @Implementation fun cancel(handle: Long) { canceled = true }
        @Implementation fun close(handle: Long) { closed.countDown() }
    }

    @Implements(RuntimeAssets::class, isInAndroidSdk = false)
    class Assets {
        @Suppress("UNUSED_PARAMETER")
        @Implementation fun initializeNative(context: Context) = Unit
    }

    private val app = RuntimeEnvironment.getApplication()
    private val store = ViewModelStore()
    private val editor by lazy {
        ViewModelProvider(store, ViewModelProvider.AndroidViewModelFactory(app))[EditorViewModel::class.java]
    }
    private val engine get() = Shadow.extract<Engine>(NativeCore)
    private val source = Uri.parse("content://test/document/source")
    private val target = Uri.parse("content://test/document/target")
    private val destination = ByteArrayOutputStream()
    private lateinit var before: EditorState.Ready

    private fun await(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while(!condition()) {
            check(System.nanoTime() < end) { "Timed out with ${editor.state.value}" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    @Before fun startExport() {
        ReflectionHelpers.setStaticField(NativeCore::class.java, "INSTANCE", Shadow.newInstanceOf(NativeCore::class.java))
        shadowOf(app.contentResolver).apply {
            registerInputStreamSupplier(source) { ByteArray(32).inputStream() }
            registerOutputStreamSupplier(target) { destination }
        }
        editor.open(source)
        await { editor.state.value is EditorState.Ready }
        before = editor.state.value as EditorState.Ready
        editor.export(target, before.exportFormats.single(), 95, before.sessionId, source)
        assertTrue(engine.started.await(10, TimeUnit.SECONDS))
    }

    @After fun release() {
        engine.finish.countDown()
        store.clear()
        await { engine.closed.count == 0L }
    }

    @Test fun cancelKeepsSessionAndUndoWithoutPublishingTheTemporaryFile() {
        editor.cancel()
        assertEquals(EditorState.Working(EditorState.Stage.CANCELLING, before), editor.state.value)
        engine.finish.countDown()
        await { editor.state.value !is EditorState.Working }
        assertEquals(before, editor.state.value)
        assertFalse(engine.canceled)
        assertEquals(1L, engine.closed.count)
        assertEquals(0, destination.size())
        assertFalse(engine.output.exists())
        editor.undo()
        await { editor.state.value !is EditorState.Working }
        assertTrue((editor.state.value as EditorState.Ready).history?.canRedo == true)
    }

    @Test fun clearingEditorDuringCancellationStillClosesSession() {
        editor.cancel()
        store.clear()
        engine.finish.countDown()
        await { engine.closed.count == 0L }
        assertTrue(engine.canceled)
        assertEquals(0, destination.size())
        assertFalse(engine.output.exists())
    }

    @Test fun openingAnotherPhotoDuringCancellationCannotRestoreTheOldPhoto() {
        val next = Uri.parse("content://test/document/next")
        shadowOf(app.contentResolver).registerInputStreamSupplier(next) { ByteArray(64).inputStream() }
        editor.cancel()
        editor.open(next)
        engine.finish.countDown()
        await { editor.state.value !is EditorState.Working }
        assertEquals(next, (editor.state.value as EditorState.Ready).source)
        assertTrue(engine.canceled)
        assertEquals(0, destination.size())
        assertFalse(engine.output.exists())
    }

    @Test fun cancelWhileProviderIsClosingDoesNotReportSuccess() {
        val closing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        shadowOf(app.contentResolver).registerOutputStreamSupplier(target) {
            object : ByteArrayOutputStream() {
                override fun close() {
                    closing.countDown()
                    check(resume.await(10, TimeUnit.SECONDS))
                    super.close()
                }
            }
        }
        engine.finish.countDown()
        try {
            assertTrue(closing.await(10, TimeUnit.SECONDS))
            editor.cancel()
        } finally {
            resume.countDown()
        }
        await { editor.state.value !is EditorState.Working }
        assertEquals(before, editor.state.value)
        assertFalse(engine.canceled)
        assertFalse(engine.output.exists())
    }

    @Test fun successfulExportPublishesAndKeepsTheSameSession() {
        engine.finish.countDown()
        await { editor.state.value !is EditorState.Working }
        assertEquals("encoded", destination.toString())
        // a late tap queued while the progress bar was visible must not close the editor
        editor.cancel()
        assertEquals(before.copy(notice = app.getString(R.string.export_complete)), editor.state.value)
    }

    private fun checkFailedWrite(failure: Exception) {
        shadowOf(app.contentResolver).registerOutputStreamSupplier(target) {
            object : OutputStream() {
                override fun write(value: Int) { throw failure }
            }
        }
        engine.finish.countDown()
        await { editor.state.value !is EditorState.Working }
        assertEquals(before.copy(notice = failure.message), editor.state.value)
        assertFalse(engine.output.exists())
        assertFalse(engine.canceled)
    }

    @Test fun fullDestinationPreservesEdits() = checkFailedWrite(IOException("No space left on device"))

    @Test fun revokedAccessPreservesEdits() = checkFailedWrite(SecurityException("Write permission revoked"))
}
