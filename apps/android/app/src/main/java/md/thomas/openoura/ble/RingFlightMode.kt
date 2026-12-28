package md.thomas.openoura.ble

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import md.thomas.openoura.diag.Diagnostics.log
import md.thomas.openoura.store.Prefs
import md.thomas.openoura.store.RingKeyStore
import md.thomas.openoura.store.isValidRingKey
import uniffi.oura_core.RingSession

/**
 * Ring flight mode: the radio goes off while the ring keeps measuring. The phone cannot turn
 * it off again; putting the ring on its charger does, and it also ends by itself after
 * [MINUTES]. Sent from a button, or after each completed sync when [afterSync] is on.
 */
object RingFlightMode {
    /** Seven days, the official app's default. */
    private const val MINUTES: UShort = 10_080u
    private const val RECONNECT_DELAY_MS = 2_000L
    private const val ON_UNTIL = "ring.flight-mode-until"
    private const val AFTER_SYNC = "ring.flight-mode-after-sync"

    data class Result(val line: String, val ok: Boolean)

    fun afterSync(context: Context): Boolean = Prefs.of(context).getBoolean(AFTER_SYNC, false)

    fun setAfterSync(context: Context, on: Boolean) {
        Prefs.of(context).edit().putBoolean(AFTER_SYNC, on).apply()
    }

    /** The ring accepted flight mode and has not been reached since. */
    fun isOn(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        nowMs < Prefs.of(context).getLong(ON_UNTIL, 0L)

    /** A ring that answers is not in flight mode. */
    internal fun onConnected(context: Context) {
        Prefs.of(context).edit().remove(ON_UNTIL).apply()
    }

    /**
     * After a completed sync, over the link it used. The ring sometimes hangs up at this point (seen
     * with the official app active on the same phone), so a failure gets one more try on a
     * new link.
     */
    internal suspend fun sendAfterSync(
        context: Context,
        session: RingSession,
        transport: BleTransport,
        key: String,
    ): Result {
        val first = send(context, session, key)
        if (first.ok) return first
        transport.disconnect()
        delay(RECONNECT_DELAY_MS)
        log("flight", "trying again on a new connection")
        return connectAndSend(context, key)
    }

    /** Over an open link. Never throws for a ring problem, so it cannot fail a finished sync. */
    private suspend fun send(context: Context, session: RingSession, key: String): Result = try {
        withContext(Dispatchers.IO) { session.enableFlightMode(key, MINUTES) }
        Prefs.of(context).edit()
            .putLong(ON_UNTIL, System.currentTimeMillis() + MINUTES.toLong() * 60_000)
            .apply()
        log("flight", "ring accepted flight mode")
        Result("flight mode on", true)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        log("flight", "FAILED: ${e.message ?: e}")
        Result("flight mode NOT confirmed: ${e.message ?: e}", false)
    }

    /** Connect, turn flight mode on, disconnect. */
    suspend fun turnOn(context: Context): Result {
        val key = RingKeyStore.load(context)?.trim()
        if (key == null || !isValidRingKey(key)) return Result("no ring key stored yet", false)
        if (BlePermissions.missing(context).isNotEmpty()) {
            return Result("Bluetooth permission is missing, run Connect & Sync once to grant it", false)
        }
        return SyncEngine.exclusively { connectAndSend(context, key) }
            ?: Result("a sync is running, try again when it is done", false)
    }

    private suspend fun connectAndSend(context: Context, key: String): Result = coroutineScope {
        val transport = BleTransport(context, nameContains = "Oura")
        try {
            transport.connect()
            val session = RingSession(RingWriter(transport, this))
            val pump = launch(Dispatchers.IO) {
                transport.notifications().consumeEach { session.pushFrame(it) }
            }
            try {
                send(context, session, key)
            } finally {
                pump.cancel()
                pump.join()
                session.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("flight", "connect FAILED: $e")
            Result("couldn't reach the ring, put it on its charger and try again", false)
        } finally {
            transport.shutdown()
        }
    }
}
