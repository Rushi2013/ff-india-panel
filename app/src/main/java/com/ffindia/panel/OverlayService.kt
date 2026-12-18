package com.ffindia.panel

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

class OverlayService : Service() {

    companion object {
        @Volatile
        var running: Boolean = false
            private set

        private const val CHANNEL_ID = "ff_panel_overlay"
        private const val NOTIFICATION_ID = 4401
        private const val TYPE = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager

    private var bubble: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panel: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var crosshairView: View? = null
    private var fireTargetView: View? = null
    private var fireTargetParams: WindowManager.LayoutParams? = null
    private var autoFireJob: Job? = null
    private var updatingUi = false

    override fun onCreate() {
        super.onCreate()
        running = true
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createChannel()
        startForegroundCompat()

        Engine.startWatchdog(scope)
        scope.launch {
            Engine.state.collect { state -> render(state) }
        }
        scope.launch {
            Engine.refreshProcess()
        }
        showBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (bubble == null && panel == null) showBubble()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        scope.launch {
            delay(280)
            reposition()
        }
    }

    override fun onDestroy() {
        running = false
        runBlocking {
            withTimeoutOrNull(8_000) {
                Engine.restoreAll("SERVICE STOP")
            }
        }
        scope.cancel()
        removeViews()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Floating FF panel"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat() {
        val pending = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setContentIntent(pending)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val type = if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    // ---------------------------------------------------------------- bubble

    private fun showBubble() {
        if (bubble != null || !Settings.canDrawOverlays(this)) return

        try {
            val themed = ContextThemeWrapper(this, R.style.Theme_FFPanel)
            val view = LayoutInflater.from(themed).inflate(R.layout.overlay_bubble, null)
            val size = dp(64)
            val screen = screenSize()
            val params = WindowManager.LayoutParams(
                size,
                size,
                TYPE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (screen.x - size - dp(14)).coerceAtLeast(0)
                y = (screen.y / 2)
            }

            attachDrag(view, view, params) { showPanel() }
            view.alpha = 0f
            view.scaleX = 0.8f
            view.scaleY = 0.8f

            windowManager.addView(view, params)
            bubble = view
            bubbleParams = params
            view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(160).start()
            render(Engine.state.value)
        } catch (t: Throwable) {
            bubble = null
            bubbleParams = null
            Log.e("FFPanel", "Bubble failed", t)
        }
    }

    // ----------------------------------------------------------------- panel

    private fun showPanel() {
        if (panel != null) return
        if (!Settings.canDrawOverlays(this)) return
        try {
            openPanel()
        } catch (t: Throwable) {
            panel = null
            panelParams = null
            Log.e("FFPanel", "Panel open failed", t)
            val reason = generateSequence(t) { it.cause }.lastOrNull()
                ?.let { "${it.javaClass.simpleName}: ${it.message}" }
                ?: (t.message ?: "unknown")
            Toast.makeText(this, "Panel error: ${reason.take(200)}", Toast.LENGTH_LONG).show()
        }
    }

    private fun openPanel() {
        val themed = ContextThemeWrapper(this, R.style.Theme_FFPanel)
        val view = LayoutInflater.from(themed).inflate(R.layout.overlay_panel, null)
        val width = dp(312)
        val screen = screenSize()
        val maxH = (screen.y - dp(24)).coerceAtLeast(dp(200))
        val minH = dp(300).coerceAtMost(maxH)
        val panelHeight = (screen.y * 0.80f).toInt().coerceIn(minH, maxH)
        val params = WindowManager.LayoutParams(
            width,
            panelHeight,
            TYPE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ((screen.x - width) / 2).coerceAtLeast(0)
            y = dp(64)
        }

        panelParams = params
        bindPanel(view)

        view.alpha = 0f
        view.scaleX = 0.96f
        view.scaleY = 0.96f
        windowManager.addView(view, params)
        panel = view

        view.post {
            runCatching {
                val p = panelParams ?: return@post
                val h = if (view.height > 0) view.height else dp(420)
                p.y = ((screenSize().y - h) / 2).coerceAtLeast(dp(10))
                clamp(view, p)
                windowManager.updateViewLayout(view, p)
                render(Engine.state.value)
            }
        }

        view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(170).start()

        bubble?.let { runCatching { windowManager.removeView(it) } }
        bubble = null
        bubbleParams = null
    }

    private fun bindPanel(view: View) {
        val header = view.findViewById<View>(R.id.panelHeader)
        val close = view.findViewById<ImageButton>(R.id.btnClose)
        val restore = view.findViewById<Button>(R.id.btnRestore)
        val reset = view.findViewById<Button>(R.id.btnReset)
        val exit = view.findViewById<Button>(R.id.btnExit)
        val swHeadshot = view.findViewById<Switch>(R.id.swHeadshot)
        val swAntiBan = view.findViewById<Switch>(R.id.swAntiBan)
        val swCrosshair = view.findViewById<Switch>(R.id.swCrosshair)

        panelParams?.let { attachDrag(header, view, it) }

        fun bindSwitch(id: Int, key: String, onChecked: (() -> Unit)? = null) {
            view.findViewById<Switch>(id).setOnCheckedChangeListener { _, checked ->
                if (!updatingUi) {
                    Engine.toggle(key, checked)
                    onChecked?.invoke()
                }
            }
        }

        bindSwitch(R.id.swNoRecoil, "noRecoil")
        bindSwitch(R.id.swUnlimitedAmmo, "unlimitedAmmo")
        bindSwitch(R.id.swEspBox, "espBox")
        bindSwitch(R.id.swEspLine, "espLine")
        bindSwitch(R.id.swEspHealth, "espHealth")
        bindSwitch(R.id.swTeleport, "teleport")
        bindSwitch(R.id.swAutoFire, "autoFire") {
            if (AutoFireService.instance == null) {
                try {
                    startActivity(
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: Throwable) {
                }
                Engine.note("AUTO-FIRE\nEnable FF India Panel in Accessibility, then toggle AUTO-FIRE again.")
            }
        }

        close.setOnClickListener { hidePanel() }

        restore.setOnClickListener {
            scope.launch { Engine.restoreAll("MANUAL RESTORE") }
        }

        reset.setOnClickListener { openGuestReset() }

        exit.setOnClickListener {
            scope.launch {
                Engine.restoreAll("PANEL EXIT")
                stopSelf()
            }
        }

        swHeadshot.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) {
                scope.launch { Engine.setHeadshot(checked) }
            }
        }

        swAntiBan.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) {
                scope.launch { Engine.setAntiBan(checked) }
            }
        }

