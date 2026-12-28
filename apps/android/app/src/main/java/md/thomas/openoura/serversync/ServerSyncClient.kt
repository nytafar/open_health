package md.thomas.openoura.serversync

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPOutputStream

/** HTTP side of the upload, on the platform client so the app gains no dependency. */
internal class ServerSyncClient(private val baseUrl: String, private val token: String) : RingDataServer {

    override fun send(batch: RingDataBatch) {
        request("/v1/ring-data") { connection ->
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Content-Encoding", "gzip")
            GZIPOutputStream(connection.outputStream).use { it.write(batch.encode()) }
        }
    }

    override fun status(): ServerStatus =
        try {
            ServerSyncJson.decodeFromString(ServerStatus.serializer(), request("/v1/status") {})
        } catch (e: IllegalArgumentException) {
            throw RejectedException("the address answers, but not as an Open Health server")
        }

    private fun request(path: String, prepare: (HttpURLConnection) -> Unit): String {
        val connection = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            // A redirect could carry the token to another host.
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Authorization", "Bearer $token")
            prepare(connection)
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                return connection.inputStream.bufferedReader().use { it.readText() }
            }
            val detail = runCatching { connection.errorStream?.bufferedReader()?.use { it.readText() } }
                .getOrNull().orEmpty().take(200)
            when {
                code >= 500 || code == 408 || code == 429 -> throw IOException("the server answered HTTP $code")
                code == 401 -> throw RejectedException("the server refused the token")
                code == 404 -> throw RejectedException("no Open Health server at this address (HTTP 404)")
                else -> throw RejectedException("the server refused the data: HTTP $code $detail".trim())
            }
        } finally {
            connection.disconnect()
        }
    }
}
