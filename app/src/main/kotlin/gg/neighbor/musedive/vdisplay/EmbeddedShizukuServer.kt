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
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.io.File

/**
 * Standalone UID 2000 (ADB shell) server embedded directly inside MuseDive's APK.
 * Started after reboot via `adb shell sh /sdcard/Android/data/<pkg>/files/start.sh` (detached via setsid),
 * delivers [VirtualDisplayShellService] directly to [EmbeddedServerProvider], and keeps its UID 2000
 * watchdog alive even if MuseDive's app process is swiped or force-stopped.
 */
object EmbeddedShizukuServer {
    private const val SHELL_PACKAGE = "com.android.shell"
    private const val DEFAULT_APP_PACKAGE = "gg.neighbor.musedive"
    private const val DELIVERY_INTERVAL_MS = 3_000L

    @JvmStatic
    fun main(args: Array<String>) {
        val targetPackage = args.firstOrNull()?.takeIf { it.isNotBlank() } ?: DEFAULT_APP_PACKAGE
        val authority = targetPackage + EmbeddedServerProvider.AUTHORITY_SUFFIX
        try {
            Looper.prepareMainLooper()
        } catch (_: Throwable) {
            // Main looper already prepared.
        }

        val service = VirtualDisplayShellService(embedded = true)
        val binder = service.asBinder()

        val deliveryThread = Thread({
            while (true) {
                runCatching { deliverBinder(authority, binder) }
                try {
                    Thread.sleep(DELIVERY_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "musedive-binder-sender").apply {
            isDaemon = true
            start()
        }

        runCatching { Looper.loop() }
        deliveryThread.interrupt()
    }

    /** Writes a detached setsid start script to app external files dir and returns the 1-line ADB command. */
    fun ensureStartScript(context: Context): String {
        val pkg = context.packageName
        val dir = context.getExternalFilesDir(null)
        val scriptPath = if (dir != null) {
            val file = File(dir, "start.sh")
            val content = """
                #!/system/bin/sh
                APK=${'$'}(pm path $pkg | head -n 1 | cut -d: -f2 | tr -d '\r')
                if [ -z "${'$'}APK" ]; then
                  echo "MuseDive APK not found ($pkg)"
                  exit 1
                fi
                pkill -f "musedive_shizuku" 2>/dev/null || true
                CMD="/system/bin/app_process /system/bin --nice-name=musedive_shizuku ${EmbeddedShizukuServer::class.java.name} $pkg"
                if command -v setsid >/dev/null 2>&1; then
                  CLASSPATH="${'$'}APK" setsid ${'$'}CMD </dev/null >/dev/null 2>&1 &
                else
                  CLASSPATH="${'$'}APK" nohup ${'$'}CMD </dev/null >/dev/null 2>&1 &
                fi
                sleep 1
                echo "MuseDive embedded server started"
            """.trimIndent() + "\n"
            runCatching { file.writeText(content) }
            file.absolutePath
        } else {
            "/sdcard/Android/data/$pkg/files/start.sh"
        }
        return "adb shell sh $scriptPath"
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun deliverBinder(authority: String, binder: IBinder) {
        val am = resolveActivityManager() ?: return
        val token = Binder()
        val holder = getContentProviderExternal(am, authority, token) ?: return
        try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: return
            val extras = Bundle().apply {
                putBinder(EmbeddedServerProvider.EXTRA_BINDER, binder)
            }
            callProviderCompat(provider, SHELL_PACKAGE, authority, EmbeddedServerProvider.METHOD_SEND_BINDER, null, extras)
        } finally {
            runCatching { removeContentProviderExternal(am, authority, token) }
        }
    }

    @SuppressLint("PrivateApi")
    private fun resolveActivityManager(): Any? {
        val smClass = Class.forName("android.os.ServiceManager")
        val amBinder = smClass.getMethod("getService", String::class.java).invoke(null, "activity") as? IBinder ?: return null
        val stubClass = Class.forName("android.app.IActivityManager\$Stub")
        return stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, amBinder)
    }

    @SuppressLint("PrivateApi")
    private fun getContentProviderExternal(am: Any, authority: String, token: IBinder): Any? {
        // Android 10+ signature: getContentProviderExternal(String name, int userId, IBinder token, String tag)
        runCatching {
            val m = am.javaClass.getMethod(
                "getContentProviderExternal",
                String::class.java, Int::class.javaPrimitiveType, IBinder::class.java, String::class.java,
            )
            return m.invoke(am, authority, 0, token, "*musedive*")
        }
        // Android 8–9 signature: getContentProviderExternal(String name, int userId, IBinder token)
        return runCatching {
            val m = am.javaClass.getMethod(
                "getContentProviderExternal",
                String::class.java, Int::class.javaPrimitiveType, IBinder::class.java,
            )
            m.invoke(am, authority, 0, token)
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun removeContentProviderExternal(am: Any, authority: String, token: IBinder) {
        runCatching {
            val m = am.javaClass.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.javaPrimitiveType)
            m.invoke(am, authority, token, 0)
            return
        }
        runCatching {
            val m = am.javaClass.getMethod("removeContentProviderExternal", String::class.java, IBinder::class.java)
            m.invoke(am, authority, token)
        }
    }

    /**
     * Calls IContentProvider.call across Android 8–16 / HarmonyOS 4.2, mirroring Shizuku's IContentProviderUtils.callCompat.
     */
    @SuppressLint("PrivateApi", "NewApi")
    private fun callProviderCompat(
        provider: Any,
        callingPkg: String,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle,
    ) {
        val cls = provider.javaClass
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val attr = AttributionSource.Builder(Process.myUid()).setPackageName(callingPkg).build()
            val m = cls.getMethod(
                "call",
                AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java,
            )
            m.invoke(provider, attr, authority, method, arg, extras)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val m = cls.getMethod(
                "call",
                String::class.java, String::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java,
            )
            m.invoke(provider, callingPkg, null, authority, method, arg, extras)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val m = cls.getMethod(
                "call",
                String::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java,
            )
            m.invoke(provider, callingPkg, authority, method, arg, extras)
            return
        }
        val m = cls.getMethod(
            "call",
            String::class.java, String::class.java, String::class.java, Bundle::class.java,
        )
        m.invoke(provider, callingPkg, method, arg, extras)
    }
}
