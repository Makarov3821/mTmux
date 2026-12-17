package dev.mtmux

import dev.mtmux.orca.OrcaTerminalEvent
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class OrcaTerminalControllerTest {
    @Test fun waitsForSnapshotAndDropsLateAcknowledgementsFromPreviousSession() = runBlocking {
        val controller = OrcaTerminalController()
        var current = true
        val snapshot = OrcaTerminalEvent.Snapshot("first", 80, 24)
        val output = OrcaTerminalEvent.Output("second", 6)
        val rendered = mutableListOf<OrcaTerminalEvent>()
        val parsed = mutableListOf<OrcaTerminalEvent>()
        var complete: (() -> Unit)? = null
        controller.offer(snapshot)
        controller.offer(output)
        controller.start(this, { current }, { event, done -> rendered.add(event); complete = done },
            { parsed.add(it) }, { fail("Unexpected disconnect") })
        yield()
        assertEquals(listOf(snapshot), rendered)
        assertTrue(parsed.isEmpty())
        checkNotNull(complete).invoke()
        yield()
        assertEquals(listOf(snapshot), parsed)
        assertEquals(listOf(snapshot, output), rendered)
        controller.offer(OrcaTerminalEvent.Output("stale", 5))
        current = false
        checkNotNull(complete).invoke()
        yield()
        assertEquals(listOf(snapshot), parsed)
        assertEquals(2, rendered.size)
        controller.close()
    }

    @Test fun boundsWaitingTextAndRequiresResync() = runBlocking {
        val controller = OrcaTerminalController()
        val text = "x".repeat(2 * 1024 * 1024 + 1)
        assertTrue(runCatching { controller.offer(OrcaTerminalEvent.Output(text, text.length)) }
            .exceptionOrNull() is IOException)
        var retry = false
        controller.start(this, { true }, { _, _ -> fail() }, { fail() }, { retry = it.retryable })
        yield()
        assertTrue(retry)
        controller.close()
    }
}
