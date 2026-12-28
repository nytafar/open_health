package md.thomas.openoura.serversync

import android.content.Context
import android.content.SharedPreferences
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import md.thomas.openoura.diag.Diagnostics.log
import md.thomas.openoura.store.Crypto
import md.thomas.openoura.store.DB
import java.util.concurrent.TimeUnit

/**
 * Optional second copy of the ring's raw records on a server the user runs. Off until an
 * address and a token are saved; until then the app opens no connection. The ring auth key
 * is never sent.
 */
object ServerSync {
    private const val WORK_NAME = "server-sync"

    /** Send whatever is pending. A no-op while server sync is not set up. */
    fun enqueue(context: Context) {
        if (!ServerSyncSettings(context).isConfigured) return
        val request = OneTimeWorkRequestBuilder<ServerSyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        // REPLACE: new data must not wait out the long backoff of an earlier attempt. A run
        // cut off midway is safe, since its marker only covers what the server committed.
        WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
    }

    fun observe(context: Context): Flow<List<WorkInfo>> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(WORK_NAME)
}

/** Uploads after a ring sync. Separate from RingSyncWorker, so an absent server never fails a ring sync. */
class ServerSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val settings = ServerSyncSettings(applicationContext)
        val url = settings.url ?: return@withContext Result.success()
        val token = settings.token ?: return@withContext Result.success()
        val file = DB.file(applicationContext)
        if (!file.exists()) return@withContext Result.success()
        try {
            val outcome = RingDatabase(file.absolutePath).use { source ->
                ServerSyncEngine(source, ServerSyncClient(url, token), settings, isStopped = { isStopped }).run()
            }
            if (outcome.stopped) return@withContext Result.retry()
            log("server", "sent ${outcome.eventsSent} events, ${outcome.missingOnServer} missing on the server")
            if (outcome.missingOnServer > 0) {
                settings.recordProblem("the server is missing ${outcome.missingOnServer} records after a full resend")
                Result.failure()
            } else {
                settings.recordSuccess(System.currentTimeMillis())
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message ?: e.javaClass.simpleName
            log("server", "upload failed: $message")
            settings.recordProblem(message)
            if (isTemporary(e)) Result.retry() else Result.failure()
        }
    }
}

/** Address, sealed token, upload markers and the last result. */
internal class ServerSyncSettings(context: Context) : MarkerStore {
    private val prefs: SharedPreferences = context.getSharedPreferences("server-sync", Context.MODE_PRIVATE)

    val url: String? get() = prefs.getString("url", null)

    val token: String?
        get() = prefs.getString("token", null)?.let { sealed ->
            // Unreadable once the Keystore key is gone: treat it as not set, like the ring key.
            runCatching { String(Crypto.decrypt(sealed), Charsets.UTF_8) }.getOrNull()
        }

    val isConfigured: Boolean get() = prefs.contains("url") && prefs.contains("token")

    val lastSuccessMs: Long? get() = prefs.getLong("last-success", 0).takeIf { it > 0 }

    val problem: String? get() = prefs.getString("problem", null)

    /** A new address is a new server, which has none of the records yet. */
    fun save(url: String, token: String) {
        val edit = prefs.edit()
        if (url != this.url) edit.clear()
        edit.putString("url", url)
            .putString("token", Crypto.encrypt(token.toByteArray(Charsets.UTF_8)))
            .remove("problem")
            .apply()
    }

    fun clear() = prefs.edit().clear().apply()

    fun recordSuccess(nowMs: Long) = prefs.edit().putLong("last-success", nowMs).remove("problem").apply()

    fun recordProblem(message: String) = prefs.edit().putString("problem", message).apply()

    override var events: Marker by marker("events")
    override var anchors: Marker by marker("anchors")

    private fun marker(name: String) = object : kotlin.properties.ReadWriteProperty<Any?, Marker> {
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>) =
            Marker(prefs.getLong("$name-id", 0), prefs.getString("$name-fingerprint", "").orEmpty())

        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: Marker) =
            prefs.edit().putLong("$name-id", value.id).putString("$name-fingerprint", value.fingerprint).apply()
    }
}
