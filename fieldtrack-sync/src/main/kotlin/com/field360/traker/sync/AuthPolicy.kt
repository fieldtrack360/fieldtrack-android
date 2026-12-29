package com.field360.traker.sync

/**
 * What a `401` from the upload endpoint does to tracking and to the unsent queue.
 *
 * Applied only to a credential the host set in this process, and only after
 * [TrackerSync.setCredentialProvider] had its chance to replace it. A credential restored
 * from the saved copy ([SyncConfig.persistConfig]) always behaves as
 * [PAUSE_UPLOADS_KEEP_TRACKING]: that copy is as old as the process that saved it, so its
 * expiry says nothing about whether the user is still signed in.
 */
public enum class AuthExpiredPolicy {
    /**
     * **Default.** End the session, clear the unsent queue, forget the configuration.
     *
     * For a product where the credential is the user: a `401` means they are gone, the next
     * login may be somebody else, and rows left queued would upload under that login.
     */
    STOP_TRACKING_AND_CLEAR,

    /**
     * Stop uploading, keep every row, keep tracking.
     *
     * For a product where the credential belongs to the device or the deployment. A token
     * that expires mid-shift delays uploads instead of ending the shift. They resume on the
     * next [TrackerSync.configure], with everything recorded in between still queued.
     */
    PAUSE_UPLOADS_KEEP_TRACKING,
}

/**
 * The host's credential refresh, asked once per rejected upload before
 * [SyncConfig.onAuthExpired] applies.
 *
 * Return the complete set of request headers to use from now on. The upload is retried with
 * them, and they replace the saved copy. Return `null`, or the headers already in use, when
 * no refresh is possible; the policy then applies.
 *
 * Runs in the coroutine that was uploading, which for [TrackerSync.syncNow] is the caller's
 * own, so switch dispatcher before blocking. It may use the network. It must not call back
 * into [TrackerSync].
 *
 * Install it from `Application.onCreate` if it should also work in a process Android
 * restarted by itself.
 */
public fun interface CredentialProvider {
    public suspend fun refreshHeaders(): Map<String, String>?
}
