package com.github.primegraph.core.runtime

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * What [UnhandledErrors] keeps of an error nobody received: the `{code, payload}`
 * view with the payload as JSON (the carrier is erased on the JVM, so the wire
 * form is the one payload every report can carry), the graph element it escaped
 * from, the step that was running, and when.
 */
public data class UnhandledError(
    public val error: DslErrorView<JsonElement>,
    public val place: String,
    public val step: String,
    public val time: OffsetDateTime,
)

public typealias UnhandledErrorListener = (UnhandledError) -> Unit

/** How many records [UnhandledErrors] keeps: every one, or the last [Last.count]. */
public sealed interface UnhandledErrorKeep {
    public data object All : UnhandledErrorKeep

    public data class Last(public val count: Int) : UnhandledErrorKeep {
        init {
            require(count > 0) { "keep must be a positive whole number, got $count" }
        }
    }
}

/**
 * The one point every generated package hands an error nobody received.
 *
 * It lives in the core because the core is the one artifact a classpath holds
 * once: a channel declared per package would split a graph's unhandled errors
 * across as many channels as it has packages. It only keeps records, prints
 * them and notifies the listeners (by default it keeps one and prints); what
 * happens next is the graph's business. Nothing is installed when the object loads — the channel receives
 * only what PrimeGraph code reports to it.
 */
public object UnhandledErrors {
    private const val PREFIX = "[primegraph]"

    private val lock = Any()
    // Oldest first.
    private val kept = ArrayDeque<UnhandledError>()
    private var keep: UnhandledErrorKeep = UnhandledErrorKeep.Last(1)
    private var print = true
    private var nextToken = 0L

    // Keyed by a fresh token per subscription, so the same listener subscribed
    // twice is two subscriptions and each handle removes only its own.
    private val listeners = LinkedHashMap<Long, UnhandledErrorListener>()

    public fun report(error: Throwable, place: String, step: String) {
        val record = UnhandledError(
            error = arrivedView(error),
            place = place,
            step = step,
            time = OffsetDateTime.now(ZoneOffset.UTC),
        )
        val (snapshot, printing) = synchronized(lock) {
            kept.addLast(record)
            trim()
            listeners.values.toList() to print
        }
        if (printing) {
            System.err.println(
                "$PREFIX unhandled ${record.error.code} at $place ($step): ${record.error.payload}",
            )
        }
        notify(snapshot, record)
    }

    public fun last(): UnhandledError? = synchronized(lock) { kept.lastOrNull() }

    /** The kept records, oldest first, as a copy. */
    public fun records(): List<UnhandledError> = synchronized(lock) { kept.toList() }

    /** Changes the settings passed; a setting left null stays as it is. */
    public fun configure(keep: UnhandledErrorKeep? = null, print: Boolean? = null) {
        synchronized(lock) {
            if (keep != null) {
                this.keep = keep
                trim()
            }
            if (print != null) {
                this.print = print
            }
        }
    }

    public fun subscribe(listener: UnhandledErrorListener): () -> Unit {
        val token = synchronized(lock) {
            val issued = nextToken
            nextToken += 1
            listeners[issued] = listener
            issued
        }
        return {
            synchronized(lock) {
                listeners.remove(token)
            }
        }
    }

    public fun clear() {
        synchronized(lock) {
            kept.clear()
        }
    }

    // Called with the lock held.
    private fun trim() {
        val limit = keep
        if (limit is UnhandledErrorKeep.Last) {
            while (kept.size > limit.count) {
                kept.removeFirst()
            }
        }
    }

    // Runs outside the lock, so a listener may report, subscribe or block
    // without holding up another thread. A listener failure is printed rather
    // than reported, so a listener that keeps failing cannot feed the channel
    // its own failures.
    private fun notify(snapshot: List<UnhandledErrorListener>, record: UnhandledError) {
        for (listener in snapshot) {
            try {
                listener(record)
            } catch (failure: Throwable) {
                System.err.println("$PREFIX unhandled error listener failed: $failure")
            }
        }
    }

    // The same JSON the error would contribute to a catch: a DSL raise its own
    // payload's wire form, anything else the standard error object of its code.
    private fun arrivedView(error: Throwable): DslErrorView<JsonElement> {
        val code = arrivedErrorCode(error)
        val carried = if (error is DslThrow) error.payloadJson else null
        val payload = carried ?: JsonObject(
            mapOf(
                "code" to JsonPrimitive(code),
                "message" to JsonPrimitive(defaultErrorMessage(code)),
            ),
        )
        return DslErrorView(code, payload)
    }
}
