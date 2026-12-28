package md.thomas.openoura.serversync

import java.io.IOException

/** The phone's own database, read in id order. */
internal interface RingDataSource {
    fun devices(): List<DeviceRow>
    fun eventsAfter(id: Long, limit: Int): List<EventRow>
    fun anchorsAfter(id: Long, limit: Int): List<AnchorRow>
    fun event(id: Long): EventRow?
    fun anchor(id: Long): AnchorRow?
    fun counts(): List<RingCounts>
}

internal interface RingDataServer {
    /** Returns only once the server has committed the batch. */
    fun send(batch: RingDataBatch)
    fun status(): ServerStatus
}

internal interface MarkerStore {
    var events: Marker
    var anchors: Marker
}

/** The server answered, and sending the same thing again will not help. */
internal class RejectedException(message: String) : Exception(message)

internal data class SyncOutcome(val eventsSent: Int, val missingOnServer: Long, val stopped: Boolean)

/**
 * Sends every raw record the server has not acknowledged. The local database is the queue:
 * nothing is dropped while the server is away, and a marker moves only after the server has
 * committed the batch. Sending a record twice is harmless, so every doubt ends in a resend.
 */
internal class ServerSyncEngine(
    private val source: RingDataSource,
    private val server: RingDataServer,
    private val markers: MarkerStore,
    private val batchSize: Int = 2_000,
    private val isStopped: () -> Boolean = { false },
) {
    fun run(): SyncOutcome {
        forgetStaleMarkers()
        var sent = sendPending() ?: return SyncOutcome(0, 0, stopped = true)
        var missing = missingOnServer()
        if (missing > 0) {
            // The server lost records it once acknowledged, e.g. it was restored from a backup.
            markers.events = Marker.START
            markers.anchors = Marker.START
            sent += sendPending() ?: return SyncOutcome(sent, missing, stopped = true)
            missing = missingOnServer()
        }
        return SyncOutcome(sent, missing, stopped = false)
    }

    private fun forgetStaleMarkers() {
        val event = markers.events
        if (event.id > 0 && source.event(event.id)?.fingerprint() != event.fingerprint) {
            markers.events = Marker.START
        }
        val anchor = markers.anchors
        if (anchor.id > 0 && source.anchor(anchor.id)?.fingerprint() != anchor.fingerprint) {
            markers.anchors = Marker.START
        }
    }

    /** The number of events sent, or null if the system asked us to stop. */
    private fun sendPending(): Int? {
        var sent = 0
        while (true) {
            if (isStopped()) return null
            val events = source.eventsAfter(markers.events.id, batchSize)
            val anchors = source.anchorsAfter(markers.anchors.id, batchSize)
            if (events.isEmpty() && anchors.isEmpty()) return sent
            server.send(RingDataBatch(devices = source.devices(), events = events, phoneAnchors = anchors))
            events.lastOrNull()?.let { markers.events = Marker(it.id, it.fingerprint()) }
            anchors.lastOrNull()?.let { markers.anchors = Marker(it.id, it.fingerprint()) }
            sent += events.size
        }
    }

    /**
     * How many records the server is short, ring by ring. It may hold more than the phone
     * (an older phone, a reset database). Local counts are read first, so a ring sync that
     * finishes in between cannot look like a loss — it is sent by the run it enqueues.
     */
    private fun missingOnServer(): Long {
        val local = source.counts()
        // Rows written since the last batch are pending, not missing.
        val pendingEvents = source.eventsAfter(markers.events.id, batchSize).groupingBy { it.serial }.eachCount()
        val pendingAnchors = source.anchorsAfter(markers.anchors.id, batchSize).groupingBy { it.serial }.eachCount()
        val remote = server.status().rings.associateBy { it.serial }
        return local.sumOf { ring ->
            val there = remote[ring.serial]
            val events = ring.events - (pendingEvents[ring.serial] ?: 0) - (there?.events ?: 0)
            val anchors = ring.phoneAnchors - (pendingAnchors[ring.serial] ?: 0) - (there?.phoneAnchors ?: 0)
            events.coerceAtLeast(0) + anchors.coerceAtLeast(0)
        }
    }
}

/** Worth another try: the network, the VPN or the server is away for now. */
internal fun isTemporary(error: Throwable): Boolean = error is IOException
