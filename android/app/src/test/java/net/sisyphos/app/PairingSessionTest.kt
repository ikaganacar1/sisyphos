package net.sisyphos.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.NonCancellable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class PairingSessionTest {
    private class MemoryFlag : WipeFlag {
        @Volatile
        override var pending = false
    }

    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val flag = MemoryFlag()
    private val log = CopyOnWriteArrayList<String>()
    private fun session(wipe: suspend () -> Unit = { log += "wipe" }) =
        PairingSession(owner, Dispatchers.IO, flag, wipe)

    @After
    fun tearDown() = owner.cancel()

    @Test
    fun closeCancelsWorkClosesTheNetworkJoinsAndOnlyThenWipes() = runBlocking {
        val s = session()
        val started = CompletableDeferred<Unit>()
        // a late answer of the old server: it is cancelled, but needs a moment to finish its cleanup
        s.scope.launch {
            try {
                started.complete(Unit)
                delay(60_000)
            } finally {
                withContext(NonCancellable) {
                    delay(100)
                    log += "late-write-done"
                }
            }
        }
        started.await()
        val job = s.close { log += "network-closed" }
        assertTrue(flag.pending) // marked before anything else happens
        job.join()
        assertEquals(listOf("network-closed", "late-write-done", "wipe"), log.toList())
        assertFalse(flag.pending)
    }

    @Test
    fun launchesBetweenCloseAndWipeAreCancelledAndTheNextSessionWorks() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val s = session { gate.await(); log += "wipe" }
        val job = s.close { }
        val stray = s.scope.launch { log += "stray" }
        stray.join()
        assertTrue(stray.isCancelled)
        gate.complete(Unit)
        job.join()
        val next = s.scope.launch { log += "new-session" }
        next.join()
        assertEquals(listOf("wipe", "new-session"), log.toList())
    }

    @Test
    fun anInterruptedWipeIsFinishedAtStart() {
        flag.pending = true
        session().recover()
        assertEquals(listOf("wipe"), log.toList())
        assertFalse(flag.pending)
        session().recover() // nothing pending any more
        assertEquals(listOf("wipe"), log.toList())
    }

    @Test
    fun aFailedWipeKeepsTheMarkForTheNextStart() = runBlocking {
        val s = session { error("disk") }
        val job = s.close { }
        job.join()
        assertTrue(flag.pending)
        // the session still works for new pairings after the failure
        assertTrue(withTimeout(2_000) { s.scope.coroutineContext[kotlinx.coroutines.Job]!!.isActive })
    }

    @Test
    fun aWipeThatKeepsFailingAtStartDoesNotCrashAndLeavesTheMark() {
        flag.pending = true
        val failing = session { error("disk") }
        failing.recover() // must not throw out of the container's initializer
        assertTrue(flag.pending)
        assertTrue(failing.wipePending) // the container reads this: unpaired until a wipe has worked
    }
}
