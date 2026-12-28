package md.thomas.openoura.serversync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class ServerSyncTest {
    private class Phone : RingDataSource {
        var events = mutableListOf<EventRow>()
        var anchors = mutableListOf<AnchorRow>()

        fun add(count: Int, serial: String = "S1", salt: Int = 0) = repeat(count) {
            val id = events.size + 1L
            events += EventRow(id, serial, 80, id * 10 + salt, "00ff", 1_000)
        }

        override fun devices() = listOf(DeviceRow("S1", null, null, null, null, null, 1))
        override fun eventsAfter(id: Long, limit: Int) = events.filter { it.id > id }.take(limit)
        override fun anchorsAfter(id: Long, limit: Int) = anchors.filter { it.id > id }.take(limit)
        override fun event(id: Long) = events.find { it.id == id }
        override fun anchor(id: Long) = anchors.find { it.id == id }
        override fun counts() = (events.map { it.serial } + anchors.map { it.serial }).distinct().map { s ->
            RingCounts(s, events.count { it.serial == s }.toLong(), anchors.count { it.serial == s }.toLong())
        }
    }

    /** Dedupes like the real store does. */
    private class Server : RingDataServer {
        val events = linkedSetOf<EventRow>()
        val anchors = linkedSetOf<AnchorRow>()
        val batches = mutableListOf<RingDataBatch>()
        var failOnBatch = -1
        var loseReply = false
        var dropEverything = false

        override fun send(batch: RingDataBatch) {
            batches += batch
            val failing = batches.size == failOnBatch
            if (failing && !loseReply) throw IOException("offline")
            if (!dropEverything) {
                events += batch.events.map { it.copy(id = 0) }
                anchors += batch.phoneAnchors.map { it.copy(id = 0) }
            }
            if (failing) throw IOException("reply lost")
        }

        override fun status() = ServerStatus(
            (events.map { it.serial } + anchors.map { it.serial }).distinct().map { s ->
                RingCounts(s, events.count { it.serial == s }.toLong(), anchors.count { it.serial == s }.toLong())
            },
        )
    }

    private class Markers(
        override var events: Marker = Marker.START,
        override var anchors: Marker = Marker.START,
    ) : MarkerStore

    private val phone = Phone()
    private val server = Server()
    private val markers = Markers()
    private fun sync() = ServerSyncEngine(phone, server, markers, batchSize = 10).run()

    @Test
    fun `sends everything in id order, then only what is new`() {
        phone.add(25)
        phone.anchors += AnchorRow(1, "S1", 250, 2_000, 1_000)
        assertEquals(SyncOutcome(25, 0, false), sync())
        assertEquals(listOf(10, 10, 5), server.batches.map { it.events.size })
        assertEquals(phone.events.map { it.ringTimestamp }, server.events.map { it.ringTimestamp })
        assertEquals(1, server.anchors.size)

        server.batches.clear()
        assertEquals(0, sync().eventsSent)
        assertTrue(server.batches.isEmpty())
        phone.add(3)
        assertEquals(3, sync().eventsSent)
    }

    @Test
    fun `an anchor alone is sent`() {
        phone.add(1)
        sync()
        phone.anchors += AnchorRow(1, "S1", 10, 2_000, 1_000)
        sync()
        assertEquals(1, server.anchors.size)
    }

    @Test
    fun `an interrupted upload resumes at the last committed batch`() {
        phone.add(25)
        server.failOnBatch = 2
        assertThrows(IOException::class.java) { sync() }
        assertEquals(10L, markers.events.id)
        sync()
        assertEquals(25, server.events.size)
    }

    @Test
    fun `a lost reply resends the batch without duplicates`() {
        phone.add(25)
        server.failOnBatch = 2
        server.loseReply = true
        assertThrows(IOException::class.java) { sync() }
        assertEquals(20, server.events.size)
        assertEquals(10L, markers.events.id)
        sync()
        assertEquals(25, server.events.size)
    }

    @Test
    fun `a reset database is sent from the start even when its ids passed the marker`() {
        phone.add(12)
        sync()
        phone.events.clear()
        phone.add(20, salt = 5)
        assertEquals(20, sync().eventsSent)
        assertEquals(32, server.events.size)
    }

    @Test
    fun `a server that lost records gets a full resend`() {
        phone.add(25)
        sync()
        server.events.clear()
        assertEquals(SyncOutcome(25, 0, false), sync())
        assertEquals(25, server.events.size)
    }

    @Test
    fun `a server that keeps losing records is reported, not looped on`() {
        phone.add(5)
        server.dropEverything = true
        assertEquals(5L, sync().missingOnServer)
        assertEquals(2, server.batches.size)
    }

    @Test
    fun `stops between batches when asked`() {
        phone.add(25)
        val outcome = ServerSyncEngine(phone, server, markers, 10, isStopped = { server.batches.size == 1 }).run()
        assertTrue(outcome.stopped)
        assertEquals(10L, markers.events.id)
    }

    /** `docs/server-sync-example.json` is also what the Rust tests receive. */
    @Test
    fun `encodes the documented example`() {
        val batch = RingDataBatch(
            devices = listOf(DeviceRow("TEST0001", "BLB_03", "2.0.0", "1.0.0", null, "0102ff", 1_789_056_500)),
            events = listOf(
                EventRow(7, "TEST0001", 65, 100, "0400000038020114010001020100", 1_789_056_420),
                EventRow(8, "TEST0001", 66, 200, "a4b3a26a00000000", 1_789_056_420),
                EventRow(9, "TEST0001", 250, 300, "", 1_789_056_421),
            ),
            phoneAnchors = listOf(AnchorRow(1, "TEST0001", 300, 1_789_056_420, 1_789_056_421)),
        )
        val example = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "docs/server-sync-example.json") }.first { it.exists() }
        assertEquals(
            ServerSyncJson.parseToJsonElement(example.readText()),
            ServerSyncJson.parseToJsonElement(String(batch.encode())),
        )
    }

    @Test
    fun `hex keeps every byte`() {
        assertEquals("00017f80ff", byteArrayOf(0, 1, 127, -128, -1).toHex())
    }

    @Test
    fun `only plain https addresses are accepted`() {
        assertEquals("https://ring.example.ts.net/sync", normalizeServerUrl(" https://ring.example.ts.net/sync/ "))
        assertEquals("https://ring.example:8443", normalizeServerUrl("https://ring.example:8443"))
        for (bad in listOf("", "ring.example", "http://ring.example", "https://", "https://u:p@ring.example", "https://ring.example/?a=b")) {
            assertNull(bad, normalizeServerUrl(bad))
        }
    }

    @Test
    fun `only network trouble is retried`() {
        assertTrue(isTemporary(IOException()))
        assertTrue(!isTemporary(RejectedException("no")))
    }
}
