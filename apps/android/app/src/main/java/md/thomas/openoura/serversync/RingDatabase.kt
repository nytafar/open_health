package md.thomas.openoura.serversync

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.Closeable

/** Read-only view of `oura.db`. Rust owns the schema, so nothing here creates or changes it. */
internal class RingDatabase(path: String) : RingDataSource, Closeable {
    private val db = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
    private val hasAnchors = exists("SELECT 1 FROM sqlite_master WHERE type='table' AND name='phone_anchors'")
    private val hasProductCode = exists("SELECT 1 FROM pragma_table_info('device') WHERE name='product_code'")

    override fun close() = db.close()

    override fun devices(): List<DeviceRow> {
        val code = if (hasProductCode) "product_code" else "NULL"
        return query("SELECT serial, hardware_id, firmware, api_version, mac, $code, updated_unix FROM device") {
            DeviceRow(
                serial = it.getString(0),
                hardwareId = it.getString(1),
                firmware = it.getString(2),
                apiVersion = it.getString(3),
                mac = it.getString(4),
                productCode = it.getBlob(5)?.toHex(),
                updatedUnix = it.getLong(6),
            )
        }
    }

    override fun eventsAfter(id: Long, limit: Int) = events("id > $id ORDER BY id LIMIT $limit")

    override fun event(id: Long) = events("id = $id").firstOrNull()

    override fun anchorsAfter(id: Long, limit: Int) = anchors("id > $id ORDER BY id LIMIT $limit")

    override fun anchor(id: Long) = anchors("id = $id").firstOrNull()

    override fun counts(): List<RingCounts> {
        val events = countBySerial("events")
        val anchors = if (hasAnchors) countBySerial("phone_anchors") else emptyMap()
        return (events.keys + anchors.keys).map { RingCounts(it, events[it] ?: 0, anchors[it] ?: 0) }
    }

    private fun events(where: String) =
        query("SELECT id, serial, tag, ring_timestamp, body, captured_unix FROM events WHERE $where") {
            EventRow(
                id = it.getLong(0),
                serial = it.getString(1),
                tag = it.getInt(2),
                ringTimestamp = it.getLong(3),
                body = it.getBlob(4)?.toHex().orEmpty(),
                capturedUnix = it.getLong(5),
            )
        }

    private fun anchors(where: String): List<AnchorRow> {
        if (!hasAnchors) return emptyList()
        return query("SELECT id, serial, ring_timestamp, unix_time, captured_unix FROM phone_anchors WHERE $where") {
            AnchorRow(it.getLong(0), it.getString(1), it.getLong(2), it.getLong(3), it.getLong(4))
        }
    }

    private fun countBySerial(table: String): Map<String, Long> =
        query("SELECT serial, COUNT(*) FROM $table GROUP BY serial") { it.getString(0) to it.getLong(1) }.toMap()

    private fun exists(sql: String) = db.rawQuery(sql, null).use { it.moveToFirst() }

    private fun <T> query(sql: String, row: (Cursor) -> T): List<T> =
        db.rawQuery(sql, null).use { cursor ->
            ArrayList<T>(cursor.count).apply { while (cursor.moveToNext()) add(row(cursor)) }
        }
}
