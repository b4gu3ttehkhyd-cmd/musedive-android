// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.link

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import gg.neighbor.musedive.AppStatus
import gg.neighbor.musedive.BuildConfig
import gg.neighbor.musedive.a11y.AccessibilityPhone
import gg.neighbor.musedive.a11y.AndroidClock
import gg.neighbor.musedive.applock.LockScheduleManager
import gg.neighbor.musedive.core.command.OwnerPolicy
import gg.neighbor.musedive.core.command.PhoneDispatcher
import gg.neighbor.musedive.core.link.DefaultNetwork
import gg.neighbor.musedive.core.link.GadgetConnection
import gg.neighbor.musedive.core.link.GadgetTools
import gg.neighbor.musedive.core.link.LinkState
import gg.neighbor.musedive.cue.Notifications
import gg.neighbor.musedive.cue.WorkNotifier
import gg.neighbor.musedive.museDive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Holds the gadget link to the owner's Muse while the owner has pressed Start: the connection with
 * reconnection, the command dispatcher, child sleep keepalive (WifiLock + Doze wakeup pings), and notifications.
 */
class MuseLinkService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val app by lazy { museDive }
    private lateinit var work: WorkNotifier
    private lateinit var dispatcher: PhoneDispatcher
    @Volatile private var connection: GadgetConnection? = null
    private var linkJob: Job? = null
    private var notificationJob: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var screenReceiverRegistered = false
    private val defaultNetwork = DefaultNetwork()
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (defaultNetwork.available(network.networkHandle)) connection?.networkChanged()
            else connection?.reconnectNow()
        }
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (app.appLock.isParentDevice()) return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    app.appLock.onScreenStateChanged(interactive = false)
                    LockScheduleManager.scheduleKeepalivePing(this@MuseLinkService)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    app.appLock.onScreenStateChanged(interactive = true)
                }
            }
        }
    }

    val isWifiLockHeld: Boolean get() = wifiLock?.isHeld == true
    val isConnected: Boolean get() = connection?.session?.isRegistered == true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        work = WorkNotifier(this)
        dispatcher = PhoneDispatcher(
            phone = AccessibilityPhone(this),
            clock = AndroidClock,
            owner = ::ownerPolicy,
            museConnected = { connection?.session?.isRegistered == true },
            upload = ::upload,
            listener = work,
            trace = app.status.trace,
            uploadTo = ::uploadTo,
        )
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        registerScreenReceiver()
        scope.launch {
            combine(app.prefs.policy, app.prefs.agreed) { policy, agreed -> policy.paused || !agreed }
                .distinctUntilChanged()
                .collect { paused -> if (paused) dispatcher.stopAll() }
        }
        scope.launch {
            app.prefs.backgroundDisplay.collect { enabled ->
                if (enabled) app.virtualDisplay.start() else app.virtualDisplay.stop()
            }
        }
        scope.launch {
            var halfTicks = 0
            while (isActive) {
                work.tick()
                if (++halfTicks % 2 == 0 && !app.appLock.isParentDevice()) {
                    app.appLock.tickOneSecond()
                }
                delay(TICK_MS)
            }
        }
        app.virtualDisplay.ensureShellService()
        app.appLock.reconcileAsync()
        instance = this
        running.value = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_WORK -> {
                dispatcher.stopAll()
                work.stopped()
            }
            ACTION_QUIT -> {
                val authorized = intent.getBooleanExtra(EXTRA_PIN_AUTHORIZED, false) || app.appLock.isOwnerUnlocked()
                if (app.prefs.isChildRole() && !authorized) {
                    app.appLock.recordAlert("tamper_attempt:stop_service", "Blocked attempt to stop MuseDive without Owner PIN.")
                    return START_STICKY
                }
                app.prefs.shouldRun = false
                stopSelf()
            }
            else -> {
                if (!promote()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (app.prefs.policy.value.paused) app.prefs.setPaused(false)
                app.prefs.shouldRun = true
                if (!app.appLock.isParentDevice()) {
                    acquireChildWifiLock()
                    LockScheduleManager.scheduleKeepalivePing(this)
                    LockScheduleManager.syncScheduleAlarms(this, app.appLock.currentLockSchedule(), isParentDevice = false)
                } else {
                    releaseChildWifiLock()
                    LockScheduleManager.cancelKeepalivePing(this)
                }
                app.virtualDisplay.ensureShellService()
                if (app.prefs.backgroundDisplay.value) app.virtualDisplay.start()
                app.appLock.reconcileAsync()
                app.appLock.maybeRebindAccessibilityAsync()
                followStatusInNotification()
                ensureLink()
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        app.appLock.flushUsageNow()
        if (app.prefs.shouldRun) {
            val intentional = android.os.SystemClock.elapsedRealtime() <= expectedTaskRemovalUntilMs
            if (!intentional && app.prefs.isChildRole() && !app.appLock.isOwnerUnlocked()) {
                app.appLock.recordAlert("recents_swiped", "MuseDive task was swiped from recents; restarting immediately.")
            }
            // Immediate in-process keepalive + foreground restart backstop so the service does not die with the task.
            runCatching { promote() }
            runCatching { start(applicationContext) }
            runCatching { gg.neighbor.musedive.a11y.PilotAccessibilityService.current?.ensureLinkRunning(delayedCheckMs = 600L) }
            val ping = Intent(this, gg.neighbor.musedive.applock.BootAndWatchdogReceiver::class.java)
                .setAction(gg.neighbor.musedive.applock.BootAndWatchdogReceiver.ACTION_WATCHDOG_RESTART)
            val pi = PendingIntent.getBroadcast(
                this, 4299, ping,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            runCatching {
                val am = getSystemService(android.app.AlarmManager::class.java)
                val triggerAt = android.os.SystemClock.elapsedRealtime() + 500L
                if (am != null) {
                    val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
                    if (canExact) {
                        am.setExactAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                    } else {
                        am.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
                    }
                }
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        app.appLock.flushUsageNow()
        instance = null
        running.value = false
        releaseChildWifiLock()
        LockScheduleManager.cancelKeepalivePing(this)
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) }
        app.virtualDisplay.stop()
        dispatcher.stopAll()
        scope.cancel()
        app.status.link.value = AppStatus.Link.Off
        if (app.appLock.isParentDevice()) {
            app.parentSync.onParentLinkDisconnected()
        }
        getSystemService(NotificationManager::class.java).cancel(Notifications.ID_WORK)
        super.onDestroy()
    }

    /** Called every ~4 min during Doze/sleep to keep the Noise WebSocket alive and trigger any pending sync/schedules. */
    fun onSleepKeepalivePing() {
        if (app.appLock.isParentDevice()) return
        acquireChildWifiLock()
        val conn = connection
        if (conn == null || conn.session?.isRegistered != true) {
            ensureLink()
            conn?.reconnectNow()
        } else {
            app.appLock.flushPendingPushAlertsAsync()
            app.appLock.sendDeviceOnlineBeaconAsync(force = false)
        }
        app.appLock.checkScheduleCatchUpAsync()
        app.appLock.maybeRebindAccessibilityAsync()
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(screenReceiver, filter)
            }
            screenReceiverRegistered = true
        }
    }

    private fun acquireChildWifiLock() {
        if (app.appLock.isParentDevice()) return
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "musedive:child_online").apply { setReferenceCounted(false) }
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
        }
    }

    private fun releaseChildWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    private fun acquireBriefWakeLock(tag: String, timeoutMs: Long): PowerManager.WakeLock? = runCatching {
        val pm = getSystemService(PowerManager::class.java) ?: return null
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }.getOrNull()

    /** Starts the link again with a newly imported pairing. */
    fun restartLink() {
        val old = linkJob
        linkJob = scope.launch {
            old?.cancelAndJoin()
            linkLoop()
        }
    }

    /** Sends a Parent Mode relay prompt through the live Muse session. */
    suspend fun sendParentRelay(
        chatId: java.util.UUID,
        message: String,
        isSatisfied: () -> Boolean,
        onReply: (String) -> Unit,
    ): gg.neighbor.musedive.core.link.ParentRelayTurn.Outcome {
        val conn = connection ?: return gg.neighbor.musedive.core.link.ParentRelayTurn.Outcome.Failed("not_connected")
        val session = conn.session?.takeIf { it.isRegistered }
            ?: return gg.neighbor.musedive.core.link.ParentRelayTurn.Outcome.Failed("session_not_ready")
        return gg.neighbor.musedive.core.link.ParentRelayTurn(
            session = session,
            onReply = onReply,
            isSatisfied = isSatisfied,
        ).run(chatId, conn.record.nodeId, message)
    }

    // Started only after startForeground: its notification would otherwise overwrite a newer one posted from here.
    private fun followStatusInNotification() {
        if (notificationJob != null) return
        notificationJob = scope.launch {
            combine(app.status.link, app.prefs.deviceRole) { link, _ -> link }
                .collect { link ->
                    getSystemService(NotificationManager::class.java)
                        .notify(Notifications.ID_LINK, Notifications.link(this@MuseLinkService, link))
                }
        }
    }

    private fun ensureLink() {
        if (linkJob?.isActive == true) return
        linkJob = scope.launch { linkLoop() }
    }

    private suspend fun linkLoop() {
        while (true) {
            val record = app.pairing.load()
            if (record == null) {
                app.status.link.value = AppStatus.Link.NotPaired
                // Still "paired" after a failed load means the Keystore had a transient error: try again shortly.
                if (app.pairing.paired.value) delay(LOAD_RETRY_MS) else app.pairing.paired.first { it }
                continue
            }
            val current = GadgetConnection(
                record = record,
                http = OkHttpMuseHttp(),
                sockets = OkHttpSockets(),
                appVersion = BuildConfig.VERSION_NAME,
                onInvoke = { command, params ->
                    val wl = if (command == "phone.app_lock") acquireBriefWakeLock("musedive:app_lock", 35_000L) else null
                    try {
                        dispatcher.handle(command, params)
                    } finally {
                        runCatching { if (wl?.isHeld == true) wl.release() }
                    }
                },
                onState = ::onLinkState,
                onRecordChanged = app.pairing::save,
            )
            connection = current
            try {
                current.run()
            } finally {
                connection = null
                dispatcher.museGone()
            }
            // Muse forgot this gadget, or its tokens can no longer be refreshed: the owner has to pair again.
            app.pairing.clear()
            app.status.link.value = AppStatus.Link.PairAgain
            app.pairing.paired.first { it }
        }
    }

    private fun onLinkState(state: LinkState) {
        app.status.link.value = when (state) {
            LinkState.Connected -> AppStatus.Link.Ready
            is LinkState.Retrying -> AppStatus.Link.Retrying(state.reason)
            else -> AppStatus.Link.Connecting
        }
        if (state == LinkState.Connected) {
            if (app.appLock.isParentDevice()) {
                app.parentSync.onParentLinkConnected()
            } else {
                app.appLock.flushPendingPushAlertsAsync()
                app.appLock.sendDeviceOnlineBeaconAsync(force = true)
                app.appLock.maybeRebindAccessibilityAsync()
            }
        } else {
            if (app.appLock.isParentDevice()) {
                app.parentSync.onParentLinkDisconnected()
            }
            dispatcher.museGone()
        }
    }

    /**
     * What Muse may do now. Without the owner's consent it may do nothing. A release build also treats MuseDive
     * itself as blocked, so Muse cannot change these settings; debug builds keep their test screen in this package.
     */
    private fun ownerPolicy(): OwnerPolicy {
        val policy = app.prefs.policy.value
        val own = if (BuildConfig.DEBUG) emptySet() else setOf(packageName)
        return policy.copy(paused = policy.paused || !app.prefs.agreed.value, blockedPackages = policy.blockedPackages + own)
    }

    private suspend fun upload(jpeg: ByteArray): String? = uploadTo(GadgetTools.SCREEN_UPLOAD_PATH, jpeg)

    private suspend fun uploadTo(path: String, jpeg: ByteArray): String? {
        val session = connection?.session ?: return null
        return if (session.uploadFile(path, jpeg, path.substringAfterLast('/'), "image/jpeg")) path else null
    }

    private fun promote(): Boolean {
        val notification = Notifications.link(this, app.status.link.value)
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(Notifications.ID_LINK, notification)
            } else {
                startForeground(Notifications.ID_LINK, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
            true
        } catch (e: IllegalStateException) {
            // Android 12+ refuses a foreground start from the background (e.g. a sticky restart).
            false
        }
    }

    companion object {
        const val ACTION_START = "gg.neighbor.musedive.START"
        const val ACTION_STOP_WORK = "gg.neighbor.musedive.STOP_WORK"
        const val ACTION_QUIT = "gg.neighbor.musedive.QUIT"
        private const val EXTRA_PIN_AUTHORIZED = "pin_authorized"
        private const val TICK_MS = 500L
        private const val LOAD_RETRY_MS = 5_000L

        val running = MutableStateFlow(false)
        @Volatile var instance: MuseLinkService? = null
            private set
        @Volatile private var expectedTaskRemovalUntilMs: Long = 0L

        /** Marks a brief window for our own finishAndRemoveTask() so onTaskRemoved won't fire a false tamper alert. */
        fun markExpectedTaskRemoval() {
            expectedTaskRemovalUntilMs = android.os.SystemClock.elapsedRealtime() + 3_000L
        }

        /** False when Android refuses a foreground start from the background (Android 12+). */
        fun start(context: Context): Boolean {
            val intent = Intent(context, MuseLinkService::class.java).setAction(ACTION_START)
            return runCatching { context.startForegroundService(intent) }.isSuccess
        }

        fun pendingAction(context: Context, action: String): PendingIntent = PendingIntent.getService(
            context, action.hashCode(), Intent(context, MuseLinkService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        fun quit(context: Context, pinAuthorized: Boolean = false) {
            val intent = Intent(context, MuseLinkService::class.java)
                .setAction(ACTION_QUIT)
                .putExtra(EXTRA_PIN_AUTHORIZED, pinAuthorized)
            context.startService(intent)
        }
    }
}
