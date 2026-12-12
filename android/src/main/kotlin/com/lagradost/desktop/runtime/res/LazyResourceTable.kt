package com.lagradost.desktop.runtime.res

import android.content.res.Configuration
import java.io.InputStream

/**
 * Lazy [ResourceTable] delegate backed by a background supplier/future so binding
 * [com.lagradost.desktop.runtime.ContextImpl.appResourceTable] during pre-window bootstrap never
 * blocks the caller thread until a resource is actually queried.
 */
class LazyResourceTable(
    private val packageName: String = "com.lagradost.cloudstream3",
    private val supplier: () -> ResourceTable,
) : ResourceTable {
    private val lock = Any()

    @Volatile
    private var resolved: ResourceTable? = null

    private fun delegate(): ResourceTable {
        resolved?.let { return it }
        return synchronized(lock) {
            resolved ?: supplier().also { resolved = it }
        }
    }

    override fun unwrap(): ResourceTable = delegate().unwrap()

    override fun get(id: Int, config: Configuration): ResValue? = delegate().get(id, config)

    override fun getIdentifier(type: String, name: String): Int = delegate().getIdentifier(type, name)

    override fun getResourceName(id: Int): String? = delegate().getResourceName(id)

    override fun getPackageName(): String = packageName

    override fun openFile(path: String): InputStream = delegate().openFile(path)

    override fun isBinaryXml(path: String): Boolean = delegate().isBinaryXml(path)

    override fun getStyle(styleId: Int, config: Configuration): Map<Int, ResValue> = delegate().getStyle(styleId, config)

    override fun openAsset(name: String): InputStream = delegate().openAsset(name)

    override fun listAssets(path: String): Array<String> = delegate().listAssets(path)
}
