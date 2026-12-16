package `in`.schlk.ahoy.importer.streaming

import org.json.JSONObject

class SpotifyException(message: String) : Exception(message)

internal object SpotifyNative {
    init {
        System.loadLibrary("ahoy_spotify")
    }

    private external fun nativeConnect(token: String, cacheDir: String): String
    private external fun nativeRead(uri: String): String
    private external fun nativeResolve(uri: String): String
    private external fun nativeDisconnect()

    fun connect(token: String, cacheDir: String): JSONObject = checked(nativeConnect(token, cacheDir))
    fun read(uri: String): JSONObject = checked(nativeRead(uri))
    fun resolve(uri: String): JSONObject = checked(nativeResolve(uri))
    fun disconnect() = nativeDisconnect()

    private fun checked(raw: String): JSONObject {
        val value = JSONObject(raw)
        value.optString("error").takeIf { it.isNotEmpty() }?.let { throw SpotifyException(it) }
        return value
    }
}
