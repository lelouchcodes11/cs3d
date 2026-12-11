package org.cef.network

import java.util.Vector

internal class FakeCefPostData(jsonBody: String) : CefPostData() {
    private val bytes = jsonBody.toByteArray(Charsets.UTF_8)
    private val element = object : CefPostDataElement() {
        override fun dispose() {}
        override fun isReadOnly(): Boolean = true
        override fun setToEmpty() {}
        override fun setToFile(fileName: String?) {}
        override fun setToBytes(size: Int, bytes: ByteArray?) {}
        override fun getType(): Type = Type.PDE_TYPE_BYTES
        override fun getFile(): String = ""
        override fun getBytesCount(): Int = bytes.size
        override fun getBytes(size: Int, dest: ByteArray): Int {
            val n = minOf(size, bytes.size)
            System.arraycopy(bytes, 0, dest, 0, n)
            return n
        }
    }

    override fun dispose() {}
    override fun isReadOnly(): Boolean = true
    override fun getElementCount(): Int = 1
    override fun getElements(elements: Vector<CefPostDataElement>) {
        elements.add(element)
    }
    override fun removeElement(element: CefPostDataElement?): Boolean = false
    override fun addElement(element: CefPostDataElement?): Boolean = false
    override fun removeElements() {}
}
