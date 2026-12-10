package com.lagradost.desktop.ui.screens.settings

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class ResetDialogsTest {

    @Test
    fun triggerResetSettingsRunsOffCallingThreadIgnoresDuplicatesAndNotifiesRefusal() {
        val callerThread = Thread.currentThread().name
        val workerThread = AtomicReference<String?>()
        val requestCalls = AtomicInteger(0)
        val refusedCalls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)

        val firstAccepted = triggerResetSettings(
            request = {
                workerThread.set(Thread.currentThread().name)
                requestCalls.incrementAndGet()
                entered.countDown()
                release.await(3, TimeUnit.SECONDS)
                false
            },
            onRefused = {
                refusedCalls.incrementAndGet()
                finished.countDown()
            },
        )
        assertTrue(firstAccepted, "First reset click should be accepted")
        assertTrue(entered.await(3, TimeUnit.SECONDS), "Reset request should start on background thread")

        // Duplicate click while reset is in flight must be ignored
        val duplicateAccepted = triggerResetSettings(
            request = { requestCalls.incrementAndGet(); true },
            onRefused = { refusedCalls.incrementAndGet() },
        )
        assertFalse(duplicateAccepted, "Duplicate click while reset is running must be ignored")

        release.countDown()
        assertTrue(finished.await(3, TimeUnit.SECONDS), "Refusal callback should run when request returns false")

        assertNotEquals(callerThread, workerThread.get(), "ResetApp.request must run off the caller/EDT thread")
        assertEquals(1, requestCalls.get(), "Only one reset request should have executed")
        assertEquals(1, refusedCalls.get(), "Refusal toast callback should fire once")

        // After the first attempt completes, another attempt is allowed
        val retryDone = CountDownLatch(1)
        val retryAccepted = triggerResetSettings(
            request = { retryDone.countDown(); true },
            onRefused = { refusedCalls.incrementAndGet() },
        )
        assertTrue(retryAccepted, "Subsequent reset after completion should be accepted")
        assertTrue(retryDone.await(3, TimeUnit.SECONDS))
        assertEquals(1, refusedCalls.get(), "Successful reset must not call onRefused")
    }
}
