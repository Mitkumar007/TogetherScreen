package com.togetherscreen.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat

class ScreenShareService : Service() {

    private var windowManager: WindowManager? = null
    private var teachingOverlayView: TeachingOverlayView? = null
    private var floatingPillView: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CALL -> {
                promoteForeground(includeMediaProjection = false, statusText = "Voice session active")
            }
            ACTION_START_SCREEN_SHARE -> {
                promoteForeground(includeMediaProjection = true, statusText = "Sharing your screen with partner")
                showOverlayIfPermitted()
                onForegroundProjectionReady?.invoke()
                onForegroundProjectionReady = null
            }
            ACTION_STOP_SCREEN_SHARE -> {
                removeOverlays()
                promoteForeground(includeMediaProjection = false, statusText = "Voice session active")
            }
            ACTION_STOP_ALL -> {
                removeOverlays()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun promoteForeground(includeMediaProjection: Boolean, statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (includeMediaProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_screen_share)
            .setContentTitle("TogetherScreen")
            .setContentText(contentText)
            .setOngoing(true)
            .setContentIntent(openPending)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "TogetherScreen Live Session",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    fun showOverlayIfPermitted() {
        if (!Settings.canDrawOverlays(this)) return
        val wm = windowManager ?: return

        if (teachingOverlayView == null) {
            val canvasView = TeachingOverlayView(this).apply {
                interactionEnabled = false
            }
            val canvasParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            wm.addView(canvasView, canvasParams)
            teachingOverlayView = canvasView
        }

        if (floatingPillView == null) {
            val pill = LayoutInflater.from(this).inflate(R.layout.overlay_floating_pill, null)
            val pillParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = 24
                y = 140
            }

            pill.findViewById<TextView>(R.id.btnOverlayClear).setOnClickListener {
                teachingOverlayView?.clearAll()
                onStopOrClearListener?.onOverlayClearRequested()
            }
            pill.findViewById<TextView>(R.id.btnOverlayStop).setOnClickListener {
                onStopOrClearListener?.onOverlayStopShareRequested()
            }

            // Allow dragging the floating pill around so it never blocks a button
            pill.setOnTouchListener(object : View.OnTouchListener {
                private var startX = 0
                private var startY = 0
                private var touchStartX = 0f
                private var touchStartY = 0f

                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            startX = pillParams.x
                            startY = pillParams.y
                            touchStartX = event.rawX
                            touchStartY = event.rawY
                            return false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (touchStartX - event.rawX).toInt()
                            val dy = (event.rawY - touchStartY).toInt()
                            pillParams.x = startX + dx
                            pillParams.y = startY + dy
                            wm.updateViewLayout(pill, pillParams)
                            return true
                        }
                    }
                    return false
                }
            })

            wm.addView(pill, pillParams)
            floatingPillView = pill
        }
    }

    fun removeOverlays() {
        val wm = windowManager ?: return
        teachingOverlayView?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        teachingOverlayView = null

        floatingPillView?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        floatingPillView = null
    }

    fun onRemoteDrawPoint(phase: String, normX: Float, normY: Float) {
        teachingOverlayView?.addRemoteDrawPoint(phase, normX, normY)
    }

    fun onRemoteTapPulse(normX: Float, normY: Float) {
        teachingOverlayView?.addTapPulse(normX, normY)
    }

    fun onClearDrawings() {
        teachingOverlayView?.clearAll()
    }

    override fun onDestroy() {
        removeOverlays()
        instance = null
        super.onDestroy()
    }

    interface OverlayActionListener {
        fun onOverlayStopShareRequested()
        fun onOverlayClearRequested()
    }

    companion object {
        private const val CHANNEL_ID = "togetherscreen_session"
        private const val NOTIFICATION_ID = 1042

        const val ACTION_START_CALL = "com.togetherscreen.START_CALL"
        const val ACTION_START_SCREEN_SHARE = "com.togetherscreen.START_SCREEN_SHARE"
        const val ACTION_STOP_SCREEN_SHARE = "com.togetherscreen.STOP_SCREEN_SHARE"
        const val ACTION_STOP_ALL = "com.togetherscreen.STOP_ALL"

        @Volatile
        var instance: ScreenShareService? = null

        @Volatile
        var onStopOrClearListener: OverlayActionListener? = null

        @Volatile
        var onForegroundProjectionReady: (() -> Unit)? = null
    }
}
