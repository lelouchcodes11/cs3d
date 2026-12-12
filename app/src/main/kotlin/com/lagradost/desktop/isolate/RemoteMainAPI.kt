package com.lagradost.desktop.isolate

import android.util.Log
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.syncproviders.SyncIdName
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import java.util.UUID

internal typealias RemoteCall = suspend (op: String, body: Any, timeoutMs: Long, onEvent: ((String, JsonNode) -> Unit)?) -> JsonNode
internal typealias RemoteCleanupCall = suspend (op: String, body: Any, timeoutMs: Long) -> JsonNode?

/**
 * A provider of an extension that runs in the sandbox, as the app sees it: the same [MainAPI] as any other, so the Home page, search, the title page and
 * the player use it without knowing. Every call goes over the pipe to the sandbox ([IsolatedHost]); no code of the extension is in this process.
 */
class RemoteMainAPI internal constructor(
    private val meta: Meta,
    private val rpcCall: RemoteCall = IsolatedHost::call,
    private val rpcCallIfRunning: RemoteCleanupCall = IsolatedHost::callIfRunning,
) : MainAPI() {
    constructor(meta: Meta) : this(meta, IsolatedHost::call, IsolatedHost::callIfRunning)

    /** What the sandbox tells about a provider when its extension is loaded */
    data class Meta(
        val path: String,
        val name: String,
        val mainUrl: String,
        val lang: String,
        val types: Set<TvType>,
        val hasMainPage: Boolean,
        val hasQuickSearch: Boolean,
        val usesWebView: Boolean,
        val instantLinkLoading: Boolean,
        val chromecast: Boolean,
        val download: Boolean,
        val vpn: VPNStatus,
        val providerType: ProviderType,
        val syncNames: Set<SyncIdName>,
        val mainPage: List<MainPageData>,
        val hasInterceptor: Boolean = false,
        /** The simple name of the provider's class in the extension (what a cloned site names as its parent) */
        val className: String? = null,
        /** A cloned site: the name of the provider it is a copy of (the copy is made in the sandbox, see ExtensionWorker.ensureClone) */
        val cloneOf: String? = null,
        val sequentialMainPage: Boolean = false,
        val sequentialMainPageDelay: Long = 0L,
        val sequentialMainPageScrollDelay: Long = 0L,
        val loadLinksTimeoutMs: Long? = null,
        val getMainPageTimeoutMs: Long? = null,
        val searchTimeoutMs: Long? = null,
        val quickSearchTimeoutMs: Long? = null,
        val loadTimeoutMs: Long? = null,
        val hasVerifier: Boolean = false,
        val canBeOverridden: Boolean = true,
    ) {
        companion object {
            private inline fun <reified E : Enum<E>> enumOf(name: String?, default: E): E =
                enumValues<E>().firstOrNull { it.name == name } ?: default

            fun from(path: String, descriptor: ProviderDescriptor): Meta = Meta(
                path = path,
                name = descriptor.name,
                mainUrl = descriptor.mainUrl,
                lang = descriptor.lang,
                types = descriptor.types.mapNotNull { t -> TvType.values().firstOrNull { it.name == t } }.toSet()
                    .ifEmpty { setOf(TvType.Movie, TvType.TvSeries) },
                hasMainPage = descriptor.hasMainPage,
                hasQuickSearch = descriptor.hasQuickSearch,
                usesWebView = descriptor.usesWebView,
                instantLinkLoading = descriptor.instantLinkLoading,
                chromecast = descriptor.hasChromecastSupport,
                download = descriptor.hasDownloadSupport,
                vpn = enumOf(descriptor.vpn, VPNStatus.None),
                providerType = enumOf(descriptor.providerType, ProviderType.DirectProvider),
                syncNames = descriptor.syncNames.mapNotNull { s -> SyncIdName.values().firstOrNull { it.name == s } }.toSet(),
                mainPage = descriptor.mainPage.map { MainPageData(it.name, it.data, it.horizontal) },
                hasInterceptor = descriptor.hasInterceptor,
                className = descriptor.className,
                sequentialMainPage = descriptor.sequentialMainPage,
                sequentialMainPageDelay = descriptor.sequentialMainPageDelay,
                sequentialMainPageScrollDelay = descriptor.sequentialMainPageScrollDelay,
                loadLinksTimeoutMs = descriptor.loadLinksTimeoutMs,
                getMainPageTimeoutMs = descriptor.getMainPageTimeoutMs,
                searchTimeoutMs = descriptor.searchTimeoutMs,
                quickSearchTimeoutMs = descriptor.quickSearchTimeoutMs,
                loadTimeoutMs = descriptor.loadTimeoutMs,
                hasVerifier = descriptor.hasVerifier,
                canBeOverridden = descriptor.canBeOverridden,
            )

            fun from(path: String, n: JsonNode): Meta = from(path, ProviderDescriptor.fromJson(n))
        }
    }

    companion object {
        internal const val MIN_RPC_TIMEOUT_MS = 5_000L
        internal const val MAX_RPC_TIMEOUT_MS = 480_000L
        private const val GET_LOAD_URL_TIMEOUT_MS = 60_000L
        private const val VERIFIER_START_TIMEOUT_MS = 20_000L
        private const val VERIFIER_STOP_TIMEOUT_MS = 10_000L
        internal const val IPC_TIMEOUT_HEADROOM_MS = 10_000L

        internal fun rpcTimeoutMs(hint: Long?, defaultMs: Long): Long =
            if (hint != null) hint.coerceIn(MIN_RPC_TIMEOUT_MS, MAX_RPC_TIMEOUT_MS) + IPC_TIMEOUT_HEADROOM_MS
            else defaultMs.coerceIn(MIN_RPC_TIMEOUT_MS, MAX_RPC_TIMEOUT_MS)
    }

    init {
        name = meta.name
        mainUrl = meta.mainUrl
        lang = meta.lang
        sourcePlugin = meta.path
        canBeOverridden = meta.canBeOverridden && meta.cloneOf == null
    }

    val className: String? get() = meta.className
    override val overrideClassName: String? get() = meta.className ?: super.overrideClassName
    val isClone: Boolean get() = meta.cloneOf != null
    internal val providerPath: String get() = meta.path
    internal val providerName: String get() = meta.name
    internal val cloneParentName: String? get() = meta.cloneOf

    /** This provider under another name and address (Settings > General > Clone site) */
    fun cloned(name: String, url: String, lang: String): RemoteMainAPI = RemoteMainAPI(
        meta.copy(name = name, mainUrl = url.trimEnd('/'), lang = lang, cloneOf = meta.name, mainPage = mainPage.toList()),
        rpcCall,
        rpcCallIfRunning,
    )

    override val supportedTypes: Set<TvType> = meta.types
    override val hasMainPage: Boolean = meta.hasMainPage
    override val hasQuickSearch: Boolean = meta.hasQuickSearch
    override val usesWebView: Boolean = meta.usesWebView
    override val instantLinkLoading: Boolean = meta.instantLinkLoading
    override val hasChromecastSupport: Boolean = meta.chromecast
    override val hasDownloadSupport: Boolean = meta.download
    override val vpnStatus: VPNStatus = meta.vpn
    override val providerType: ProviderType = meta.providerType
    override val supportedSyncNames: Set<SyncIdName> = meta.syncNames
    @Volatile
    private var _mainPage: List<MainPageData> = java.util.concurrent.CopyOnWriteArrayList(meta.mainPage)
    override val mainPage: List<MainPageData> get() = _mainPage

    internal fun updateMainPage(pages: List<MainPageData>) {
        _mainPage = java.util.concurrent.CopyOnWriteArrayList(pages)
    }
    override var sequentialMainPage: Boolean = meta.sequentialMainPage
    override var sequentialMainPageDelay: Long = meta.sequentialMainPageDelay
    override var sequentialMainPageScrollDelay: Long = meta.sequentialMainPageScrollDelay
    override val loadLinksTimeoutMs: Long? = meta.loadLinksTimeoutMs
    override val getMainPageTimeoutMs: Long? = meta.getMainPageTimeoutMs
    override val searchTimeoutMs: Long? = meta.searchTimeoutMs
    override val quickSearchTimeoutMs: Long? = meta.quickSearchTimeoutMs
    override val loadTimeoutMs: Long? = meta.loadTimeoutMs

    /** Set when the extension was moved into the app while this provider was in use: the calls that follow (and the one that was running) go to it */
    @Volatile var moved: MainAPI? = null

    /** A call for this provider's extension in the sandbox (used by [RemoteInterceptor]) */
    internal suspend fun callHost(op: String, timeoutMs: Long, vararg pairs: Pair<String, Any?>): JsonNode = rpcCall(op, body(*pairs), timeoutMs, null)

    /** A raw RPC call using this provider's RPC channel (used by [RemoteInterceptor] for stream read/close) */
    internal suspend fun callRaw(op: String, body: Any, timeoutMs: Long): JsonNode = rpcCall(op, body, timeoutMs, null)

    /**
     * The extension's video interceptor runs in the sandbox, around a request the sandbox makes (see [RemoteInterceptor]); asked once per link, as the player does.
     * Null when the extension has none for this link.
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): okhttp3.Interceptor? {
        moved?.let { return it.getVideoInterceptor(extractorLink) }
        // a link on the extension's own little server (GoTaku serves its videos from http://127.0.0.1:<port>/...): that server runs in the sandbox,
        // which this process cannot connect to (an AppContainer's loopback is closed to other processes), so every request of the link is made there
        if (onLoopback(extractorLink.url)) return RemoteInterceptor(this, extractorLink)
        if (!meta.hasInterceptor) return null
        val has = runCatching { kotlinx.coroutines.runBlocking { callHost("hasInterceptor", 20_000, "link" to IsolationSerde.write(extractorLink, ExtractorLink::class.java)).asBoolean() } }.getOrDefault(false)
        return if (has) RemoteInterceptor(this, extractorLink) else null
    }

    private fun onLoopback(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull()?.lowercase()?.removePrefix("[")?.removeSuffix("]") ?: return false
        return host == "localhost" || host == "::1" || host.startsWith("127.")
    }

    private fun body(vararg pairs: Pair<String, Any?>) =
        mapper.createObjectNode().put("path", meta.path).put("api", meta.name).also { n -> if (meta.cloneOf != null) n.put("cloneOf", meta.cloneOf).put("cloneUrl", meta.mainUrl).put("cloneLang", meta.lang) }.also { n -> pairs.forEach { (k, v) -> n.set<JsonNode>(k, mapper.valueToTree(v)) } }

    private fun items(node: JsonNode?): List<SearchResponse> =
        node?.mapNotNull { IsolationSerde.read(it, SearchResponse::class.java) }.orEmpty()

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        moved?.let { return it.getMainPage(page, request) }
        val reply = rpcCall(
            "mainPage",
            body("page" to page, "name" to request.name, "data" to request.data, "horizontal" to request.horizontalImages),
            rpcTimeoutMs(getMainPageTimeoutMs, 90_000L),
            null,
        )
        if (reply.isNull) return null
        val lists = reply.get("lists").map { l -> HomePageList(l.get("name").asText(), items(l.get("list")), l.get("horizontal").asBoolean()) }
        return moved?.getMainPage(page, request) ?: newHomePageResponse(lists, hasNext = reply.get("hasNext").asBoolean())
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        moved?.let { return it.search(query, page) }
        val reply = rpcCall("search", body("q" to query, "page" to page), rpcTimeoutMs(searchTimeoutMs, 90_000L), null)
        if (reply.isNull) return null
        return moved?.search(query, page) ?: newSearchResponseList(items(reply.get("items")), hasNext = reply.get("hasNext").asBoolean())
    }

    override suspend fun search(query: String): List<SearchResponse>? = search(query, 1)?.items

    override suspend fun quickSearch(query: String): List<SearchResponse>? {
        moved?.let { return it.quickSearch(query) }
        val reply = rpcCall("quickSearch", body("q" to query), rpcTimeoutMs(quickSearchTimeoutMs, 60_000L), null)
        return if (reply.isNull) null else items(reply.get("items"))
    }

    override suspend fun load(url: String): LoadResponse? {
        moved?.let { return it.load(url) }
        val reply = rpcCall("load", body("url" to url), rpcTimeoutMs(loadTimeoutMs, 120_000L), null)
        return moved?.load(url) ?: if (reply.isNull) null else IsolationSerde.read(reply, LoadResponse::class.java)
    }

    override suspend fun getLoadUrl(name: SyncIdName, id: String): String? {
        moved?.let { return it.getLoadUrl(name, id) }
        val reply = rpcCall("getLoadUrl", body("syncName" to name.name, "id" to id), GET_LOAD_URL_TIMEOUT_MS, null)
        moved?.let { return it.getLoadUrl(name, id) }
        return reply.takeIf { !it.isNull }?.asText()
    }

    override suspend fun extractorVerifierJob(extractorData: String?) {
        moved?.let { return it.extractorVerifierJob(extractorData) }
        if (!meta.hasVerifier) throw NotImplementedError("An operation is not implemented.")
        val handleId = UUID.randomUUID().toString()
        var shouldStop = false
        IsolatedHost.onVerifierStarted(handleId)
        try {
            try {
                rpcCall("verifierStart", body("id" to handleId, "data" to extractorData), VERIFIER_START_TIMEOUT_MS, null)
                shouldStop = true
            } catch (c: CancellationException) {
                shouldStop = true
                throw c
            }
            moved?.let { target ->
                withContext(NonCancellable) {
                    runCatching { rpcCallIfRunning("verifierStop", body("id" to handleId), VERIFIER_STOP_TIMEOUT_MS) }
                }
                shouldStop = false
                IsolatedHost.onVerifierStopped(handleId)
                return target.extractorVerifierJob(extractorData)
            }
            awaitCancellation()
        } finally {
            IsolatedHost.onVerifierStopped(handleId)
            if (shouldStop) {
                withContext(NonCancellable) {
                    runCatching { rpcCallIfRunning("verifierStop", body("id" to handleId), VERIFIER_STOP_TIMEOUT_MS) }
                }
            }
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        moved?.let { return it.loadLinks(data, isCasting, subtitleCallback, callback) }
        val reply = rpcCall("loadLinks", body("data" to data, "casting" to isCasting), rpcTimeoutMs(loadLinksTimeoutMs, 300_000L)) { op, node ->
            when (op) {
                "link" -> IsolationSerde.read(node, ExtractorLink::class.java)?.let(callback) ?: Log.w("RemoteMainAPI", "a link of $name could not be read")
                "sub" -> IsolationSerde.plain(node, SubtitleFile::class.java)?.let(subtitleCallback)
            }
        }
        // moved into the app while this was running: what the sandbox could not do (it had no browser) is done again by the extension in the app
        moved?.let { return it.loadLinks(data, isCasting, subtitleCallback, callback) }
        return reply.get("ok")?.asBoolean() == true
    }
}
