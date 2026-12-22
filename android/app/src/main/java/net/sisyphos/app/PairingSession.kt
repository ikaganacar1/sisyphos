package net.sisyphos.app

import android.content.SharedPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/** A persisted "the local data of the old pairing still has to be wiped" mark; survives a process death. */
interface WipeFlag {
    var pending: Boolean
}

/** [WipeFlag] on SharedPreferences: synchronous, so the mark is on disk before the wipe starts. */
class PrefsWipeFlag(private val prefs: SharedPreferences) : WipeFlag {
    override var pending: Boolean
        get() = prefs.getBoolean(KEY, false)
        set(value) {
            prefs.edit().putBoolean(KEY, value).commit()
        }

    private companion object {
        const val KEY = "wipe_pending"
    }
}

/**
 * The lifetime of one pairing. Everything the container launches in the background (event stream, sink
 * refreshes, delivery and resume of pending sends) runs in [scope], a child `SupervisorJob` scope of its own.
 * [close] ends the pairing in a fixed order so no late work of the old server can reach Room after the wipe:
 *
 *  1. mark the wipe as pending (persisted), then cancel the session job;
 *  2. off the caller's thread: cancel in-flight HTTP calls and drop pooled connections of the old client
 *     (closing TLS writes close_notify, never do that on the main thread);
 *  3. join the cancelled work;
 *  4. wipe Room and the pairing settings, clear the mark;
 *  5. only then create the next session job.
 *
 * [scope] always resolves the current job when something is launched, so objects built once (sink, repositories)
 * follow the session. Between 1 and 5 a launch ends at once as cancelled.
 */
class PairingSession(
    private val owner: CoroutineScope,
    private val io: CoroutineContext = Dispatchers.IO,
    private val flag: WipeFlag,
    private val wipe: suspend () -> Unit,
) {
    @Volatile
    private var job: CompletableJob = SupervisorJob()

    @Volatile
    private var closing: Job? = null

    val scope: CoroutineScope = object : CoroutineScope {
        override val coroutineContext: CoroutineContext get() = Dispatchers.Default + job
    }

    /** Ends this pairing's work and wipes; returns the job that finishes when the wipe is done. */
    @Synchronized
    fun close(closeNetwork: () -> Unit): Job {
        flag.pending = true
        val old = job
        old.cancel()
        val previous = closing
        return owner.launch(io) {
            try {
                previous?.join()
                closeNetwork()
                old.join()
                try {
                    wipe()
                    flag.pending = false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The mark stays set, so the next start's recover() finishes the wipe. An uncaught exception
                    // here would reach the owner scope, which has no handler, and crash the app.
                }
            } finally {
                job = SupervisorJob()
            }
        }.also { closing = it }
    }

    /** A wipe is owed (not run yet, or it failed): the data in Room may belong to an old pairing. */
    val wipePending: Boolean get() = flag.pending

    /** Waits until a [close] in progress has finished. */
    suspend fun awaitIdle() {
        closing?.join()
    }

    /**
     * A new pairing starts here: waits for a [close] in progress, then redoes a wipe that failed (the mark is
     * still set). Without this the mark would outlive the new pairing and the next start would delete it.
     * A wipe that fails again throws, so the pairing is not completed on top of the old server's data.
     */
    suspend fun awaitCleanSlate() {
        awaitIdle()
        if (!flag.pending) return
        withContext(io) {
            wipe()
            flag.pending = false
        }
    }

    /** At process start: finishes a wipe that was interrupted (the flag is still set), before anything reads Room. */
    fun recover() {
        if (!flag.pending) return
        try {
            runBlocking(io) {
                wipe()
                flag.pending = false
            }
        } catch (_: Exception) {
            // The mark stays set. The container has cleared the chain and the key already, so the app is unpaired
            // and shows no data of the old pairing; the next pairing redoes the wipe first ([awaitCleanSlate]).
        }
    }
}
