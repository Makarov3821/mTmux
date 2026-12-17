package dev.mtmux

import dev.mtmux.orca.OrcaTerminalEvent
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** One subscription, including frames received before attach returns. No unbounded UI posts. */
internal class OrcaTerminalController : Closeable {
    private val queue = Channel<OrcaTerminalEvent>(256)
    private val pending = AtomicInteger()
    private var consumer: Job? = null

    private fun size(event: OrcaTerminalEvent) = when (event) {
        is OrcaTerminalEvent.Output -> event.chunk.length
        is OrcaTerminalEvent.Snapshot -> event.serialized.length
        else -> 0
    }

    fun offer(event: OrcaTerminalEvent) {
        if (pending.addAndGet(size(event)) > 2 * 1024 * 1024 || queue.trySend(event).isFailure) {
            queue.close(IOException("Orca render queue overflow"))
            if (event !is OrcaTerminalEvent.Closed) throw IOException("Orca render queue closed")
        }
    }

    fun start(
        scope: CoroutineScope,
        current: () -> Boolean,
        render: (OrcaTerminalEvent, () -> Unit) -> Unit,
        parsed: (OrcaTerminalEvent) -> Unit,
        disconnected: (OrcaTerminalEvent.Closed) -> Unit
    ) {
        check(consumer == null)
        consumer = scope.launch {
            try {
                for (event in queue) {
                    if (!current()) break
                    if (event is OrcaTerminalEvent.Closed) {
                        disconnected(event)
                        break
                    }
                    withTimeout(15_000) {
                        suspendCancellableCoroutine { cont ->
                            render(event) { if (cont.isActive) cont.resume(Unit) }
                        }
                    }
                    pending.addAndGet(-size(event))
                    if (current()) parsed(event)
                }
            } catch (_: TimeoutCancellationException) {
                if (current()) disconnected(OrcaTerminalEvent.Closed("Render timeout", retryable = true))
            } catch (_: IOException) {
                if (current()) disconnected(OrcaTerminalEvent.Closed("Render overflow", retryable = true))
            }
        }
    }

    override fun close() {
        consumer?.cancel()
        queue.cancel()
    }
}
