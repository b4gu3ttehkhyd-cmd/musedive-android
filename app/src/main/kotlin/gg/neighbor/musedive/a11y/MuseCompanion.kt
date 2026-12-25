package gg.neighbor.musedive.a11y

import android.app.KeyguardManager
import android.content.*
import android.graphics.*
import android.os.PowerManager
import android.os.SystemClock
import android.view.*
import android.view.WindowManager.LayoutParams as Params
import gg.neighbor.musedive.R
import gg.neighbor.musedive.avatar.*
import gg.neighbor.musedive.core.cue.TalkPhase
import gg.neighbor.musedive.link.MuseLinkService
import gg.neighbor.musedive.museDive
import gg.neighbor.musedive.talk.TalkTrigger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal class MuseCompanion(private val service: PilotAccessibilityService) : View(service) {
    private val app = service.museDive
    private val wm = service.getSystemService(WindowManager::class.java)
    private val display = DisplayInfo(service)
    private val position = service.getSharedPreferences("avatar_position", Context.MODE_PRIVATE)
    private var fx = position.getFloat("x", 1f)
    private var fy = position.getFloat("y", .23f)
    private var tucked = position.getBoolean("tucked", false)
    private var peeking = false
    private var suppressed = false
    private val flagsBase = Params.FLAG_NOT_FOCUSABLE or Params.FLAG_NOT_TOUCH_MODAL
    private val params = Params(0, 0, Params.TYPE_ACCESSIBILITY_OVERLAY, flagsBase, PixelFormat.TRANSLUCENT).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        title = "MuseDive avatar"
    }
    private val scope = MainScope()
    private val screen = MutableStateFlow(true)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screen.value = intent.action != Intent.ACTION_SCREEN_OFF &&
                !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        }
    }

    fun start() {
        screen.value = service.getSystemService(PowerManager::class.java).isInteractive &&
            !service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        service.registerReceiver(receiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        })
        val allowed = combine(app.prefs.agreed, app.pairing.paired, MuseLinkService.running,
            app.status.appInFront, app.prefs.policy) { agreed, paired, running, front, policy ->
            agreed && paired && running && !front && !policy.paused
        }
        scope.launch {
            combine<Any, Unit>(
                allowed,
                screen,
                app.prefs.showAvatar,
                app.status.talk,
                app.status.working,
                app.status.continuousState,
                app.prefs.avatarRevision,
            ) { values ->
                val ok = values[0] as Boolean
                val awake = values[1] as Boolean
                val resident = values[2] as Boolean
                val phase = values[3] as TalkPhase
                val working = values[4] as Boolean
                val cont = values[5] as gg.neighbor.musedive.AppStatus.ContinuousState
                continuousListening = cont == gg.neighbor.musedive.AppStatus.ContinuousState.LISTENING
                continuousMuted = cont == gg.neighbor.musedive.AppStatus.ContinuousState.MUTED
                wakeStandby = cont == gg.neighbor.musedive.AppStatus.ContinuousState.WAKE_STANDBY
                customPack = gg.neighbor.musedive.tofu.TofuAvatarStore.activePack(service)
                update(ok && awake, resident, phase, working)
            }.collect()
        }
    }

    fun stop() {
        scope.cancel()
        service.unregisterReceiver(receiver)
        hide()
    }

    fun hide() {
        removeCallbacks(longPress)
        if (parent != null) wm.removeViewImmediate(this)
    }

    private var look = MuseLook(MuseMode.IDLE)
    private var continuousListening = false
    private var continuousMuted = false
    private var wakeStandby = false
    private var lastResident = true
    private var customPack: gg.neighbor.musedive.tofu.CustomAvatarPack? = null

    fun update(allowed: Boolean, resident: Boolean, phase: TalkPhase, working: Boolean) {
        val active = phase != TalkPhase.IDLE
        if (resident && !lastResident && tucked) setTucked(false)
        if (!resident && lastResident) {
            fx = if (fx < .5f) 0f else 1f
            setTucked(true)
        }
        lastResident = resident
        if (!allowed) return hide()
        peeking = (!resident || tucked) && !active
        look = MuseLook(when (phase) {
            TalkPhase.IDLE -> if (working) MuseMode.THINKING else MuseMode.IDLE
            TalkPhase.PREPARING -> MuseMode.BOOT
            TalkPhase.LISTENING -> MuseMode.LISTENING
            TalkPhase.ANSWERING -> MuseMode.SPEAKING
            else -> MuseMode.THINKING
        }, working)
        contentDescription = service.getString(when {
            peeking -> R.string.avatar_show
            phase == TalkPhase.LISTENING -> R.string.home_send
            phase == TalkPhase.ANSWERING -> R.string.action_interrupt
            else -> R.string.home_talk
        })
        params.flags = flagsBase or if (working && phase != TalkPhase.ANSWERING) Params.FLAG_NOT_TOUCHABLE else 0
        params.width = dp(if (active) 124 else if (peeking) 48 else 84)
        params.height = params.width
        place()
        if (parent == null) {
            try {
                wm.addView(this, params)
            } catch (_: WindowManager.BadTokenException) {
                return // The service can lose its overlay token during unbind.
            }
        }
        invalidate()
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun place(dx: Float = 0f, dy: Float = 0f) {
        val size = display.sizePx()
        val w = (size.x - params.width - dp(16)).coerceAtLeast(1)
        val h = (size.y - params.height - dp(112)).coerceAtLeast(1)
        fx = (fx + dx / w).coerceIn(0f, 1f)
        fy = (fy + dy / h).coerceIn(0f, 1f)
        params.x = if (peeking) {
            if (fx < .5f) 0 else size.x - params.width
        } else dp(8) + (fx * w).toInt()
        params.y = dp(8) + (fy * h).toInt()
        if (parent != null) wm.updateViewLayout(this, params)
    }

    override fun onConfigurationChanged(config: android.content.res.Configuration) {
        super.onConfigurationChanged(config)
        place()
    }

    private var x0 = 0f
    private var y0 = 0f
    private var moving = false
    private val slop = ViewConfiguration.get(service).scaledTouchSlop
    private var held = false
    private val longPress = Runnable { if (!moving && isAttachedToWindow) performLongClick() }

    private fun setTucked(value: Boolean) {
        tucked = value
        position.edit().putBoolean("tucked", value).putFloat("x", fx).putFloat("y", fy).apply()
    }

    private fun restoreFromEdge() {
        setTucked(false)
        if (!app.prefs.showAvatar.value) app.prefs.setAvatar(true)
        refresh()
    }

    private fun refresh() {
        update(true, app.prefs.showAvatar.value, app.status.talk.value, app.status.working.value)
    }

    init {
        setOnClickListener {
            if (peeking) {
                restoreFromEdge()
            } else TalkTrigger.press(service)
        }
        setOnLongClickListener {
            held = true
            // Tuck Tofu to the nearest left or right edge so a small part still peeks out and can be tapped back.
            fx = if (fx < .5f) 0f else 1f
            setTucked(true)
            app.prefs.setAvatar(false)
            refresh()
            true
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                x0 = event.rawX
                y0 = event.rawY
                moving = false
                held = false
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (held) return true
                val dx = event.rawX - x0
                val dy = event.rawY - y0
                if (moving || dx * dx + dy * dy > slop * slop) {
                    removeCallbacks(longPress)
                    if (peeking) restoreFromEdge()
                    moving = true
                    place(dx, dy)
                    x0 = event.rawX
                    y0 = event.rawY
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    removeCallbacks(longPress)
                    if (moving) {
                        val edge = event.rawX <= dp(28) || event.rawX >= display.sizePx().x - dp(28)
                        setTucked(edge && look.mode == MuseMode.IDLE)
                        refresh()
                    } else performClick()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                held = true
            }
        }
        return true
    }

    private val renderer = gg.neighbor.musedive.tofu.TofuAvatarRenderer()
    private val clock = MuseClock()
    override fun onDraw(canvas: Canvas) {
        val level = if (look.mode == MuseMode.LISTENING) app.status.micLevel.value.takeIf { it > 0.01f } else null
        val pose = clock.pose(look.copy(level = level), SystemClock.uptimeMillis() / 1000.0)
        renderer.draw(
            canvas = canvas,
            width = width.toFloat(),
            height = height.toFloat(),
            pose = pose,
            peeking = peeking,
            peekLeft = fx < .5f,
            continuousListening = continuousListening,
            continuousMuted = continuousMuted,
            wakeStandby = wakeStandby,
            customPack = customPack,
            panelBackdrop = false,
        )
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            val interval = if (look.mode == MuseMode.IDLE && !continuousListening) 120L else 40L
            postInvalidateDelayed(interval)
        }
    }
}
