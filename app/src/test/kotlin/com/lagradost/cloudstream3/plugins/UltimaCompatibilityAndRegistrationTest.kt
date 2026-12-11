package com.lagradost.cloudstream3.plugins

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.extractorApis
import com.lagradost.cloudstream3.utils.txt
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UltimaCompatibilityAndRegistrationTest {
    @Test
    fun repositoryManagerExposesBothTwoArgAndThreeArgGetRepoPluginsJvmDescriptors() {
        val cls = RepositoryManager::class.java
        val twoArg = cls.getMethod("getRepoPlugins", RepositoryData::class.java, Continuation::class.java)
        val threeArg = cls.getMethod("getRepoPlugins", RepositoryData::class.java, Boolean::class.javaPrimitiveType, Continuation::class.java)
        assertNotNull(twoArg, "RepositoryManager must expose (RepositoryData, Continuation) for compiled Android extensions like Ultima")
        assertNotNull(threeArg, "RepositoryManager must expose (RepositoryData, boolean, Continuation) for cache-bypass callers")
    }

    @Test
    fun threadLocalRegistrationSuppressionDoesNotDropConcurrentPluginRegistrations() {
        val plugin = object : Plugin() {}
        plugin.filename = "/tmp/test-concurrent-plugin.cs3"

        val suppressedEntered = CountDownLatch(1)
        val concurrentDone = CountDownLatch(1)
        val suppressedDone = CountDownLatch(1)

        val concurrentMainApi = object : MainAPI() {
            override var name = "ConcurrentMainAPI_${System.nanoTime()}"
            override var mainUrl = "https://concurrent.example"
        }
        val suppressedMainApi = object : MainAPI() {
            override var name = "SuppressedMainAPI_${System.nanoTime()}"
            override var mainUrl = "https://suppressed.example"
        }
        val concurrentExtractor = object : ExtractorApi() {
            override val name = "ConcurrentExtractor_${System.nanoTime()}"
            override val mainUrl = "https://concurrent-ext.example"
            override val requiresReferer = false
            override suspend fun getUrl(url: String, referer: String?) = null
        }
        val suppressedExtractor = object : ExtractorApi() {
            override val name = "SuppressedExtractor_${System.nanoTime()}"
            override val mainUrl = "https://suppressed-ext.example"
            override val requiresReferer = false
            override suspend fun getUrl(url: String, referer: String?) = null
        }
        val concurrentAction = object : VideoClickAction() {
            override val name = txt("ConcurrentAction_${System.nanoTime()}")
            override fun shouldShow(context: android.content.Context?, video: ResultEpisode?) = false
            override suspend fun runAction(context: android.content.Context?, video: ResultEpisode, result: LinkLoadingResult, index: Int?) {}
        }
        val suppressedAction = object : VideoClickAction() {
            override val name = txt("SuppressedAction_${System.nanoTime()}")
            override fun shouldShow(context: android.content.Context?, video: ResultEpisode?) = false
            override suspend fun runAction(context: android.content.Context?, video: ResultEpisode, result: LinkLoadingResult, index: Int?) {}
        }

        try {
            val settingsThread = Thread {
                val prev = BasePlugin.registrationSuppressed
                BasePlugin.registrationSuppressed = true
                try {
                    suppressedEntered.countDown()
                    assertTrue(concurrentDone.await(5, TimeUnit.SECONDS))
                    plugin.registerMainAPI(suppressedMainApi)
                    plugin.registerExtractorAPI(suppressedExtractor)
                    plugin.registerVideoClickAction(suppressedAction)
                } finally {
                    BasePlugin.registrationSuppressed = prev
                    suppressedDone.countDown()
                }
            }
            settingsThread.start()

            assertTrue(suppressedEntered.await(5, TimeUnit.SECONDS))
            assertFalse(BasePlugin.registrationSuppressed, "Suppression on settings thread must not leak to loader thread")

            plugin.registerMainAPI(concurrentMainApi)
            plugin.registerExtractorAPI(concurrentExtractor)
            plugin.registerVideoClickAction(concurrentAction)
            concurrentDone.countDown()

            assertTrue(suppressedDone.await(5, TimeUnit.SECONDS))

            assertTrue(APIHolder.allProviders.any { it === concurrentMainApi }, "Concurrent registerMainAPI must succeed")
            assertTrue(extractorApis.any { it === concurrentExtractor }, "Concurrent registerExtractorAPI must succeed")
            assertTrue(VideoClickActionHolder.allVideoClickActions.any { it === concurrentAction }, "Concurrent registerVideoClickAction must succeed")

            assertFalse(APIHolder.allProviders.any { it === suppressedMainApi }, "Suppressed registerMainAPI must be ignored")
            assertFalse(extractorApis.any { it === suppressedExtractor }, "Suppressed registerExtractorAPI must be ignored")
            assertFalse(VideoClickActionHolder.allVideoClickActions.any { it === suppressedAction }, "Suppressed registerVideoClickAction must be ignored")
        } finally {
            APIHolder.allProviders.remove(concurrentMainApi)
            APIHolder.allProviders.remove(suppressedMainApi)
            extractorApis.remove(concurrentExtractor)
            extractorApis.remove(suppressedExtractor)
            VideoClickActionHolder.allVideoClickActions.remove(concurrentAction)
            VideoClickActionHolder.allVideoClickActions.remove(suppressedAction)
        }
    }
}