        swCrosshair.setOnCheckedChangeListener { _, checked ->
            if (!updatingUi) {
                Engine.setCrosshair(checked)
            }
        }
    }

    private fun openGuestReset() {
        val pkg = Root.GAME_PACKAGES.firstOrNull { pkg ->
            try {
                packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: Throwable) {
                false
            }
        } ?: Root.GAME_PACKAGES.first()
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$pkg")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(intent)
            Engine.note("RESET GUEST\nGame Info → Storage → Clear Data, then reopen game.")
            Toast.makeText(this, "Storage → Clear Data to reset guest", Toast.LENGTH_LONG).show()
        } catch (_: Throwable) {
            Engine.note("RESET GUEST FAILED\nOpen Settings → Apps → Free Fire India.")
        }
    }

    private fun hidePanel() {
        panel?.let { runCatching { windowManager.removeView(it) } }
        panel = null
        panelParams = null
        showBubble()
    }

    private fun render(state: EngineState) {
        renderCrosshair(state.crosshair)
        renderAutoFire(state.autoFire)
        bubble?.findViewById<View>(R.id.bubbleDot)?.setBackgroundResource(
            when {
                state.busy -> R.drawable.bg_dot_warn
                state.patches > 0 || state.crosshair -> R.drawable.bg_dot_on
                else -> R.drawable.bg_dot_off
            }
        )

        val view = panel ?: return
        updatingUi = true
        try {
            val swHeadshot = view.findViewById<Switch>(R.id.swHeadshot)
            val swAntiBan = view.findViewById<Switch>(R.id.swAntiBan)
            val swCrosshair = view.findViewById<Switch>(R.id.swCrosshair)
            val swNoRecoil = view.findViewById<Switch>(R.id.swNoRecoil)
            val swUnlimitedAmmo = view.findViewById<Switch>(R.id.swUnlimitedAmmo)
            val swAutoFire = view.findViewById<Switch>(R.id.swAutoFire)
            val swEspBox = view.findViewById<Switch>(R.id.swEspBox)
            val swEspLine = view.findViewById<Switch>(R.id.swEspLine)
            val swEspHealth = view.findViewById<Switch>(R.id.swEspHealth)
            val swTeleport = view.findViewById<Switch>(R.id.swTeleport)
            val progress = view.findViewById<View>(R.id.panelProgress)
            val statusDot = view.findViewById<View>(R.id.panelStatusDot)
            val statusText = view.findViewById<TextView>(R.id.panelStatusText)
            val pidText = view.findViewById<TextView>(R.id.panelPid)
            val logText = view.findViewById<TextView>(R.id.panelLog)
            val restore = view.findViewById<Button>(R.id.btnRestore)
            val reset = view.findViewById<Button>(R.id.btnReset)
            val exit = view.findViewById<Button>(R.id.btnExit)

            swHeadshot.isChecked = state.headshot
            swAntiBan.isChecked = state.antiBan
            swCrosshair.isChecked = state.crosshair
            swNoRecoil.isChecked = state.noRecoil
            swUnlimitedAmmo.isChecked = state.unlimitedAmmo
            swAutoFire.isChecked = state.autoFire
            swEspBox.isChecked = state.espBox
            swEspLine.isChecked = state.espLine
            swEspHealth.isChecked = state.espHealth
            swTeleport.isChecked = state.teleport
            swHeadshot.isEnabled = !state.busy
            swAntiBan.isEnabled = !state.busy
            swCrosshair.isEnabled = !state.busy
            swNoRecoil.isEnabled = !state.busy
            swUnlimitedAmmo.isEnabled = !state.busy
            swAutoFire.isEnabled = !state.busy
            swEspBox.isEnabled = !state.busy
            swEspLine.isEnabled = !state.busy
            swEspHealth.isEnabled = !state.busy
            swTeleport.isEnabled = !state.busy

            if (state.busy && state.progress >= 0) {
                progress.visibility = View.VISIBLE
                (progress as? android.widget.ProgressBar)?.progress = state.progress
            } else {
                progress.visibility = View.GONE
            }

            statusDot.setBackgroundResource(
                when {
                    state.busy -> R.drawable.bg_dot_warn
                    state.headshot || state.antiBan -> R.drawable.bg_dot_on
                    else -> R.drawable.bg_dot_off
                }
            )
            statusText.text = when {
                state.busy -> "WORKING"
                state.headshot || state.antiBan -> "PATCHED"
                !state.rooted -> "ROOTLESS"
                else -> "READY"
            }
            pidText.text = "PID ${if (state.pid > 0) state.pid else "--"}  •  ${state.patches} PATCHES"
            logText.text = state.message

            restore.isEnabled = state.patches > 0 && !state.busy
            reset.isEnabled = !state.busy
            exit.isEnabled = !state.busy
        } catch (t: Throwable) {
            Log.w("FFPanel", "render failed", t)
        } finally {
            updatingUi = false
        }
    }

    private fun renderCrosshair(on: Boolean) {
        try {
            if (on) {
                if (crosshairView != null || !Settings.canDrawOverlays(this)) return
                val size = dp(52)
                val view = ImageView(this)
                view.setImageResource(R.drawable.ic_crosshair)
                view.scaleType = ImageView.ScaleType.FIT_CENTER
                val params = WindowManager.LayoutParams(
                    size,
                    size,
                    TYPE,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.CENTER
                }
                windowManager.addView(view, params)
                crosshairView = view
            } else {
                crosshairView?.let { runCatching { windowManager.removeView(it) } }
                crosshairView = null
            }
        } catch (t: Throwable) {
            crosshairView = null
            Log.w("FFPanel", "Crosshair failed", t)
        }
    }

    private fun renderAutoFire(on: Boolean) {
        try {
            if (on) {
                if (fireTargetView == null && Settings.canDrawOverlays(this)) {
                    val size = dp(62)
                    val screen = screenSize()
                    val target = TextView(this).apply {
                        text = "FIRE"
                        gravity = Gravity.CENTER
                        setTextColor(0xFF061009.toInt())
                        textSize = 12f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setBackgroundResource(R.drawable.bg_bubble)
                    }
                    val params = WindowManager.LayoutParams(
                        size,
                        size,
                        TYPE,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = (screen.x - size - dp(18)).coerceAtLeast(0)
                        y = (screen.y * 0.62f).toInt()
                    }
                    attachDrag(target, target, params)
                    windowManager.addView(target, params)
                    fireTargetView = target
                    fireTargetParams = params

                    scope.launch {
                        delay(3500)
                        val v = fireTargetView ?: return@launch
                        val p = fireTargetParams ?: return@launch
                        p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        v.alpha = 0.28f
                        runCatching { windowManager.updateViewLayout(v, p) }
                        Engine.note("AUTO-FIRE ACTIVE\nTapping placed fire point. Toggle OFF to stop.")
                    }
                }
                if (autoFireJob?.isActive != true) {
                    autoFireJob = scope.launch {
                        val half = dp(62) / 2f
                        while (isActive) {
                            val svc = AutoFireService.instance
                            val p = fireTargetParams
                            if (svc != null && p != null) {
                                svc.tap(p.x + half, p.y + half)
                            }
                            delay(70)
                        }
                    }
                }
            } else {
                autoFireJob?.cancel()
                autoFireJob = null
                fireTargetView?.let { runCatching { windowManager.removeView(it) } }
                fireTargetView = null
                fireTargetParams = null
            }
        } catch (t: Throwable) {
            Log.w("FFPanel", "AutoFire failed", t)
        }
    }

    // ------------------------------------------------------------------ drag

    private fun attachDrag(
        touchView: View,
        moveView: View,
        params: WindowManager.LayoutParams,
        onTap: (() -> Unit)? = null
    ) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        touchView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    moved = false
                    touchView.isPressed = true
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        clamp(moveView, params)
                        runCatching { windowManager.updateViewLayout(moveView, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    touchView.isPressed = false
                    if (!moved) onTap?.invoke()
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    touchView.isPressed = false
                    true
                }

                else -> false
            }
        }
    }

    private fun clamp(view: View, params: WindowManager.LayoutParams) {
        val screen = screenSize()
        val width = if (view.width > 0) view.width else dp(64)
        val height = if (view.height > 0) view.height else dp(64)
        params.x = params.x.coerceIn(0, maxOf(0, screen.x - width))
        params.y = params.y.coerceIn(0, maxOf(0, screen.y - height))
    }

    private fun reposition() {
        val screen = screenSize()
        bubble?.let { view ->
            bubbleParams?.let { params ->
                params.x = params.x.coerceIn(0, maxOf(0, screen.x - view.width))
                params.y = params.y.coerceIn(0, maxOf(0, screen.y - view.height))
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }
        panel?.let { view ->
            panelParams?.let { params ->
                params.x = ((screen.x - view.width) / 2).coerceAtLeast(0)
                params.y = ((screen.y - view.height) / 2).coerceAtLeast(0)
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }
    }

    private fun removeViews() {
        panel?.let { runCatching { windowManager.removeView(it) } }
        panel = null
        panelParams = null
        bubble?.let { runCatching { windowManager.removeView(it) } }
        bubble = null
        bubbleParams = null
        crosshairView?.let { runCatching { windowManager.removeView(it) } }
        crosshairView = null
        autoFireJob?.cancel()
        autoFireJob = null
        fireTargetView?.let { runCatching { windowManager.removeView(it) } }
        fireTargetView = null
        fireTargetParams = null
    }

    private fun screenSize(): Point {
        return if (Build.VERSION.SDK_INT >= 30) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Point(bounds.width(), bounds.height())
        } else {
            val point = Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(point)
            point
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
