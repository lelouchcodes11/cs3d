package com.lagradost.desktop.isolate

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.ProviderType
import com.lagradost.cloudstream3.VPNStatus
import com.lagradost.cloudstream3.mapper

/**
 * Shared typed metadata for a [MainAPI] provider crossing the process boundary between [ExtensionWorker] and [RemoteMainAPI].
 * Both sides serialize and deserialize through this descriptor instead of hand-crafted JSON fields.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ProviderDescriptor(
    val name: String = "NONE",
    val mainUrl: String = "NONE",
    val lang: String = "en",
    val types: List<String> = emptyList(),
    val hasMainPage: Boolean = false,
    val hasQuickSearch: Boolean = false,
    val usesWebView: Boolean = false,
    val instantLinkLoading: Boolean = false,
    val hasChromecastSupport: Boolean = true,
    val hasDownloadSupport: Boolean = true,
    val vpn: String = VPNStatus.None.name,
    val providerType: String = ProviderType.DirectProvider.name,
    val syncNames: List<String> = emptyList(),
    val mainPage: List<MainPageDescriptor> = emptyList(),
    val hasInterceptor: Boolean = false,
    val className: String? = null,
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
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MainPageDescriptor(
        val name: String = "",
        val data: String = "",
        val horizontal: Boolean = false,
    )

    fun toJson(): JsonNode = mapper.valueToTree(this)

    companion object {
        fun from(api: MainAPI, hasInterceptor: Boolean, hasVerifier: Boolean): ProviderDescriptor = ProviderDescriptor(
            name = api.name,
            mainUrl = api.mainUrl,
            lang = api.lang,
            types = api.supportedTypes.map { it.name },
            hasMainPage = api.hasMainPage,
            hasQuickSearch = api.hasQuickSearch,
            usesWebView = api.usesWebView,
            instantLinkLoading = api.instantLinkLoading,
            hasChromecastSupport = api.hasChromecastSupport,
            hasDownloadSupport = api.hasDownloadSupport,
            vpn = api.vpnStatus.name,
            providerType = api.providerType.name,
            syncNames = api.supportedSyncNames.map { it.name },
            mainPage = api.mainPage.map { MainPageDescriptor(it.name, it.data, it.horizontalImages) },
            hasInterceptor = hasInterceptor,
            className = api::class.simpleName,
            sequentialMainPage = api.sequentialMainPage,
            sequentialMainPageDelay = api.sequentialMainPageDelay,
            sequentialMainPageScrollDelay = api.sequentialMainPageScrollDelay,
            loadLinksTimeoutMs = api.loadLinksTimeoutMs,
            getMainPageTimeoutMs = api.getMainPageTimeoutMs,
            searchTimeoutMs = api.searchTimeoutMs,
            quickSearchTimeoutMs = api.quickSearchTimeoutMs,
            loadTimeoutMs = api.loadTimeoutMs,
            hasVerifier = hasVerifier,
            canBeOverridden = api.canBeOverridden,
        )

        fun fromJson(node: JsonNode): ProviderDescriptor = mapper.treeToValue(node, ProviderDescriptor::class.java)
    }
}
