package com.lagradost.desktop.ui.screens.home

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.desktop.core.Kids
import com.lagradost.desktop.core.VmScope
import com.lagradost.desktop.runtime.AndroidRuntime
import com.lagradost.desktop.ui.fluent.Appearance
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HomeLayoutCacheTest {
    private var savedDataDir: File? = null
    private var tempDataDir: File? = null
    private val savedNowMs = HomeLayout.nowMs
    private val registeredProviders = mutableListOf<MainAPI>()
    private val clock = AtomicLong(1_000_000L)

    @BeforeTest
    fun setUp() {
        savedDataDir = if (AndroidRuntime.isInitialized) AndroidRuntime.dataDir else null
        tempDataDir = Files.createTempDirectory("home-layout-cache-test").toFile().also {
            AndroidRuntime.init(it)
        }
        if (runCatching { AndroidRuntime.context }.isFailure) {
            AndroidRuntime.startApplication(android.app.Application())
        }
        clock.set(1_000_000L)
        HomeLayout.nowMs = { clock.get() }
        HomeLayout.clearMixedCache()
        HomeLayout.setMixed(emptyList())
    }

    @AfterTest
    fun tearDown() {
        HomeLayout.nowMs = savedNowMs
        HomeLayout.clearMixedCache()
        runCatching { HomeLayout.setMixed(emptyList()) }
        runCatching { Kids.set(DataStoreHelper.selectedKeyIndex, false, emptySet()) }
        synchronized(APIHolder.allProviders) {
            APIHolder.allProviders.removeAll(registeredProviders.toSet())
        }
        registeredProviders.clear()
        savedDataDir?.let { AndroidRuntime.init(it) }
        tempDataDir?.deleteRecursively()
        tempDataDir = null
    }

    private fun registerProvider(api: MainAPI): MainAPI {
        synchronized(APIHolder.allProviders) {
            APIHolder.allProviders.add(api)
        }
        registeredProviders.add(api)
        return api
    }

    private fun fakeProvider(
        providerName: String,
        calls: AtomicInteger,
        onRequest: suspend (MainAPI, MainPageRequest) -> HomePageResponse,
    ): MainAPI = registerProvider(object : MainAPI() {
        override var name = providerName
        override var mainUrl = "https://example.invalid"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Movie)
        override val mainPage = mainPageOf("popular" to "Popular")
        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
            calls.incrementAndGet()
            return onRequest(this, request)
        }
    })

    private fun nonEmptyResponse(api: MainAPI, rowName: String, title: String = "Item 1"): HomePageResponse =
        newHomePageResponse(
            rowName,
            listOf(api.newMovieSearchResponse(title, "https://example.invalid/$title", TvType.Movie)),
        )

    @Test
    fun firstHeroIsPlayableBeforeSlowShelvesFinishAndEachTitleLoadsOnce() = checkFirstHero(sequential = false)

    @Test
    fun sequentialProviderCompletesShelvesBeforeFetchingDetails() = checkFirstHero(sequential = true)

    private fun checkFirstHero(sequential: Boolean) = runBlocking {
        val release = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        val details = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val provider = registerProvider(object : MainAPI() {
            override var name = "EarlyBanner-" + System.nanoTime()
            override var mainUrl = "https://example.invalid"
            override val hasMainPage = true
            override var sequentialMainPage = sequential
            override val mainPage = mainPageOf("first" to "Fast", "second" to "Slow")
            override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
                if (request.name == "Slow") {
                    waiting.complete(Unit)
                    release.await()
                }
                val cards = (1..4).map { n ->
                    newMovieSearchResponse(request.name + n, "/${request.name}$n") {
                        posterUrl = "$mainUrl/poster$n"
                    }
                }
                return newHomePageResponse(request.name, cards, hasNext = false)
            }
            override suspend fun load(url: String): LoadResponse {
                details.add(url)
                return newMovieLoadResponse(url.substringAfterLast('/'), url, TvType.Movie, "local")
            }
        })
        val original = Appearance.homeBanner
        val scope = VmScope()
        try {
            Appearance.homeBanner = true
            val vm = scope.get<HomeViewModel>()
            fun slides() = (vm.preview.value as? Resource.Success)?.value?.second.orEmpty()
            vm.loadAndCancel(provider.name).join()
            withTimeout(5_000) {
                waiting.await()
                if (sequential) {
                    while (vm.pendingHero.value == null) delay(10)
                    assertTrue(details.isEmpty())
                } else {
                    while (slides().isEmpty()) delay(10)
                    assertTrue(vm.page.value is Resource.Loading)
                    assertEquals(1, details.size)
                    assertTrue(slides().single().name.startsWith("Fast"))
                }
                val first = slides().firstOrNull()
                release.complete(Unit)
                while (slides().size != 8) delay(10)
                if (first != null) assertEquals(first.url, slides().first().url)
                assertEquals(8, details.size)
                assertEquals(8, details.toSet().size)
            }
        } finally {
            release.complete(Unit)
            scope.clear()
            Appearance.homeBanner = original
        }
    }

    @Test
    fun slowFirstLookupDoesNotBlockOtherTitlesOrReplaceTheVisibleOne() = runBlocking {
        val lookupStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val provider = registerProvider(object : MainAPI() {
            override var name = "SlowTitle-" + System.nanoTime()
            override var mainUrl = "https://example.invalid"
            override val hasMainPage = true
            override val mainPage = mainPageOf("one" to "First", "two" to "Other")
            override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
                if (request.name == "Other") lookupStarted.await()
                val card = newMovieSearchResponse(request.name, "/${request.name}") {
                    posterUrl = "$mainUrl/poster"
                }
                return newHomePageResponse(request.name, listOf(card), hasNext = false)
            }
            override suspend fun load(url: String): LoadResponse {
                calls.incrementAndGet()
                if (url.endsWith("First")) {
                    lookupStarted.complete(Unit)
                    release.await()
                }
                return newMovieLoadResponse(url.substringAfterLast('/'), url, TvType.Movie, "local")
            }
        })
        val original = Appearance.homeBanner
        val scope = VmScope()
        try {
            Appearance.homeBanner = true
            val vm = scope.get<HomeViewModel>()
            fun slides() = (vm.preview.value as? Resource.Success)?.value?.second.orEmpty()
            vm.loadAndCancel(provider.name).join()
            withTimeout(5_000) {
                while (slides().isEmpty()) delay(10)
                assertEquals("Other", slides().single().name)
                release.complete(Unit)
                while (slides().size < 2) delay(10)
                assertEquals(listOf("Other", "First"), slides().map { it.name })
                assertEquals(2, calls.get())
            }
        } finally {
            release.complete(Unit)
            scope.clear()
            Appearance.homeBanner = original
        }
    }

    @Test
    fun hiddenBannerDefersDetailsAndResumesOnlyTheCurrentShelfOnce() = runBlocking {
        val shelfCalls = AtomicInteger()
        val details = java.util.concurrent.ConcurrentLinkedQueue<String>()
        fun provider(label: String) = registerProvider(object : MainAPI() {
            override var name = "Banner-$label-" + System.nanoTime()
            override var mainUrl = "https://example.invalid"
            override val hasMainPage = true
            override val mainPage = mainPageOf("popular" to label)
            override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
                shelfCalls.incrementAndGet()
                return nonEmptyResponse(this, label, label)
            }
            override suspend fun load(url: String): LoadResponse {
                details.add(label)
                return newMovieLoadResponse(label, url, TvType.Movie, "local")
            }
        })
        val original = Appearance.homeBanner
        val scope = VmScope()
        try {
            Appearance.homeBanner = false
            val vm = scope.get<HomeViewModel>()
            for (label in listOf("Previous", "Current")) {
                vm.loadAndCancel(provider(label).name).join()
                withTimeout(5_000) {
                    while ((vm.page.value as? Resource.Success)?.value?.containsKey(label) != true) delay(10)
                }
            }
            assertTrue(details.isEmpty())
            Appearance.homeBanner = true
            vm.resumeDeferredBanner()
            vm.resumeDeferredBanner()
            withTimeout(5_000) {
                while (vm.preview.value !is Resource.Success) delay(10)
            }
            val slides = (vm.preview.value as Resource.Success).value.second
            assertEquals(listOf("Current"), slides.map { it.name })
            assertEquals(listOf("Current"), details.toList())
            assertEquals(2, shelfCalls.get())
        } finally {
            scope.clear()
            Appearance.homeBanner = original
        }
    }

    @Test
    fun cacheHitWithinTtlAndRefetchAfterExpiry() = runBlocking {
        val calls = AtomicInteger(0)
        val providerName = "MixedCacheTtlProvider"
        fakeProvider(providerName, calls) { api, req ->
            nonEmptyResponse(api, req.name, "Movie-${calls.get()}")
        }
        HomeLayout.setMixed(listOf(providerName))

        assertTrue(HomeLayout.cachedMixed("Primary").isEmpty(), "Cold cache should be empty")

        val first = HomeLayout.loadMixed("Primary")
        assertEquals(1, calls.get())
        assertEquals(listOf("Popular · $providerName"), first.map { it.first })

        // cachedMixed and loadMixed within TTL must reuse cached rows without calling the provider again
        val cached = HomeLayout.cachedMixed("Primary")
        assertEquals(first.map { it.first }, cached.map { it.first })

        clock.addAndGet(HomeLayout.MIX_TTL_MS - 1L)
        val second = HomeLayout.loadMixed("Primary")
        assertEquals(1, calls.get(), "Calls within TTL must hit the cache")
        assertEquals(first.map { it.first }, second.map { it.first })

        // Advancing past TTL must expire the entry and fetch again
        clock.addAndGet(2L)
        assertTrue(HomeLayout.cachedMixed("Primary").isEmpty(), "Expired cache entry should not be returned")

        val third = HomeLayout.loadMixed("Primary")
        assertEquals(2, calls.get(), "Calls after TTL expiry must re-fetch from provider")
        assertEquals("Movie-2", third.single().second.list.list.single().name)
    }

    @Test
    fun concurrentLoadMixedCallsCoalesceIntoSingleFetch() = runBlocking {
        val calls = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val providerName = "MixedCoalesceProvider"
        fakeProvider(providerName, calls) { api, req ->
            started.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS), "Timed out waiting to release fake provider")
            nonEmptyResponse(api, req.name, "CoalescedMovie")
        }
        HomeLayout.setMixed(listOf(providerName))

        val callers = (1..6).map {
            async(Dispatchers.IO) { HomeLayout.loadMixed("Primary") }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS), "Expected provider fetch to start")
        delay(50)
        // Cancel one waiter and confirm others still receive the coalesced response
        callers.first().cancel()
        release.countDown()

        val results = callers.drop(1).awaitAll()
        assertEquals(1, calls.get(), "Concurrent loadMixed calls for the same key must coalesce")
        assertTrue(results.all { it.size == 1 && it.single().first == "Popular · $providerName" })
    }

    @Test
    fun explicitClearMixedCacheForcesFreshFetch() = runBlocking {
        val calls = AtomicInteger(0)
        val providerName = "MixedClearProvider"
        fakeProvider(providerName, calls) { api, req ->
            nonEmptyResponse(api, req.name, "Title-${calls.get()}")
        }
        HomeLayout.setMixed(listOf(providerName))

        val first = HomeLayout.loadMixed("Primary")
        assertEquals(1, calls.get())
        assertEquals(1, HomeLayout.cachedMixed("Primary").size)
        assertEquals("Title-1", first.single().second.list.list.single().name)

        HomeLayout.clearMixedCache()
        assertTrue(HomeLayout.cachedMixed("Primary").isEmpty(), "clearMixedCache must evict cached rows")

        val second = HomeLayout.loadMixed("Primary")
        assertEquals(2, calls.get(), "loadMixed after clearMixedCache must re-fetch")
        assertEquals("Title-2", second.single().second.list.list.single().name)
    }

    @Test
    fun emptyResponsesAreNotCachedAndRecoverOnNextVisit() = runBlocking {
        val calls = AtomicInteger(0)
        val shouldFail = AtomicBoolean(true)
        val providerName = "MixedEmptyProvider"
        fakeProvider(providerName, calls) { api, req ->
            if (shouldFail.get()) newHomePageResponse(req.name, emptyList())
            else nonEmptyResponse(api, req.name, "RecoveredMovie")
        }
        HomeLayout.setMixed(listOf(providerName))

        val first = HomeLayout.loadMixed("Primary")
        assertTrue(first.isEmpty(), "Empty provider response should return empty list")
        assertTrue(HomeLayout.cachedMixed("Primary").isEmpty(), "Empty response must not be cached")
        assertEquals(1, calls.get())

        shouldFail.set(false)
        val second = HomeLayout.loadMixed("Primary")
        assertEquals(2, calls.get(), "Next visit must retry after an empty response")
        assertEquals(1, second.size)
        assertEquals("RecoveredMovie", second.single().second.list.list.single().name)
        assertEquals(1, HomeLayout.cachedMixed("Primary").size, "Recovered non-empty response should be cached")
    }

    @Test
    fun kidsVersionChangeIsolatesMixedCacheKey() = runBlocking {
        val calls = AtomicInteger(0)
        val providerName = "MixedKidsProvider"
        fakeProvider(providerName, calls) { api, req ->
            nonEmptyResponse(api, req.name, "FamilyMovie")
        }
        HomeLayout.setMixed(listOf(providerName))

        val before = HomeLayout.loadMixed("Primary")
        assertEquals(1, before.size)
        assertEquals(1, HomeLayout.cachedMixed("Primary").size)

        // Enabling a kids profile that does not allow this provider bumps Kids.version
        Kids.set(DataStoreHelper.selectedKeyIndex, true, emptySet())
        assertTrue(HomeLayout.cachedMixed("Primary").isEmpty(), "Kids.version change must not reuse prior cached rows")

        val underKids = HomeLayout.loadMixed("Primary")
        assertTrue(underKids.isEmpty(), "Disallowed provider must not be returned under kids profile")
        assertEquals(1, calls.get(), "Disallowed provider should be filtered out before fetching")
    }
}
