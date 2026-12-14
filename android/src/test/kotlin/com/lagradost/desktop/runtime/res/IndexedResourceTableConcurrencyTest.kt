package com.lagradost.desktop.runtime.res

import android.content.res.Configuration
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class IndexedResourceTableConcurrencyTest {

    private class SlowTestResourceLoader(
        private val files: Map<String, String>,
        private val parseDelayMs: Long = 20L,
    ) : ClassLoader(null) {
        override fun getResourceAsStream(name: String): InputStream? {
            val content = files[name] ?: return null
            if (name.endsWith(".xml") && parseDelayMs > 0) {
                Thread.sleep(parseDelayMs)
            }
            return ByteArrayInputStream(content.toByteArray(Charsets.UTF_8))
        }
    }

    private fun testResources(): Map<String, String> = mapOf(
        "android-res/index.txt" to """
            #values values strings.xml colors.xml
            #values values-fr strings.xml
            #values values-night colors.xml
            7f010001 string app_title
            7f010002 string greeting
            7f020001 color accent
        """.trimIndent(),
        "android-res/values/strings.xml" to """
            <resources>
                <string name="app_title">CloudStream</string>
                <string name="greeting">Hello</string>
            </resources>
        """.trimIndent(),
        "android-res/values/colors.xml" to """
            <resources>
                <color name="accent">#FF112233</color>
            </resources>
        """.trimIndent(),
        "android-res/values-fr/strings.xml" to """
            <resources>
                <string name="greeting">Bonjour</string>
            </resources>
        """.trimIndent(),
        "android-res/values-night/colors.xml" to """
            <resources>
                <color name="accent">#FF445566</color>
            </resources>
        """.trimIndent(),
    )

    @Test
    fun resizeSharesValuesWithinBreakpointsAndRefreshesStylesAndTextOnHeightChange() {
        val files = testResources().toMutableMap()
        files["android-res/index.txt"] = files.getValue("android-res/index.txt") + "\n" + """
            #values values-h600dp tall.xml
            7f030001 attr padding
            7f040001 style Card
        """.trimIndent()
        files["android-res/values-h600dp/tall.xml"] = """
            <resources>
                <string name="greeting">Tall</string>
                <style name="Card"><item name="padding">12</item></style>
            </resources>
        """.trimIndent()
        val table = IndexedResourceTable(SlowTestResourceLoader(files, 0))
        val config = Configuration().apply {
            locale = Locale.ENGLISH
            screenHeightDp = 599
            screenWidthDp = 900
        }
        val short = assertNotNull(table.get(0x7f010002, config))
        assertEquals("Hello", short.value)
        assertTrue(table.getStyle(0x7f040001, config).isEmpty())
        config.screenHeightDp = 600
        val tall = assertNotNull(table.get(0x7f010002, config))
        assertEquals("Tall", tall.value)
        val style = table.getStyle(0x7f040001, config)
        assertTrue(0x7f030001 in style)
        for (size in 601..1200) {
            config.screenWidthDp = size + 300
            config.screenHeightDp = size
            assertSame(tall, table.get(0x7f010002, config))
            assertSame(style, table.getStyle(0x7f040001, config))
        }
        config.screenHeightDp = 599
        assertSame(short, table.get(0x7f010002, config))
        assertTrue(table.getStyle(0x7f040001, config).isEmpty())
    }

    @Test
    fun concurrentWarmAndGetParsesEachXmlFolderExactlyOnce() {
        val loader = SlowTestResourceLoader(testResources(), parseDelayMs = 25L)
        val table = IndexedResourceTable(loader)

        val frConfig = Configuration().apply {
            locale = Locale.FRENCH
            uiMode = Configuration.UI_MODE_NIGHT_YES
        }
        val enConfig = Configuration().apply {
            locale = Locale.ENGLISH
            uiMode = Configuration.UI_MODE_NIGHT_NO
        }

        val threadCount = 16
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val futures = (0 until threadCount).map { idx ->
                pool.submit(Callable {
                    startGate.await(5, TimeUnit.SECONDS)
                    if (idx % 2 == 0) {
                        table.warm(frConfig)
                        val greeting = table.get(0x7f010002, frConfig)?.value as? String
                        val title = table.get(0x7f010001, frConfig)?.value as? String
                        val color = table.get(0x7f020001, frConfig)?.value as? Int
                        assertEquals("Bonjour", greeting)
                        assertEquals("CloudStream", title)
                        assertEquals(0xFF445566.toInt(), color)
                    } else {
                        table.warm(enConfig)
                        val greeting = table.get(0x7f010002, enConfig)?.value as? String
                        val title = table.get(0x7f010001, enConfig)?.value as? String
                        val color = table.get(0x7f020001, enConfig)?.value as? Int
                        assertEquals("Hello", greeting)
                        assertEquals("CloudStream", title)
                        assertEquals(0xFF112233.toInt(), color)
                    }
                    true
                })
            }

            startGate.countDown()
            for (f in futures) {
                assertTrue(f.get(15, TimeUnit.SECONDS))
            }

            assertEquals(1, table.folderParseCountsForTest["values"]?.get(), "values folder must be parsed exactly once")
            assertEquals(1, table.folderParseCountsForTest["values-fr"]?.get(), "values-fr folder must be parsed exactly once")
            assertEquals(1, table.folderParseCountsForTest["values-night"]?.get(), "values-night folder must be parsed exactly once")
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun lazyResourceTableDefersSupplierUntilFirstLookupAndUnwrapsToIndexedTable() {
        val supplierCalls = AtomicInteger(0)
        val loader = SlowTestResourceLoader(testResources(), parseDelayMs = 0L)
        val lazyTable = LazyResourceTable("com.lagradost.cloudstream3") {
            supplierCalls.incrementAndGet()
            IndexedResourceTable(loader)
        }

        // Construction and getPackageName() must not trigger index loading
        assertEquals(0, supplierCalls.get())
        assertEquals("com.lagradost.cloudstream3", lazyTable.getPackageName())
        assertEquals(0, supplierCalls.get())

        val config = Configuration().apply { locale = Locale.ENGLISH }
        val pool = Executors.newFixedThreadPool(8)
        val startGate = CountDownLatch(1)
        try {
            val futures = (0 until 8).map {
                pool.submit(Callable {
                    startGate.await(5, TimeUnit.SECONDS)
                    assertEquals("CloudStream", lazyTable.get(0x7f010001, config)?.value)
                    lazyTable.unwrap()
                })
            }
            startGate.countDown()
            val unwrapped = futures.map { it.get(10, TimeUnit.SECONDS) }
            assertEquals(1, supplierCalls.get(), "LazyResourceTable must invoke supplier only once")
            val first = unwrapped.first() as? IndexedResourceTable
            assertNotNull(first)
            for (u in unwrapped) {
                assertSame(first, u)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun binaryTableLoadsValueAndStyleChunksIndependentlyAndOnceUnderConcurrency() {
        fun writeStr(dos: DataOutputStream, s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            dos.writeInt(b.size)
            dos.write(b)
        }

        val typeString = 0x11
        val typeAttr = 0x03
        val typeStyle = 0x12
        val idGreeting = (0x7f shl 24) or (typeString shl 16) or 0
        val idAttrPad = (0x7f shl 24) or (typeAttr shl 16) or 0
        val idStyleBase = (0x7f shl 24) or (typeStyle shl 16) or 0
        val idStyleChild = (0x7f shl 24) or (typeStyle shl 16) or 1

        fun writeNamesBlock(dos: DataOutputStream, vararg items: String) {
            val buf = ByteArrayOutputStream()
            DataOutputStream(buf).use { for (s in items) writeStr(it, s) }
            val b = buf.toByteArray()
            dos.writeInt(b.size)
            dos.write(b)
        }

        val indexBytes = ByteArrayOutputStream().also { baos ->
            DataOutputStream(baos).use { dos ->
                dos.writeInt(IndexedResourceTable.MAGIC_INDEX)
                dos.writeShort(IndexedResourceTable.FORMAT_VERSION)
                dos.writeInt(0) // fwAttrs
                dos.writeShort(3) // types
                // attr
                dos.writeByte(typeAttr); writeStr(dos, "attr"); dos.writeInt(1); dos.writeByte(0); writeNamesBlock(dos, "padding")
                // string
                dos.writeByte(typeString); writeStr(dos, "string"); dos.writeInt(1); dos.writeByte(0); writeNamesBlock(dos, "greeting")
                // style (sorted)
                dos.writeByte(typeStyle); writeStr(dos, "style"); dos.writeInt(2); dos.writeByte(0); writeNamesBlock(dos, "Base", "Child")
                // folders: values (values + styles), values-fr (values only)
                val strMask = 1 shl typeString
                dos.writeInt(2)
                writeStr(dos, "values"); dos.writeByte(IndexedResourceTable.FOLDER_HAS_VALUES or IndexedResourceTable.FOLDER_HAS_STYLES); dos.writeInt(strMask)
                writeStr(dos, ""); writeStr(dos, ""); dos.writeByte(-1); dos.writeShort(0); dos.writeByte(0); dos.writeShort(0); dos.writeShort(0); dos.writeShort(0)
                writeStr(dos, "values-fr"); dos.writeByte(IndexedResourceTable.FOLDER_HAS_VALUES); dos.writeInt(strMask)
                writeStr(dos, "fr"); writeStr(dos, ""); dos.writeByte(-1); dos.writeShort(0); dos.writeByte(0); dos.writeShort(0); dos.writeShort(0); dos.writeShort(0)
            }
        }.toByteArray()

        val valuesDefaultBytes = ByteArrayOutputStream().also { baos ->
            DataOutputStream(baos).use { dos ->
                dos.writeInt(IndexedResourceTable.MAGIC_VALUES)
                dos.writeShort(IndexedResourceTable.FORMAT_VERSION)
                dos.writeInt(1)
                dos.writeInt(idGreeting)
                dos.writeInt(4 + 2 + 4 + 8) // offset of first entry payload
                dos.writeByte(IndexedResourceTable.TAG_STRING); writeStr(dos, "Hello")
            }
        }.toByteArray()

        val valuesFrBytes = ByteArrayOutputStream().also { baos ->
            DataOutputStream(baos).use { dos ->
                dos.writeInt(IndexedResourceTable.MAGIC_VALUES)
                dos.writeShort(IndexedResourceTable.FORMAT_VERSION)
                dos.writeInt(1)
                dos.writeInt(idGreeting)
                dos.writeInt(4 + 2 + 4 + 8) // offset of first entry payload
                dos.writeByte(IndexedResourceTable.TAG_STRING); writeStr(dos, "Bonjour")
            }
        }.toByteArray()

        val stylesDefaultBytes = ByteArrayOutputStream().also { baos ->
            DataOutputStream(baos).use { dos ->
                dos.writeInt(IndexedResourceTable.MAGIC_STYLES)
                dos.writeShort(IndexedResourceTable.FORMAT_VERSION)
                dos.writeInt(2)
                // Base: padding = 8
                dos.writeInt(idStyleBase); dos.writeInt(0); dos.writeShort(1)
                dos.writeByte(IndexedResourceTable.ATTR_KIND_APP); dos.writeInt(idAttrPad)
                dos.writeByte(IndexedResourceTable.TAG_INTEGER); dos.writeInt(8)
                // Child(parent=Base): padding = 16
                dos.writeInt(idStyleChild); dos.writeInt(idStyleBase); dos.writeShort(1)
                dos.writeByte(IndexedResourceTable.ATTR_KIND_APP); dos.writeInt(idAttrPad)
                dos.writeByte(IndexedResourceTable.TAG_INTEGER); dos.writeInt(16)
            }
        }.toByteArray()

        val attrFormatsBytes = ByteArrayOutputStream().also { baos ->
            DataOutputStream(baos).use { dos ->
                dos.writeInt(IndexedResourceTable.MAGIC_ATTRS)
                dos.writeShort(IndexedResourceTable.FORMAT_VERSION)
                dos.writeInt(1)
                writeStr(dos, "mode"); dos.writeShort(2)
                writeStr(dos, "compact"); dos.writeInt(1)
                writeStr(dos, "full"); dos.writeInt(2)
            }
        }.toByteArray()

        val binFiles = mapOf(
            "android-res/index.bin" to indexBytes,
            "android-res/values/values.bin" to valuesDefaultBytes,
            "android-res/values-fr/values.bin" to valuesFrBytes,
            "android-res/values/styles.bin" to stylesDefaultBytes,
            "android-res/attr-formats.bin" to attrFormatsBytes,
        )
        val loader = object : ClassLoader(null) {
            override fun getResourceAsStream(name: String): InputStream? {
                val bytes = binFiles[name] ?: return null
                if (name.endsWith("values.bin") || name.endsWith("styles.bin")) Thread.sleep(20L)
                return ByteArrayInputStream(bytes)
            }
        }

        val table = IndexedResourceTable(loader)
        assertTrue(table.isBinaryMode)
        assertEquals(mapOf("compact" to 1, "full" to 2), table.attrValues("mode"))

        val frConfig = Configuration().apply { locale = Locale.FRENCH }
        val enConfig = Configuration().apply { locale = Locale.ENGLISH }

        val threadCount = 16
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            // Phase 1: concurrent warm + get must load value chunks once and ZERO style chunks
            val gate1 = CountDownLatch(1)
            val valueFutures = (0 until threadCount).map { idx ->
                pool.submit(Callable {
                    gate1.await(5, TimeUnit.SECONDS)
                    if (idx % 2 == 0) {
                        table.warm(frConfig)
                        assertEquals("Bonjour", table.get(idGreeting, frConfig)?.value)
                    } else {
                        table.warm(enConfig)
                        assertEquals("Hello", table.get(idGreeting, enConfig)?.value)
                    }
                    true
                })
            }
            gate1.countDown()
            for (f in valueFutures) assertTrue(f.get(15, TimeUnit.SECONDS))

            assertEquals(1, table.valueChunkLoadCounts()["values"])
            assertEquals(1, table.valueChunkLoadCounts()["values-fr"])
            assertTrue(table.styleChunkLoadCounts().isEmpty(), "Value lookups and warm() must never load style chunks")

            // Phase 2: concurrent getStyle loads styles.bin exactly once
            val gate2 = CountDownLatch(1)
            val styleFutures = (0 until threadCount).map {
                pool.submit(Callable {
                    gate2.await(5, TimeUnit.SECONDS)
                    assertEquals(8, table.getStyle(idStyleBase, enConfig)[idAttrPad]?.value)
                    assertEquals(16, table.getStyle(idStyleChild, frConfig)[idAttrPad]?.value)
                    true
                })
            }
            gate2.countDown()
            for (f in styleFutures) assertTrue(f.get(15, TimeUnit.SECONDS))

            assertEquals(1, table.styleChunkLoadCounts()["values"])
            assertFalse(table.styleChunkLoadCounts().containsKey("values-fr"))
        } finally {
            pool.shutdownNow()
        }
    }
}
