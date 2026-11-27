package com.github.primegraph.core.runtime

import kotlinx.serialization.Contextual
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.modules.SerializersModule
import java.math.BigDecimal
import java.math.BigInteger
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * A DSL `any` field is a generated `@Contextual kotlin.Any?`, and a free-form
 * object a `Map<String, @Contextual kotlin.Any?>`; both resolve against the
 * shared module, which therefore has to bind `Any`.
 */
class AnySerializerTest {

    @Serializable
    data class Holder(@Contextual val value: Any?)

    @Serializable
    data class Required(@Contextual val value: Any)

    @Serializable
    data class FreeForm(val attributes: Map<String, @Contextual Any?>)

    @Serializable
    data class Listed(val items: List<@Contextual Any?>)

    @Serializable
    data class Event(val code: String, @Contextual val payload: Any?)

    @Serializable
    data class Nested(val name: String, val count: Int)

    private fun treeOf(value: Any?): JsonObject = ktJson.encodeToJsonElement(Holder(value)).jsonObject

    private fun decoded(json: String): Any? = ktJson.decodeFromString<Holder>(json).value

    @Test
    fun `encodes every value kind the way jsonElementOfAny renders it`() {
        val at = OffsetDateTime.of(2026, 1, 2, 3, 4, 5, 0, ZoneOffset.UTC)
        val id = UUID.fromString("f81d4fae-7dec-11d0-a765-00a0c91e6bf6")
        val values = listOf<Any?>(
            "text",
            true,
            7,
            9_000_000_000L,
            1.5,
            BigDecimal("0.10"),
            at,
            byteArrayOf(1, 2, 3),
            listOf(1, null, "x"),
            mapOf("a" to 1, "b" to null),
            Nested("n", 2),
            id,
        )
        for (value in values) {
            assertEquals(jsonElementOfAny(value), treeOf(value).getValue("value"), "value $value")
        }
    }

    @Test
    fun `encodes through the string path the same as through the tree`() {
        val value = mapOf("a" to listOf(1, 2.5, "x"), "b" to null)

        assertEquals(
            ktJson.encodeToJsonElement(Holder(value)).toString(),
            ktJson.encodeToString(Holder(value)),
        )
    }

    @Test
    fun `decodes each JSON kind into the value json unmarshal yields`() {
        assertEquals("text", decoded("""{"value":"text"}"""))
        assertEquals(true, decoded("""{"value":true}"""))
        assertEquals(false, decoded("""{"value":false}"""))
        assertEquals(7, decoded("""{"value":7}"""))
        assertEquals(9_000_000_000L, decoded("""{"value":9000000000}"""))
        assertEquals(
            BigInteger("123456789012345678901234567890"),
            decoded("""{"value":123456789012345678901234567890}"""),
        )
        assertEquals(1.5, decoded("""{"value":1.5}"""))
        assertEquals(100.0, decoded("""{"value":1e2}"""))
        assertEquals(listOf(1, null, "x"), decoded("""{"value":[1,null,"x"]}"""))
        assertEquals(mapOf("a" to 1, "b" to null), decoded("""{"value":{"a":1,"b":null}}"""))
    }

    @Test
    fun `decodes from a JSON tree the same as from text`() {
        val tree = JsonObject(
            mapOf("value" to JsonObject(mapOf("a" to JsonArray(listOf(JsonPrimitive(1), JsonNull))))),
        )

        assertEquals(mapOf("a" to listOf(1, null)), ktJson.decodeFromJsonElement<Holder>(tree).value)
    }

    @Test
    fun `keeps a null field null both ways`() {
        assertEquals("""{"value":null}""", ktJson.encodeToString(Holder(null)))
        assertNull(decoded("""{"value":null}"""))
    }

    @Test
    fun `round trips nested maps and lists`() {
        val value = mapOf(
            "list" to listOf(mapOf("deep" to listOf(1, 2)), "s", null),
            "map" to mapOf("flag" to true, "n" to 2.5),
        )

        assertEquals(value, ktJson.decodeFromString<Holder>(ktJson.encodeToString(Holder(value))).value)
    }

    @Test
    fun `round trips the free-form object shape`() {
        val model = FreeForm(mapOf("a" to 1, "b" to "x", "c" to null, "d" to listOf(true)))

        val text = ktJson.encodeToString(model)

        assertEquals("""{"attributes":{"a":1,"b":"x","c":null,"d":[true]}}""", text)
        assertEquals(model, ktJson.decodeFromString<FreeForm>(text))
    }

    @Test
    fun `round trips a list of untyped values`() {
        val model = Listed(listOf(1, "x", null, mapOf("k" to false)))

        assertEquals(model, ktJson.decodeFromString<Listed>(ktJson.encodeToString(model)))
    }

    @Test
    fun `round trips an event-like model with an untyped payload`() {
        val event = Event("not-found", mapOf("sku" to "A-1", "attempts" to 3))

        val text = ktJson.encodeToString(event)

        assertEquals("""{"code":"not-found","payload":{"sku":"A-1","attempts":3}}""", text)
        assertEquals(event, ktJson.decodeFromString<Event>(text))
        assertEquals(
            Event("aborted", null),
            ktJson.decodeFromString<Event>("""{"code":"aborted","payload":null}"""),
        )
    }

    @Test
    fun `renders a nested serializable model by its own serializer`() {
        val text = ktJson.encodeToString(Holder(Nested("n", 2)))

        assertEquals("""{"value":{"name":"n","count":2}}""", text)
        assertEquals(mapOf("name" to "n", "count" to 2), decoded(text))
    }

    @Test
    fun `refuses a null where the field requires a value`() {
        assertFailsWith<SerializationException> { ktJson.decodeFromString<Required>("""{"value":null}""") }
    }

    @Test
    fun `refuses an unquoted word the lenient codec would take as a literal`() {
        assertFailsWith<SerializationException> { decoded("""{"value":NaN}""") }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private class PlainEncoder : AbstractEncoder() {
        override val serializersModule: SerializersModule = dslSerializersModule

        override fun encodeValue(value: Any) {}
    }

    @OptIn(ExperimentalSerializationApi::class)
    private class PlainDecoder : AbstractDecoder() {
        override val serializersModule: SerializersModule = dslSerializersModule

        override fun decodeElementIndex(descriptor: SerialDescriptor): Int = CompositeDecoder.DECODE_DONE
    }

    @Test
    fun `refuses an encoder or a decoder that is not JSON`() {
        assertFailsWith<SerializationException> { AnySerializer.serialize(PlainEncoder(), "x") }
        assertFailsWith<SerializationException> { AnySerializer.deserialize(PlainDecoder()) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `is the binding the shared module answers for Any`() {
        assertEquals(AnySerializer, dslSerializersModule.getContextual(Any::class))
    }
}
