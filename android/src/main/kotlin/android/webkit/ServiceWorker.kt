package android.webkit

/** Minimal Android API 24+ ServiceWorker stubs for extensions that register a [ServiceWorkerClient]. */
open class ServiceWorkerClient {
    open fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? = null
}

abstract class ServiceWorkerWebSettings {
    abstract fun setCacheMode(mode: Int)
    abstract fun getCacheMode(): Int
    abstract fun setAllowContentAccess(allow: Boolean)
    abstract fun getAllowContentAccess(): Boolean
    abstract fun setAllowFileAccess(allow: Boolean)
    abstract fun getAllowFileAccess(): Boolean
    abstract fun setBlockNetworkLoads(flag: Boolean)
    abstract fun getBlockNetworkLoads(): Boolean
}

abstract class ServiceWorkerController {
    abstract fun getServiceWorkerWebSettings(): ServiceWorkerWebSettings
    abstract fun setServiceWorkerClient(client: ServiceWorkerClient?)

    companion object {
        private val defaultSettings = object : ServiceWorkerWebSettings() {
            private var cacheMode = WebSettings.LOAD_DEFAULT
            private var allowContent = true
            private var allowFile = true
            private var blockNetwork = false
            override fun setCacheMode(mode: Int) { cacheMode = mode }
            override fun getCacheMode(): Int = cacheMode
            override fun setAllowContentAccess(allow: Boolean) { allowContent = allow }
            override fun getAllowContentAccess(): Boolean = allowContent
            override fun setAllowFileAccess(allow: Boolean) { allowFile = allow }
            override fun getAllowFileAccess(): Boolean = allowFile
            override fun setBlockNetworkLoads(flag: Boolean) { blockNetwork = flag }
            override fun getBlockNetworkLoads(): Boolean = blockNetwork
        }

        @Volatile
        private var registeredClient: ServiceWorkerClient? = null

        private val instance = object : ServiceWorkerController() {
            override fun getServiceWorkerWebSettings(): ServiceWorkerWebSettings = defaultSettings
            override fun setServiceWorkerClient(client: ServiceWorkerClient?) {
                registeredClient = client
                WebView.forEachLive { it.engine.clientChanged() }
            }
        }

        internal fun currentClient(): ServiceWorkerClient? = registeredClient

        @JvmStatic
        fun getInstance(): ServiceWorkerController = instance
    }
}
