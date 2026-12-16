package `in`.schlk.ahoy.importer.streaming

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private const val CLIENT_ID = "65b708073fc0480ea92a077233ca87bd"
private const val REFRESH_KEY = "refresh_token"
private const val SCOPES = "streaming playlist-read playlist-read-private playlist-read-collaborative user-library-read"

data class SpotifyDeviceAuthorization(
    val deviceCode: String,
    val userCode: String,
    val verificationUrl: String,
    val verificationUrlComplete: String,
    val intervalSeconds: Int,
    val expiresInSeconds: Int,
)

data class SpotifyPairPoll(val connected: Boolean, val retryAfterSeconds: Int)

class SpotifyDeviceAuth(context: Context) {
    private val app = context.applicationContext
    private val secrets = SecretStore(app, "spotify_credentials")
    private val connectLock = Mutex()
    private var accessToken: String? = null
    private var accessTokenExpiresAt = 0L

    fun hasSavedAccount(): Boolean = secrets.get(REFRESH_KEY) != null

    suspend fun begin(): SpotifyDeviceAuthorization = withContext(Dispatchers.IO) {
        val value = post("/oauth2/device/authorize", mapOf("client_id" to CLIENT_ID, "scope" to SCOPES))
        value.optString("error").takeIf { it.isNotEmpty() }?.let { throw SpotifyException(value.errorMessage()) }
        SpotifyDeviceAuthorization(
            deviceCode = value.getString("device_code"),
            userCode = value.getString("user_code"),
            verificationUrl = value.getString("verification_uri"),
            verificationUrlComplete = value.optString("verification_uri_complete").ifEmpty { value.getString("verification_uri") },
            intervalSeconds = value.optInt("interval", 5).coerceAtLeast(1),
            expiresInSeconds = value.optInt("expires_in", 3600),
        )
    }

    /** One token poll. Pending and slow_down are normal states, not exceptions. */
    suspend fun poll(device: SpotifyDeviceAuthorization): SpotifyPairPoll = withContext(Dispatchers.IO) {
        val value = post("/api/token", mapOf(
            "client_id" to CLIENT_ID,
            "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
            "device_code" to device.deviceCode,
        ))
        when (value.optString("error")) {
            "authorization_pending" -> SpotifyPairPoll(false, device.intervalSeconds)
            "slow_down" -> SpotifyPairPoll(false, device.intervalSeconds + 5)
            "" -> {
                saveTokens(value, requireRefresh = true)
                SpotifyPairPoll(true, 0)
            }
            else -> throw SpotifyException(value.errorMessage())
        }
    }

    /** Creates (or refreshes) the native session and returns the account's display name. */
    suspend fun connect(): String = withContext(Dispatchers.IO) {
        connectLock.withLock {
            val token = accessTokenLocked()
            SpotifyNative.connect(token, app.cacheDir.path).getString("username")
        }
    }

    fun disconnect() {
        accessToken = null
        accessTokenExpiresAt = 0
        secrets.clear(REFRESH_KEY)
        SpotifySession.disconnected()
        SpotifyNative.disconnect()
    }

    private suspend fun accessTokenLocked(): String {
        accessToken?.takeIf { System.currentTimeMillis() < accessTokenExpiresAt }?.let { return it }
        val refresh = secrets.get(REFRESH_KEY) ?: throw SpotifyException("Pair a Spotify account first")
        val value = post("/api/token", mapOf(
            "client_id" to CLIENT_ID,
            "grant_type" to "refresh_token",
            "refresh_token" to refresh,
        ))
        if (value.optString("error").isNotEmpty()) {
            if (value.optString("error") == "invalid_grant") secrets.clear(REFRESH_KEY)
            throw SpotifyException(value.errorMessage())
        }
        saveTokens(value, requireRefresh = false)
        return accessToken ?: throw SpotifyException("Spotify returned no access token")
    }

    private fun saveTokens(value: JSONObject, requireRefresh: Boolean) {
        val token = value.optString("access_token")
        if (token.isEmpty()) throw SpotifyException("Spotify returned no access token")
        accessToken = token
        accessTokenExpiresAt = System.currentTimeMillis() + (value.optLong("expires_in", 3600) - 60).coerceAtLeast(60) * 1000
        val refresh = value.optString("refresh_token")
        if (refresh.isNotEmpty()) secrets.put(REFRESH_KEY, refresh)
        else if (requireRefresh) throw SpotifyException("Spotify returned no refresh token")
    }

    private fun post(path: String, form: Map<String, String>): JSONObject {
        val connection = (URL("https://accounts.spotify.com$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            instanceFollowRedirects = false
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        return try {
            val body = form.entries.joinToString("&") { (key, value) ->
                "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status in 300..399) throw IOException("Spotify redirected an OAuth request")
            val text = (if (status >= 400) connection.errorStream else connection.inputStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (text.isEmpty()) throw IOException("Spotify returned HTTP $status")
            JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }
}

private fun JSONObject.errorMessage() = when (val error = optString("error_description")) {
    "" -> optString("error", "Spotify authentication failed")
    else -> error
}
