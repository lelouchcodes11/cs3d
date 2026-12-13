package com.lagradost.desktop.isolate

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkerCdsTest {
    private lateinit var tempDir: File

    @BeforeTest
    fun setUp() {
        tempDir = File.createTempFile("workercds-test", "").also {
            it.delete()
            it.mkdirs()
        }
    }

    @AfterTest
    fun tearDown() {
        if (::tempDir.isInitialized) tempDir.deleteRecursively()
    }

    @Test
    fun keyAndArchiveDistinguishNormalAndLowEndProfiles() {
        val javaHome = File(tempDir, "jre")
        val classpath = listOf(File(tempDir, "app.jar").absolutePath, File(tempDir, "dep.jar").absolutePath)

        val normalKey = WorkerCds.key(javaHome, classpath, WorkerResourceBudget.PROFILE_NORMAL)
        val lowEndKey = WorkerCds.key(javaHome, classpath, WorkerResourceBudget.PROFILE_LOW_END)
        assertNotEquals(normalKey, lowEndKey, "normal and low-end profiles must produce distinct AppCDS keys")

        val cdsDir = File(tempDir, "cds").also { it.mkdirs() }
        val normalArchive = File(cdsDir, "worker-$normalKey.jsa").also { it.writeText("normal-archive") }

        assertEquals(normalArchive, WorkerCds.archive(tempDir, javaHome, classpath, WorkerResourceBudget.PROFILE_NORMAL))
        assertNull(
            WorkerCds.archive(tempDir, javaHome, classpath, WorkerResourceBudget.PROFILE_LOW_END),
            "low-end profile must never load an archive trained with normal heap/stack flags",
        )
    }

    @Test
    fun trainLaterSkipsInLowEndModeAndDuringActivePlayback() {
        val javaHome = File(tempDir, "jre")
        val javaExe = File(javaHome, "bin/java")
        val classpath = listOf(File(tempDir, "app.jar").absolutePath)
        val trainCalls = AtomicInteger(0)

        // Low-end mode skips immediately without scheduling a background thread
        val lowEndScheduled = WorkerCds.trainLater(
            root = tempDir,
            javaHome = javaHome,
            javaExe = javaExe,
            classpath = classpath,
            env = emptyMap(),
            args = { _, _ -> emptyList() },
            budget = WorkerResourceBudget.lowEnd,
            isPlaybackActive = { false },
            currentBudget = { WorkerResourceBudget.lowEnd },
            delayMs = 0L,
            trainAction = { _, _, _, _, _, _, _ -> trainCalls.incrementAndGet() },
        )
        assertFalse(lowEndScheduled, "trainLater must skip in low-end mode")
        assertEquals(0, trainCalls.get())

        // Active playback skips immediately without scheduling a background thread
        val playbackScheduled = WorkerCds.trainLater(
            root = tempDir,
            javaHome = javaHome,
            javaExe = javaExe,
            classpath = classpath,
            env = emptyMap(),
            args = { _, _ -> emptyList() },
            budget = WorkerResourceBudget.normal,
            isPlaybackActive = { true },
            currentBudget = { WorkerResourceBudget.normal },
            delayMs = 0L,
            trainAction = { _, _, _, _, _, _, _ -> trainCalls.incrementAndGet() },
        )
        assertFalse(playbackScheduled, "trainLater must skip while playback is active")
        assertEquals(0, trainCalls.get())

        // If playback starts during the delay window, training is skipped after waking up
        val playbackNow = AtomicBoolean(false)
        val postDelayChecks = CountDownLatch(1)
        val scheduledBeforePlayback = WorkerCds.trainLater(
            root = tempDir,
            javaHome = javaHome,
            javaExe = javaExe,
            classpath = classpath,
            env = emptyMap(),
            args = { _, _ -> emptyList() },
            budget = WorkerResourceBudget.normal,
            isPlaybackActive = {
                val active = playbackNow.get()
                if (active) postDelayChecks.countDown()
                active
            },
            currentBudget = { WorkerResourceBudget.normal },
            delayMs = 40L,
            trainAction = { _, _, _, _, _, _, _ -> trainCalls.incrementAndGet() },
        )
        playbackNow.set(true)
        assertTrue(scheduledBeforePlayback)
        assertTrue(postDelayChecks.await(2, TimeUnit.SECONDS), "post-delay playback check should execute")
        Thread.sleep(50L)
        assertEquals(0, trainCalls.get(), "training must be skipped if playback becomes active before JVM launch")

        // Normal mode without playback schedules and runs with the normal profile key
        val trainedLatch = CountDownLatch(1)
        val trainedProfile = AtomicReference<String?>(null)
        val normalScheduled = WorkerCds.trainLater(
            root = tempDir,
            javaHome = javaHome,
            javaExe = javaExe,
            classpath = classpath,
            env = emptyMap(),
            args = { _, _ -> emptyList() },
            budget = WorkerResourceBudget.normal,
            isPlaybackActive = { false },
            currentBudget = { WorkerResourceBudget.normal },
            delayMs = 0L,
            trainAction = { _, _, _, _, _, _, profile ->
                trainedProfile.set(profile)
                trainCalls.incrementAndGet()
                trainedLatch.countDown()
            },
        )
        assertTrue(normalScheduled, "trainLater must schedule in normal mode when not playing")
        assertTrue(trainedLatch.await(2, TimeUnit.SECONDS), "training action should run")
        assertEquals(1, trainCalls.get())
        assertEquals(WorkerResourceBudget.PROFILE_NORMAL, trainedProfile.get())
    }

    @Test
    fun shouldTrainReflectsBudgetAndPlaybackGates() {
        val classpath = listOf("/app/lib/a.jar", "/app/lib/b.jar")
        assertTrue(WorkerCds.shouldTrain(classpath, WorkerResourceBudget.normal, playbackActive = false))
        assertFalse(WorkerCds.shouldTrain(classpath, WorkerResourceBudget.lowEnd, playbackActive = false))
        assertFalse(WorkerCds.shouldTrain(classpath, WorkerResourceBudget.normal, playbackActive = true))
        assertFalse(WorkerCds.shouldTrain(emptyList(), WorkerResourceBudget.normal, playbackActive = false))
        assertNotNull(WorkerCds.key(File(tempDir, "jre"), classpath, WorkerResourceBudget.PROFILE_NORMAL))
    }
}
