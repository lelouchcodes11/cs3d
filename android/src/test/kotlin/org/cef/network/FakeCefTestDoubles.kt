package org.cef.network

import org.cef.handler.CefLoadHandler
import java.util.Vector

internal class MutableFakeCefPostDataElement : CefPostDataElement() {
    private var data: ByteArray = ByteArray(0)
    override fun dispose() {}
    override fun isReadOnly(): Boolean = false
    override fun setToEmpty() { data = ByteArray(0) }
    override fun setToFile(fileName: String?) {}
    override fun setToBytes(size: Int, bytes: ByteArray) {
        data = bytes.copyOf(size)
    }
    override fun getType(): Type = Type.PDE_TYPE_BYTES
    override fun getFile(): String = ""
    override fun getBytesCount(): Int = data.size
    override fun getBytes(size: Int, bytes: ByteArray): Int {
        val n = minOf(size, data.size, bytes.size)
        System.arraycopy(data, 0, bytes, 0, n)
        return n
    }
}

internal class MutableFakeCefPostData : CefPostData() {
    val list = mutableListOf<CefPostDataElement>()
    override fun dispose() {}
    override fun isReadOnly(): Boolean = false
    override fun getElementCount(): Int = list.size
    override fun getElements(elements: Vector<CefPostDataElement>) {
        elements.addAll(list)
    }
    override fun removeElement(element: CefPostDataElement?): Boolean = list.remove(element)
    override fun addElement(element: CefPostDataElement?): Boolean {
        if (element == null) return false
        return list.add(element)
    }
    override fun removeElements() { list.clear() }
}

internal class FakeCefResponse : CefResponse() {
    var statusCode: Int = 0
    var reasonText: String? = null
    var mime: String? = null
    val headersMap: MutableMap<String, String> = LinkedHashMap()
    val setHeaderByNameCalls: MutableList<Triple<String, String, Boolean>> = mutableListOf()

    override fun dispose() {}
    override fun isReadOnly(): Boolean = false
    override fun getError(): CefLoadHandler.ErrorCode? = null
    override fun setError(error: CefLoadHandler.ErrorCode?) {}
    override fun getStatus(): Int = statusCode
    override fun setStatus(status: Int) { statusCode = status }
    override fun getStatusText(): String? = reasonText
    override fun setStatusText(statusText: String?) { reasonText = statusText }
    override fun getMimeType(): String? = mime
    override fun setMimeType(mimeType: String?) { mime = mimeType }
    override fun getHeaderByName(name: String?): String? = headersMap[name]
    override fun setHeaderByName(name: String?, value: String?, overwrite: Boolean) {
        if (name != null && value != null) {
            setHeaderByNameCalls.add(Triple(name, value, overwrite))
            headersMap[name] = value
        }
    }
    override fun getHeaderMap(headerMap: MutableMap<String, String>?) {
        headerMap?.putAll(this.headersMap)
    }
    override fun setHeaderMap(headerMap: MutableMap<String, String>?) {
        this.headersMap.clear()
        if (headerMap != null) this.headersMap.putAll(headerMap)
    }
}
