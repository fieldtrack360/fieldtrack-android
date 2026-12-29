package com.field360.traker.sync.internal

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.content.edit
import com.field360.traker.geo.port.TrackLogger
import com.field360.traker.sync.SyncConfig
import com.field360.traker.sync.sdkWarn
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The saved copy of the upload configuration (SYNC-MODULE.md §3.2b).
 *
 * `configure()` is the host's call, and the process Android builds after killing the app has
 * run no host code past `Application.onCreate`. This is what such a process reads back so
 * that uploads carry on. Sealed by [ConfigCrypto]; removed, and the key destroyed, whenever
 * the configuration goes away.
 *
 * Saving is asynchronous and removing is not. `configure()` runs on the host's main thread
 * during startup, and sealing is a round trip to the Keystore daemon that takes tens of
 * milliseconds on a slow phone. A removal, though, is a credential being withdrawn, and it
 * has to have happened by the time the caller carries on. [generation] is what keeps the two
 * in order: a save still queued when a newer save or a removal arrives writes nothing.
 */
internal class SyncConfigStore(
    context: Context,
    private val logger: TrackLogger,
    private val crypto: ConfigCrypto = KeystoreConfigCrypto(),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val preferences by lazy {
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    }

    private val lock = Any()

    /** Guarded by [lock]. */
    private var generation = 0L

    fun save(config: SyncConfig) {
        val ticket = synchronized(lock) { ++generation }
        scope.launch {
            val written = synchronized(lock) { ticket != generation || write(config) }
            if (!written) {
                sdkWarn {
                    logger.w(
                        TAG,
                        "Could not save the sync config; if Android kills this process, uploads " +
                            "wait until the host calls configure() again",
                    )
                }
            }
        }
    }

    fun restore(): SyncConfig? = synchronized(lock) {
        runCatching { preferences.getString(KEY_CONFIG, null) }.getOrNull()
            ?.let(crypto::open)
            ?.let(SyncConfigCodec::decode)
    }

    fun clear() {
        synchronized(lock) {
            generation++
            runCatching {
                if (!preferences.contains(KEY_CONFIG)) return
                // Committed: the credential must be gone on return.
                preferences.edit(commit = true) { remove(KEY_CONFIG) }
            }
            crypto.destroyKey()
        }
    }

    /** `commit()` by hand because its result is the point, and the KTX `edit` discards it. */
    @SuppressLint("ApplySharedPref", "UseKtx")
    private fun write(config: SyncConfig): Boolean = runCatching {
        val sealed = SyncConfigCodec.encode(config)?.let(crypto::seal) ?: return false
        preferences.edit().putString(KEY_CONFIG, sealed).commit()
    }.getOrDefault(false)

    private companion object {
        const val TAG = "SyncConfigStore"
        const val PREFERENCES = "fieldtrack-sync-config"
        const val KEY_CONFIG = "config"
    }
}
