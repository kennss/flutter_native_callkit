/**
 * @file        CoreTelecomTest.kt
 * @description Instrumented (emulator) checks of CoreTelecom on the real core-telecom 1.1.0 — what the JVM
 *              fakes cannot show (design §12, 7th revision): a call Telecom ended reaches onFinished (addCall
 *              returns; the per-call collectors do not hold it, X-01), and two adds in a row are both added
 *              (the second waits for the first instead of being refused while it is in flight, X-09b).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - Recorder: TelecomEvents that count down latches
 *  - aCallTelecomEndedReachesOnFinished(): add → disconnect → onFinished within 10 s
 *  - twoAddsInARowAreBothAdded(): back-to-back adds, both added, both finished
 */

package com.calidalab.nativecallkit

import android.os.Handler
import android.os.Looper
import android.telecom.DisconnectCause
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreTelecomTest {
    private class Recorder : TelecomEvents {
        val added = CountDownLatch(1)
        val finished = CountDownLatch(1)
        @Volatile var control: TelecomControl? = null
        @Volatile var addFailed = false

        override fun onAdded(control: TelecomControl) {
            this.control = control
            added.countDown()
        }
        override fun onAddFailed() {
            addFailed = true
            added.countDown()
        }
        override fun onAnswer() = Unit
        override fun onDisconnect(code: Int) = Unit
        override fun onRoute(route: AudioRoute) = Unit
        override fun onMuted(muted: Boolean) = Unit
        override fun onFinished() = finished.countDown()
    }

    private lateinit var scope: CoroutineScope
    private lateinit var telecom: CoreTelecom
    private val main = Handler(Looper.getMainLooper())

    private fun onMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        main.post {
            block()
            done.countDown()
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        telecom = CoreTelecom(context, scope)
        var ok = false
        onMain { ok = telecom.register() }
        assertTrue("registration", ok)
    }

    @After
    fun tearDown() = scope.cancel()

    private fun add(r: Recorder) = onMain { telecom.addCall(CallSpec(UUID.randomUUID().toString(), true, "Test Call"), r) }

    private fun disconnect(r: Recorder) = onMain { scope.launch { r.control!!.disconnect(DisconnectCause.LOCAL) } }

    @Test
    fun aCallTelecomEndedReachesOnFinished() {
        val r = Recorder()
        add(r)
        assertTrue("added", r.added.await(10, TimeUnit.SECONDS))
        assertEquals(false, r.addFailed)
        disconnect(r)
        assertTrue("addCall never returned after the end (X-01)", r.finished.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun twoAddsInARowAreBothAdded() {
        val a = Recorder()
        val b = Recorder()
        add(a)
        add(b)
        assertTrue(a.added.await(10, TimeUnit.SECONDS))
        assertTrue(b.added.await(10, TimeUnit.SECONDS))
        assertEquals("the first add", false, a.addFailed)
        assertEquals("the second add was refused while the first was in flight (X-09b)", false, b.addFailed)
        disconnect(a)
        disconnect(b)
        assertTrue(a.finished.await(10, TimeUnit.SECONDS))
        assertTrue(b.finished.await(10, TimeUnit.SECONDS))
    }
}
