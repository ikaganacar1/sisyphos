package net.sisyphos.app.net.events

/**
 * Where the events client hands over what it receives (A9). `apply` is atomic: the change of an event and the
 * advance of `last_seq` are written in one Room transaction, so a crash never leaves one without the other.
 * Events with `seq <= lastSeq()` are ignored (a replay that overlaps the live stream).
 *
 * If `apply` throws (for example the REST read of a delta resync fails), `last_seq` has not advanced; the
 * client should treat that as a broken connection and reconnect, which replays the event.
 */
interface EventSink {
    /**
     * The highest `seq` applied, or null when the device never synced (the client then asks `GET /hello`).
     * Null is not 0: 0 is a real cursor of a server whose log is still empty.
     */
    suspend fun lastSeq(): Long?

    suspend fun apply(envelope: EventEnvelope, event: ServerEvent)

    /** `sync.reset{latest_seq}`: the log no longer holds `last_seq`. Jump to `latestSeq` and reload over REST. */
    suspend fun reset(latestSeq: Long)

    /** The events connection is up (after the hello frame was sent): the place to repeat a REST reload that failed. */
    suspend fun onConnected() {}
}
