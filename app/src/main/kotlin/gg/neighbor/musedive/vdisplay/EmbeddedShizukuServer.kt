// Adapted from Shizuku (https://github.com/RikkaApps/Shizuku, forked at
// https://github.com/b4gu3ttehkhyd-cmd/Shizuku): ShizukuService.java, BinderSender.java,
// IContentProviderUtils.java, and starter.cpp.
// Copyright RikkaW and Shizuku contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE, NOTICE, and THIRD_PARTY_NOTICES.md.
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Standalone UID 2000 (ADB shell) server embedded directly inside MuseDive's APK — no separate Shizuku app needed.
 * Started once after reboot via `adb shell sh /sdcard/Android/data/<pkg>/files/start.sh` (detached via setsid),
 * delivers [VirtualDisplayShellService] directly to [EmbeddedServerProvider], and stays alive after USB is unplugged
 * or MuseDive is swiped/force-stopped.
 */
object EmbeddedShizukuServer {
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val DEFAULT_APP_PACKAGE = "gg.neighbor.musedive"
    private const val RETRY_INTERVAL_MS = 2_500L
    private const val IDLE_CHECK_INTERVAL_MS = 15_000L

    @Volatile private var clientAlive = false
    @Volatile private var clientToken: IBinder? = null
    private val wakeLock = ReentrantLock()
    private val wakeCondition = wakeLock.newCondition()

    private val clientDeathRecipient = IBinder.DeathRecipient {
        log("MuseDive app process died; scheduling binder re-delivery")
        clientAlive = false
        clientToken = null
        wakeLock.withLock { wakeCondition.signalAll() }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val targetPackage = args.firstOrNull()?.takeIf { it.isNotBlank() } ?: DEFAULT_APP_PACKAGE
        val authority = targetPackage + EmbeddedServerProvider.AUTHORITY_SUFFIX
        log("Starting embedded server uid=${Process.myUid()} pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT} target=$targetPackage")

        exemptHiddenApis()
        runCatching {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }
        initActivityThread()
        setProcessName("musedive_shizuku")

        val service = VirtualDisplayShellService(embedded = true)
        val binder = service.asBinder()

        val deliveryThread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                if (!clientAlive || clientToken?.isBinderAlive != true) {
                    clientAlive = false
                    val delivered = runCatching { deliverBinder(targetPackage, authority, binder) }
                        .onFailure { log("deliverBinder error: ${it.javaClass.simpleName}: ${it.message}") }
                        .getOrDefault(false)
                    if (delivered) {
                        log("Binder delivered to $authority")
                    }
                }
                val waitMs = if (clientAlive) IDLE_CHECK_INTERVAL_MS else RETRY_INTERVAL_MS
                wakeLock.withLock {
                    try {
                        wakeCondition.await(waitMs, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            }
        }, "musedive-binder-sender").apply {
            isDaemon = true
            start()
        }

        runCatching { Looper.loop() }
            .onFailure { log("Looper exited: ${it.javaClass.simpleName}: ${it.message}") }
        deliveryThread.interrupt()
    }

