package `in`.schlk.ahoy.importer.streaming

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object SpotifySession {
    private val lock = Mutex()
    @Volatile private var ready = false

    suspend fun <T> call(auth: SpotifyDeviceAuth, block: () -> T): T {
        ensure(auth)
        return try {
            block()
        } catch (e: SpotifyException) {
            ready = false
            ensure(auth)
            block()
        }
    }

    private suspend fun ensure(auth: SpotifyDeviceAuth) = lock.withLock {
        if (!ready) {
            auth.connect()
            ready = true
        }
    }

    fun disconnected() {
        ready = false
    }
}
