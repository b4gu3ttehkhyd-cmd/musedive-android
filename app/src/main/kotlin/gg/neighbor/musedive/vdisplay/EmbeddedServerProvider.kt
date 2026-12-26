// Adapted from Shizuku (https://github.com/RikkaApps/Shizuku, forked at
// https://github.com/b4gu3ttehkhyd-cmd/Shizuku), Copyright RikkaW and Shizuku contributors.
// Licensed under the Apache License, Version 2.0. See LICENSE, NOTICE, and THIRD_PARTY_NOTICES.md.
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Receives the [IVirtualDisplayService] binder directly from [EmbeddedShizukuServer] (running as UID 2000 shell)
 * so MuseDive works without a separate Shizuku manager app. Protected by INTERACT_ACROSS_USERS_FULL.
 */
class EmbeddedServerProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_SEND_BINDER || extras == null) return null
        val binder = extras.getBinder(EXTRA_BINDER) ?: return null
        if (!binder.isBinderAlive) return null
        val uid = Binder.getCallingUid()
        // Only accept binder delivery from UID 0 (root) or UID 2000 (ADB shell).
        if (uid != 0 && uid != 2000) return null
        receiveBinder(binder)
        return Bundle().apply {
            putBoolean("ok", true)
            putBinder(EXTRA_CLIENT_TOKEN, clientProcessToken)
        }
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    interface Listener {
        fun onEmbeddedBinderReceived(service: IVirtualDisplayService)
        fun onEmbeddedBinderDead()
    }

    companion object {
        const val AUTHORITY_SUFFIX = ".embedded_shizuku"
        const val METHOD_SEND_BINDER = "sendBinder"
        const val EXTRA_BINDER = "musedive.embedded.BINDER"
        const val EXTRA_CLIENT_TOKEN = "musedive.embedded.CLIENT_TOKEN"

        private val clientProcessToken = Binder()
        private val lock = Any()
        private val listeners = CopyOnWriteArraySet<Listener>()
        @Volatile private var currentBinder: IBinder? = null
        @Volatile private var currentService: IVirtualDisplayService? = null

        private val deathRecipient = IBinder.DeathRecipient {
            synchronized(lock) {
                currentBinder = null
                currentService = null
            }
            listeners.forEach { runCatching { it.onEmbeddedBinderDead() } }
        }

        fun service(): IVirtualDisplayService? {
            val b = currentBinder ?: return null
            return if (b.isBinderAlive) currentService else null
        }

        fun isAlive(): Boolean = currentBinder?.isBinderAlive == true

        fun addListener(listener: Listener) {
            listeners.add(listener)
            service()?.let { runCatching { listener.onEmbeddedBinderReceived(it) } }
        }

        fun removeListener(listener: Listener) {
            listeners.remove(listener)
        }

        internal fun receiveBinder(binder: IBinder) {
            val stub = IVirtualDisplayService.Stub.asInterface(binder) ?: return
            synchronized(lock) {
                if (currentBinder === binder && binder.isBinderAlive) return
                runCatching { currentBinder?.unlinkToDeath(deathRecipient, 0) }
                currentBinder = binder
                currentService = stub
                runCatching { binder.linkToDeath(deathRecipient, 0) }
            }
            listeners.forEach { runCatching { it.onEmbeddedBinderReceived(stub) } }
        }
    }
}