    /** Writes a detached setsid start script to app external files dir and returns the 1-line ADB command. */
    fun ensureStartScript(context: Context): String {
        val pkg = context.packageName
        val dir = context.getExternalFilesDir(null)
        if (dir != null) {
            val file = File(dir, "start.sh")
            val mainClass = EmbeddedShizukuServer::class.java.name
            val content = """
                #!/system/bin/sh
                PKG="$pkg"
                LOG="/data/local/tmp/musedive_shizuku.log"

                CLASSPATH=""
                for line in ${'$'}(pm path "${'$'}PKG" 2>/dev/null | tr -d '\r'); do
                  p="${'$'}{line#package:}"
                  if [ -n "${'$'}p" ]; then
                    if [ -z "${'$'}CLASSPATH" ]; then
                      CLASSPATH="${'$'}p"
                    else
                      CLASSPATH="${'$'}CLASSPATH:${'$'}p"
                    fi
                  fi
                done
                if [ -z "${'$'}CLASSPATH" ]; then
                  echo "ERROR: MuseDive APK not found (${'$'}PKG)"
                  exit 1
                fi

                for old in ${'$'}(pidof musedive_shizuku 2>/dev/null); do
                  kill "${'$'}old" 2>/dev/null || true
                done
                sleep 1

                dumpsys deviceidle whitelist "+${'$'}PKG" >/dev/null 2>&1 || true
                appops set "${'$'}PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
                appops set "${'$'}PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true

                : > "${'$'}LOG"
                if command -v setsid >/dev/null 2>&1; then
                  setsid /system/bin/app_process "-Djava.class.path=${'$'}CLASSPATH" /system/bin --nice-name=musedive_shizuku $mainClass "${'$'}PKG" </dev/null >>"${'$'}LOG" 2>&1 &
                else
                  nohup /system/bin/app_process "-Djava.class.path=${'$'}CLASSPATH" /system/bin --nice-name=musedive_shizuku $mainClass "${'$'}PKG" </dev/null >>"${'$'}LOG" 2>&1 &
                fi

                sleep 2
                PID=${'$'}(pidof musedive_shizuku 2>/dev/null)
                if [ -z "${'$'}PID" ]; then
                  echo "ERROR: MuseDive embedded server failed to start. Log:"
                  cat "${'$'}LOG" 2>/dev/null || true
                  exit 1
                fi
                echo "MuseDive embedded server running (pid=${'$'}PID). You can unplug USB now."
                cat "${'$'}LOG" 2>/dev/null || true
            """.trimIndent() + "\n"
            runCatching { file.writeText(content) }
        }
        return "adb shell sh /sdcard/Android/data/$pkg/files/start.sh"
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun exemptHiddenApis() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        runCatching {
            val forName = Class::class.java.getDeclaredMethod("forName", String::class.java)
            val getDeclaredMethod = Class::class.java.getDeclaredMethod(
                "getDeclaredMethod",
                String::class.java,
                emptyArray<Class<*>>().javaClass,
            )
            val vmRuntimeClass = forName.invoke(null, "dalvik.system.VMRuntime") as Class<*>
            val getRuntime = getDeclaredMethod.invoke(vmRuntimeClass, "getRuntime", emptyArray<Class<*>>()) as Method
            val setExemptions = getDeclaredMethod.invoke(
                vmRuntimeClass,
                "setHiddenApiExemptions",
                arrayOf<Class<*>>(Array<String>::class.java),
            ) as Method
            val runtime = getRuntime.invoke(null)
            setExemptions.invoke(runtime, arrayOf("L"))
        }
    }

