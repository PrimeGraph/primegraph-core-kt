package com.github.primegraph.core.runtime

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.OffsetDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class UnhandledErrorsTest {

    private val unsubscribers = mutableListOf<() -> Unit>()

    private fun subscribe(listener: UnhandledErrorListener): () -> Unit {
        val unsubscribe = UnhandledErrors.subscribe(listener)
        unsubscribers.add(unsubscribe)
        return unsubscribe
    }

    @AfterTest
    fun reset() {
        unsubscribers.forEach { it() }
        unsubscribers.clear()
        UnhandledErrors.clear()
    }

    /** Runs [block] with the standard error output captured, and returns its lines. */
    private fun capturedErr(block: () -> Unit): List<String> {
        val original = System.err
        val buffer = ByteArrayOutputStream()
        System.setErr(PrintStream(buffer, true, Charsets.UTF_8))
        try {
            block()
        } finally {
            System.setErr(original)
        }
        return buffer.toString(Charsets.UTF_8).lines().filter { it.isNotEmpty() }
    }

    private fun raised(code: String, payload: String): DslThrow =
        DslThrow(DslError(code = code, payload = payload), JsonPrimitive(payload))

    @Test
    fun `holds nothing until something is reported`() {
        assertNull(UnhandledErrors.last())
    }

    @Test
    fun `records a DSL error with its code, payload, place, step and time`() {
        val wire = buildJsonObject { put("sku", JsonPrimitive("A-1")) }
        val before = OffsetDateTime.now()
        capturedErr {
            UnhandledErrors.report(
                DslThrow(DslError(code = "not-found", payload = Unit), wire),
                "Checkout",
                "fetchCart",
            )
        }
        val after = OffsetDateTime.now()

        val record = assertNotNull(UnhandledErrors.last())
        assertEquals(DslErrorView<JsonElement>("not-found", wire), record.error)
        assertEquals("Checkout", record.place)
        assertEquals("fetchCart", record.step)
        assertTrue(!record.time.isBefore(before) && !record.time.isAfter(after))
    }

    @Test
    fun `records a foreign error as the standard error object`() {
        capturedErr { UnhandledErrors.report(IllegalStateException("socket closed"), "Cart", "load") }

        val expected = JsonObject(
            mapOf(
                "code" to JsonPrimitive("INTERNAL_ERROR"),
                "message" to JsonPrimitive("Internal server error"),
            ),
        )
        assertEquals(
            DslErrorView<JsonElement>("INTERNAL_ERROR", expected),
            UnhandledErrors.last()?.error,
        )
    }

    @Test
    fun `prints one line of the fixed shape to the standard error output`() {
        val wire = buildJsonObject { put("sku", JsonPrimitive("A-1")) }

        val lines = capturedErr {
            UnhandledErrors.report(
                DslThrow(DslError(code = "not-found", payload = Unit), wire),
                "Checkout",
                "fetchCart",
            )
        }

        assertEquals(
            listOf("[primegraph] unhandled not-found at Checkout (fetchCart): {\"sku\":\"A-1\"}"),
            lines,
        )
    }

    @Test
    fun `keeps only the last report`() {
        capturedErr {
            UnhandledErrors.report(raised("aborted", "first"), "A", "one")
            UnhandledErrors.report(raised("cancelled", "second"), "B", "two")
        }

        assertEquals("cancelled", UnhandledErrors.last()?.error?.code)
        assertEquals("B", UnhandledErrors.last()?.place)
    }

    @Test
    fun `drops the last report on clear`() {
        capturedErr { UnhandledErrors.report(raised("aborted", "x"), "A", "one") }

        UnhandledErrors.clear()

        assertNull(UnhandledErrors.last())
    }

    @Test
    fun `notifies a listener synchronously, after the report is recorded`() {
        val seen = mutableListOf<Pair<UnhandledError, UnhandledError?>>()
        subscribe { record -> seen.add(record to UnhandledErrors.last()) }

        capturedErr { UnhandledErrors.report(raised("aborted", "x"), "A", "one") }

        assertEquals(1, seen.size)
        assertEquals("aborted", seen[0].first.error.code)
        assertSame(seen[0].first, seen[0].second)
    }

    @Test
    fun `stops notifying after unsubscribe, and a second unsubscribe is harmless`() {
        var calls = 0
        val unsubscribe = subscribe { calls += 1 }

        capturedErr { UnhandledErrors.report(raised("aborted", "x"), "A", "one") }
        unsubscribe()
        unsubscribe()
        capturedErr { UnhandledErrors.report(raised("aborted", "y"), "A", "two") }

        assertEquals(1, calls)
    }

    @Test
    fun `treats each subscription of the same listener on its own`() {
        var calls = 0
        val listener: UnhandledErrorListener = { calls += 1 }
        val first = subscribe(listener)
        subscribe(listener)

        first()
        capturedErr { UnhandledErrors.report(raised("aborted", "x"), "A", "one") }

        assertEquals(1, calls)
    }

    @Test
    fun `isolates a throwing listener - report returns, the others run, the failure is printed`() {
        val order = mutableListOf<String>()
        subscribe { order.add("first") }
        subscribe { throw IllegalStateException("listener broke") }
        subscribe { order.add("third") }

        val lines = capturedErr { UnhandledErrors.report(raised("aborted", "x"), "A", "one") }

        assertEquals(listOf("first", "third"), order)
        assertEquals(2, lines.size)
        assertEquals("[primegraph] unhandled aborted at A (one): \"x\"", lines[0])
        assertTrue(lines[1].startsWith("[primegraph] unhandled error listener failed: "))
        assertTrue(lines[1].contains("listener broke"))
        assertEquals("aborted", UnhandledErrors.last()?.error?.code)
    }

    @Test
    fun `lets a listener unsubscribe itself while it is being notified`() {
        val order = mutableListOf<String>()
        var unsubscribe: () -> Unit = {}
        unsubscribe = subscribe {
            order.add("self")
            unsubscribe()
        }
        subscribe { order.add("other") }

        capturedErr {
            UnhandledErrors.report(raised("aborted", "x"), "A", "one")
            UnhandledErrors.report(raised("aborted", "y"), "A", "two")
        }

        assertEquals(listOf("self", "other", "other"), order)
    }

    @Test
    fun `calls listeners outside the lock, so one blocked on another thread holds nobody up`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        subscribe { record ->
            if (record.place == "blocking") {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }

        capturedErr {
            val blocked = Thread { UnhandledErrors.report(raised("aborted", "x"), "blocking", "one") }
            blocked.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            val other = Thread {
                UnhandledErrors.last()
                val handle = UnhandledErrors.subscribe {}
                handle()
                UnhandledErrors.report(raised("cancelled", "y"), "free", "two")
            }
            other.start()
            other.join(5_000)
            val otherFinished = !other.isAlive
            release.countDown()
            blocked.join(5_000)

            assertTrue(otherFinished)
        }
    }

    @Test
    fun `notifies every listener once per report under concurrent reports`() {
        val calls = AtomicInteger()
        subscribe { calls.incrementAndGet() }
        val threads = 8
        val perThread = 50

        capturedErr {
            val workers = (0 until threads).map { index ->
                Thread {
                    repeat(perThread) {
                        UnhandledErrors.report(raised("aborted", "$index"), "P$index", "s")
                    }
                }
            }
            workers.forEach { it.start() }
            workers.forEach { it.join() }
        }

        assertEquals(threads * perThread, calls.get())
        assertNotNull(UnhandledErrors.last())
    }
}
