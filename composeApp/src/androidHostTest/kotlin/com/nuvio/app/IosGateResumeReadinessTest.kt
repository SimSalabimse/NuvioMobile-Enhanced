package com.nuvio.app

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.repeatOnLifecycle
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Home reports main-content readiness from its own controller. The overlay sits above
 * that Home screen. After a background resume the overlay's Compose lifecycle can stay
 * CREATED (the window was reattached without viewWillAppear) while Home stays resumed
 * and the hero carousel keeps advancing.
 *
 * A STARTED-gated collector never sees the later true, so the shell leaves the tab bar
 * off and the full-screen gate eating touches. An unscoped collector applies it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class IosGateResumeReadinessTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun createdOverlayStillAppliesHomeReadiness() = runBlocking(Dispatchers.Main) {
        val ready = MutableStateFlow(false)
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry.createUnsafe(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.CREATED

        val gated = mutableListOf<Boolean>()
        val applied = mutableListOf<Boolean>()
        val started = CompletableDeferred<Unit>()
        val gatedJob = launch {
            started.complete(Unit)
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                ready.collect { gated += it }
            }
        }
        val appliedJob = launch { ready.collect { applied += it } }
        started.await()
        yield()

        ready.value = true
        yield()

        assertTrue(gated.isEmpty())
        assertEquals(listOf(false, true), applied)

        owner.registry.currentState = Lifecycle.State.RESUMED
        yield()
        assertEquals(listOf(true), gated)

        gatedJob.cancel()
        appliedJob.cancel()
    }

    @Test
    fun overlayCollectsMainContentReadyWithoutItsOwnLifecycle() {
        val source = locate("composeApp/src/commonMain/kotlin/com/nuvio/app/AppGate.kt").readText()
        val ready = source.substringAfter("val externalMainContentReady")
            .substringBefore("LaunchedEffect(profileSelectionTransitionActive)")
        assertTrue(ready.contains("mainContentReady.collectAsState()"))
        assertFalse(ready.contains("mainContentReady.collectAsStateWithLifecycle()"))
    }

    private fun locate(relative: String): File {
        val start = File(System.getProperty("user.dir").orEmpty().ifEmpty { "." })
        return generateSequence(start) { it.parentFile }
            .take(6)
            .map { File(it, relative) }
            .firstOrNull { it.isFile }
            ?: error("Missing $relative from ${start.absolutePath}")
    }
}