    @SuppressLint("PrivateApi")
    private fun initActivityThread() {
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val current = at.getMethod("currentActivityThread").invoke(null)
            if (current == null) {
                at.getMethod("systemMain").invoke(null)
            }
        }
    }

    @SuppressLint("PrivateApi")
    private fun setProcessName(name: String) {
        runCatching {
            val cls = Class.forName("android.ddm.DdmHandleAppName")
            cls.getMethod("setAppName", String::class.java, Int::class.javaPrimitiveType).invoke(null, name, 0)
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun deliverBinder(targetPackage: String, authority: String, binder: IBinder): Boolean {
        val amInterface = Class.forName("android.app.IActivityManager")
        val am = resolveActivityManager() ?: run {
            log("ActivityManager service unavailable")
            return false
        }
        // Pass token = null (matches ShizukuService.sendBinderToUserApp) so system_server uses ref-counting
        // instead of leaking BinderProxy keys in its HashMap.
        val holder = getContentProviderExternal(amInterface, am, authority) ?: run {
            log("getContentProviderExternal returned null for $authority")
            return false
        }
        try {
            val providerField = holder.javaClass.getField("provider").apply { isAccessible = true }
            val provider = providerField.get(holder) ?: run {
                log("ContentProviderHolder.provider is null for $authority")
                return false
            }
            val providerBinder = runCatching {
                provider.javaClass.getMethod("asBinder").apply { isAccessible = true }.invoke(provider) as? IBinder
            }.getOrNull()
            if (providerBinder != null && !providerBinder.pingBinder()) {
                log("ContentProvider binder dead for $authority")
                return false
            }
            val extras = Bundle().apply {
                putBinder(EmbeddedServerProvider.EXTRA_BINDER, binder)
            }
            val reply = callProviderCompat(provider, authority, EmbeddedServerProvider.METHOD_SEND_BINDER, null, extras)
            val ok = reply?.getBoolean("ok", false) == true
            if (ok) {
                val token = reply?.getBinder(EmbeddedServerProvider.EXTRA_CLIENT_TOKEN)
                if (token != null && token.isBinderAlive) {
                    runCatching { clientToken?.unlinkToDeath(clientDeathRecipient, 0) }
                    clientToken = token
                    runCatching { token.linkToDeath(clientDeathRecipient, 0) }
                    clientAlive = true
                }
            } else {
                log("Provider $authority returned ok=false (reply=$reply)")
            }
            return ok
        } finally {
            runCatching { removeContentProviderExternal(amInterface, am, authority) }
        }
    }

    @SuppressLint("PrivateApi")
    private fun resolveActivityManager(): Any? {
        runCatching {
            val amClass = Class.forName("android.app.ActivityManager")
            val svc = amClass.getMethod("getService").invoke(null)
            if (svc != null) return svc
        }
        val smClass = Class.forName("android.os.ServiceManager")
        val amBinder = smClass.getMethod("getService", String::class.java).invoke(null, "activity") as? IBinder ?: return null
        val stubClass = Class.forName("android.app.IActivityManager\$Stub")
        return stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, amBinder)
    }

    @SuppressLint("PrivateApi")
    private fun getContentProviderExternal(amInterface: Class<*>, am: Any, authority: String): Any? {
        // Android 10+ (including HarmonyOS 4.2): getContentProviderExternal(String name, int userId, IBinder token, String tag)
        runCatching {
            val m = amInterface.getMethod(
                "getContentProviderExternal",
                String::class.java, Int::class.javaPrimitiveType, IBinder::class.java, String::class.java,
            ).apply { isAccessible = true }
            return m.invoke(am, authority, 0, null, authority)
        }
        // Android 8–9 signature: getContentProviderExternal(String name, int userId, IBinder token)
        return runCatching {
            val m = amInterface.getMethod(
                "getContentProviderExternal",
                String::class.java, Int::class.javaPrimitiveType, IBinder::class.java,
            ).apply { isAccessible = true }
            m.invoke(am, authority, 0, null)
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun removeContentProviderExternal(amInterface: Class<*>, am: Any, authority: String) {
        runCatching {
            val m = amInterface.getMethod(
                "removeContentProviderExternalAsUser",
                String::class.java, IBinder::class.java, Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            m.invoke(am, authority, null, 0)
            return
        }
        runCatching {
            val m = amInterface.getMethod(
                "removeContentProviderExternal",
                String::class.java, IBinder::class.java,
            ).apply { isAccessible = true }
            m.invoke(am, authority, null)
        }
    }

    /**
     * Calls IContentProvider.call across Android 8–16 / HarmonyOS 4.2, mirroring Shizuku's IContentProviderUtils.callCompat.
     * Looks up methods on the `android.content.IContentProvider` interface (not the internal proxy class) and tries
     * null callingPkg first (as Shizuku does), falling back to `com.android.shell` if rejected.
     */
    @SuppressLint("PrivateApi", "NewApi")
    private fun callProviderCompat(
        provider: Any,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle,
    ): Bundle? {
        val iface = runCatching { Class.forName("android.content.IContentProvider") }.getOrElse { provider.javaClass }
        val candidates: List<String?> = listOf(null, SHELL_PACKAGE)
        var lastErr: Throwable? = null
        for (pkg in candidates) {
            try {
                val res = invokeProviderCall(iface, provider, pkg, authority, method, arg, extras)
                return res as? Bundle
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        if (lastErr != null) throw lastErr
        return null
    }

    @SuppressLint("NewApi")
    private fun invokeProviderCall(
        iface: Class<*>,
        provider: Any,
        callingPkg: String?,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle,
    ): Any? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val attr = AttributionSource.Builder(Process.myUid()).setPackageName(callingPkg).build()
            val m = iface.getMethod(
                "call",
                AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java,
            ).apply { isAccessible = true }
            return m.invoke(provider, attr, authority, method, arg, extras)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val m = iface.getMethod(
                "call",
                String::class.java, String::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java,
            ).apply { isAccessible = true }
            return m.invoke(provider, callingPkg, null, authority, method, arg, extras)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val m = iface.getMethod(
                "call",
                String::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java,
            ).apply { isAccessible = true }
            return m.invoke(provider, callingPkg, authority, method, arg, extras)
        }
        val m = iface.getMethod(
            "call",
            String::class.java, String::class.java, String::class.java, Bundle::class.java,
        ).apply { isAccessible = true }
        return m.invoke(provider, callingPkg, method, arg, extras)
    }

    private fun log(msg: String) {
        println("[MuseDiveServer] $msg")
    }
}
