package org.cef.network

internal class FakeCefRequest(
    private var url: String? = "https://example.test/",
    private var method: String? = "GET",
    private var referrerUrl: String? = null,
    private val headers: MutableMap<String, String> = LinkedHashMap(),
    private var resourceType: ResourceType? = ResourceType.RT_MAIN_FRAME,
    private var postDataValue: CefPostData? = null,
) : CefRequest() {
    override fun dispose() {}
    override fun getIdentifier(): Long = 1L
    override fun isReadOnly(): Boolean = false
    override fun getURL(): String? = url
    override fun setURL(url: String?) { this.url = url }
    override fun getMethod(): String? = method
    override fun setMethod(method: String?) { this.method = method }
    override fun setReferrer(url: String?, policy: ReferrerPolicy?) { this.referrerUrl = url }
    override fun getReferrerURL(): String? = referrerUrl
    override fun getReferrerPolicy(): ReferrerPolicy = ReferrerPolicy.REFERRER_POLICY_DEFAULT
    override fun getPostData(): CefPostData? = postDataValue
    override fun setPostData(postData: CefPostData?) { this.postDataValue = postData }
    override fun getHeaderByName(name: String?): String? = headers[name]
    override fun setHeaderByName(name: String?, value: String?, overwrite: Boolean) {
        if (name != null && value != null && (overwrite || !headers.containsKey(name))) {
            headers[name] = value
        }
    }
    override fun getHeaderMap(headerMap: MutableMap<String, String>) {
        headerMap.putAll(headers)
    }
    override fun setHeaderMap(headerMap: MutableMap<String, String>?) {
        headers.clear()
        if (headerMap != null) headers.putAll(headerMap)
    }
    override fun set(url: String?, method: String?, postData: CefPostData?, headerMap: MutableMap<String, String>?) {
        this.url = url
        this.method = method
        setHeaderMap(headerMap)
    }
    override fun getFlags(): Int = 0
    override fun setFlags(flags: Int) {}
    override fun getFirstPartyForCookies(): String? = null
    override fun setFirstPartyForCookies(url: String?) {}
    override fun getResourceType(): ResourceType? = resourceType
    override fun getTransitionType(): TransitionType = TransitionType.TT_LINK
}
