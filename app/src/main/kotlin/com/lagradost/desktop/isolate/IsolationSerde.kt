package com.lagradost.desktop.isolate

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.DeserializationContext
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.MapperFeature
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.deser.std.StdDeserializer
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.ser.std.StdSerializer
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.LiveSearchResponse
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TorrentLoadResponse
import com.lagradost.cloudstream3.TorrentSearchResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mapper
import java.lang.reflect.Modifier
import kotlin.uuid.Uuid

/**
 * What crosses the pipe between the app and the sandbox: results of an extension (a search result, the page of a title, a link) as JSON with the name of
 * the library class that describes them. An extension may define a class of its own (a subclass of a library class, or one that implements the library's
 * interface): the name sent is that of the nearest class of the library, and the extension's extra fields are dropped on the way.
 *
 * The sandbox is untrusted, so the app never builds a class from a name it did not expect: [read] accepts only a class of the library's own package that is
 * a kind of what was asked for.
 */
object IsolationSerde {
    private const val LIBRARY = "com.lagradost.cloudstream3."

    private val uuidModule = SimpleModule("IsolationUuid").apply {
        addSerializer(Uuid::class.java, object : StdSerializer<Uuid>(Uuid::class.java) {
            override fun serialize(value: Uuid, gen: JsonGenerator, provider: SerializerProvider) {
                gen.writeString(value.toString())
            }
        })
        addDeserializer(Uuid::class.java, object : StdDeserializer<Uuid>(Uuid::class.java) {
            override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Uuid {
                if (p.currentToken() != JsonToken.VALUE_STRING) {
                    return ctxt.handleUnexpectedToken(Uuid::class.java, p) as Uuid
                }
                val text = p.text
                return try {
                    Uuid.parse(text)
                } catch (e: IllegalArgumentException) {
                    ctxt.handleWeirdStringValue(Uuid::class.java, text, e.message ?: "invalid UUID") as Uuid
                }
            }
        })
    }

    private val writeMapper = mapper.rebuild().addModule(uuidModule).build()

    /**
     * For reading: a getter that returns a map is not filled in. A series page has `getLatestEpisodes()`, which is written as a property and answers with an immutable
     * one-entry map; Jackson would call the getter and put the written entry into that map, which fails when the entry is empty (a series whose episodes have no
     * season or number, as the Netflix source of CNC Verse lists them: "unable to load details"). Such a property has nothing to be read back into: it is computed.
     */
    private val readMapper = mapper.rebuild().addModule(uuidModule).configure(MapperFeature.USE_GETTERS_AS_SETTERS, false).build()

    private fun concreteSearchDto(value: SearchResponse): Class<out SearchResponse> = when (value.type) {
        TvType.Anime, TvType.AnimeMovie, TvType.OVA -> AnimeSearchResponse::class.java
        TvType.Torrent -> TorrentSearchResponse::class.java
        TvType.Live -> LiveSearchResponse::class.java
        TvType.TvSeries, TvType.Cartoon, TvType.AsianDrama -> TvSeriesSearchResponse::class.java
        else -> MovieSearchResponse::class.java
    }

    private fun concreteLoadDto(value: LoadResponse, tree: ObjectNode? = null): Class<out LoadResponse> = when (value.type) {
        TvType.Torrent -> TorrentLoadResponse::class.java
        TvType.Live -> LiveStreamLoadResponse::class.java
        TvType.Anime, TvType.OVA -> if (tree?.get("episodes")?.isArray == true) TvSeriesLoadResponse::class.java else AnimeLoadResponse::class.java
        TvType.TvSeries, TvType.Cartoon, TvType.AsianDrama -> TvSeriesLoadResponse::class.java
        else -> MovieLoadResponse::class.java
    }

    private fun nearestLibraryClass(value: Any): Class<*>? {
        var c: Class<*>? = value.javaClass
        while (c != null && c != Any::class.java) {
            if (c.name.startsWith(LIBRARY) && !c.isInterface && !Modifier.isAbstract(c.modifiers)) return c
            c = c.superclass
        }
        return null
    }

    /** The library class that stands for [value]: its own class, or the closest concrete library class above it, or a concrete library DTO for a plain interface implementation */
    fun libraryName(value: Any, fallback: Class<*>): String {
        nearestLibraryClass(value)?.let { return it.name }
        return when (value) {
            is SearchResponse -> concreteSearchDto(value).name
            is LoadResponse -> concreteLoadDto(value).name
            else -> fallback.name
        }
    }

    fun write(value: Any, fallback: Class<*>): JsonNode {
        val tree = writeMapper.valueToTree<JsonNode>(value)
        // the page of a title lists related titles as SearchResponse (an interface): each is written with the name of its class, as a result of a search is
        if (value is LoadResponse && tree is ObjectNode) {
            value.recommendations?.let { list -> tree.set<JsonNode>("recommendations", writeMapper.createArrayNode().also { a -> list.forEach { a.add(write(it, SearchResponse::class.java)) } }) }
        }
        val cls = nearestLibraryClass(value)?.name ?: when (value) {
            is SearchResponse -> concreteSearchDto(value).name
            is LoadResponse -> {
                val target = concreteLoadDto(value, tree as? ObjectNode)
                if (tree is ObjectNode) {
                    when (target) {
                        MovieLoadResponse::class.java, LiveStreamLoadResponse::class.java -> {
                            if (!tree.hasNonNull("dataUrl")) tree.put("dataUrl", value.url)
                        }
                        TvSeriesLoadResponse::class.java -> {
                            if (!tree.hasNonNull("episodes")) tree.set<JsonNode>("episodes", writeMapper.createArrayNode())
                        }
                    }
                }
                target.name
            }
            else -> fallback.name
        }
        return writeMapper.createObjectNode().put("cls", cls).also { it.set<JsonNode>("json", tree) }
    }

    /** The object that [write] made, as a [expected] (null when the class name is not an acceptable one) */
    fun <T : Any> read(node: JsonNode, expected: Class<T>): T? {
        val name = node.get("cls")?.asText() ?: return null
        val json = node.get("json") ?: return null
        if (!name.startsWith(LIBRARY)) return null
        val clazz = runCatching { Class.forName(name, false, IsolationSerde::class.java.classLoader) }.getOrNull() ?: return null
        if (clazz.isInterface || Modifier.isAbstract(clazz.modifiers)) return null
        if (!expected.isAssignableFrom(clazz)) return null
        // the related titles of a page are read one by one (see [write])
        var related: List<SearchResponse>? = null
        var tree = json
        if (LoadResponse::class.java.isAssignableFrom(clazz) && json is ObjectNode && json.get("recommendations")?.isArray == true) {
            related = json.get("recommendations").mapNotNull { read(it, SearchResponse::class.java) }
            tree = json.deepCopy<ObjectNode>().also { it.remove("recommendations") }
        }
        @Suppress("UNCHECKED_CAST")
        return runCatching { readMapper.treeToValue(tree, clazz).also { if (related != null && it is LoadResponse) it.recommendations = related } as T }.onFailure { android.util.Log.w("IsolationSerde", "a ${clazz.simpleName} from the sandbox could not be read: ${it.message?.take(400)}") }.getOrNull()
    }

    /** [expected] read from a node that was made by `mapper.valueToTree` of exactly that class (links, subtitles) */
    fun <T : Any> plain(node: JsonNode, expected: Class<T>): T? = runCatching { mapper.treeToValue(node, expected) }.getOrNull()
}
