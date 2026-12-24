package io.github.xort486max.momenttimer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * 집중 모드 앱 잠금 서비스 (v0.29)
 * - UsageStatsManager 로 지금 화면에 열린 앱(포그라운드)을 확인한다. 사용 기록 데이터는 기기 안에서만 사용하고
 *   어디에도 저장·전송하지 않는다(마지막으로 본 패키지 이름만 메모리에 둔다).
 * - 사용자가 고른 '잠글 앱'이 열려 있으면 SYSTEM_ALERT_WINDOW 오버레이로 남은 시간 + 돌아가기 + 비상 해제를 띄운다.
 * - 타이머가 끝나거나(endsAt 경과) JS가 updateLock(false)를 보내면(일시정지·종료·초기화) 서비스가 즉시 멈춘다.
 * - 전화·문자·설정·모멘트타이머·긴급전화는 화이트리스트로 절대 차단하지 않는다.
 */
class AppLockService : Service() {

    companion object {
        private const val CHANNEL_ID = "moment_app_lock"
        private const val NOTIF_ID = 2901
        private const val POLL_MS = 300L

        fun sync(ctx: Context, shouldRun: Boolean) {
            val intent = Intent(ctx, AppLockService::class.java)
            if (shouldRun) {
                try {
                    ContextCompat.startForegroundService(ctx, intent)
                } catch (_: Exception) {
                    // Android 12+ 백그라운드 시작 제한 등 — 앱이 다시 앞으로 오면 JS가 다시 켠다
                }
            } else {
                try {
                    ctx.stopService(intent)
                } catch (_: Exception) {
                }
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var remainingView: TextView? = null
    private var blockedSet: Set<String> = emptySet()
    private var endsAt: Long = 0L
    private var lastForeground: String? = null
    private var running = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                pollOnce()
            } catch (_: Exception) {
            }
            handler.postDelayed(this, POLL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val active = AppLockStore.isActive(this)
        val hasPerms = AppLockStore.hasUsagePermission(this) && Settings.canDrawOverlays(this)
        blockedSet = AppLockStore.blocked(this)
        if (!active || !hasPerms || blockedSet.isEmpty() || AppLockStore.isEmergencyOff(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        endsAt = AppLockStore.endsAt(this)
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!running) {
            running = true
            handler.post(pollRunnable)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacks(pollRunnable)
        hideOverlay()
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "집중 모드 앱 잠금", NotificationManager.IMPORTANCE_LOW)
        ch.description = "집중 타이머가 도는 동안 앱 잠금이 켜져 있음을 알려요"
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_lock)
            .setContentTitle("집중 중 · 앱 잠금 켜짐")
            .setContentText("모멘트타이머로 돌아가면 잠금과 남은 시간을 볼 수 있어요")
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    /** 최근 2.5초 사용 이벤트에서 마지막으로 화면에 올라온 앱 패키지를 찾는다 (기기 안에서만 사용) */
    private fun foregroundPackage(): String? {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val events = usm.queryEvents(now - 2500L, now) ?: return null
        val e = UsageEvents.Event()
        var last: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            @Suppress("DEPRECATION")
            if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                last = e.packageName
            }
        }
        return last
    }

    private fun pollOnce() {
        if (AppLockStore.isEmergencyOff(this) || !AppLockStore.isActive(this)) {
            stopSelf()
            return
        }
        if (endsAt > 0L && System.currentTimeMillis() >= endsAt) {
            stopSelf()
            return
        }
        if (!Settings.canDrawOverlays(this) || !AppLockStore.hasUsagePermission(this)) {
            stopSelf()
            return
        }
        val fg = foregroundPackage()
        if (fg != null) lastForeground = fg
        val target = lastForeground
        val block = target != null && blockedSet.contains(target) && !AppLockStore.isWhitelisted(this, target)
        if (block) showOverlay(target) else hideOverlay()
        updateRemaining()
    }

    private fun remainingText(): String {
        if (endsAt <= 0L) return "자유 스톱워치 집중 중"
        val left = (endsAt - System.currentTimeMillis()).coerceAtLeast(0L)
        val totalSec = (left + 999L) / 1000L
        val m = totalSec / 60L
        val s = totalSec % 60L
        return String.format("남은 시간 %02d:%02d", m, s)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun showOverlay(pkg: String) {
        if (overlayView != null) return
        if (!Settings.canDrawOverlays(this)) return
        val wm = windowManager ?: return

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.gravity = Gravity.CENTER
        root.setBackgroundColor(Color.parseColor("#F20A0A12"))
        root.setPadding(dp(28), dp(40), dp(28), dp(40))

        val icon = TextView(this)
        icon.text = "🔒"
        icon.textSize = 44f
        icon.gravity = Gravity.CENTER
        root.addView(icon)

        val title = TextView(this)
        title.text = "집중 중이에요"
        title.textSize = 26f
        title.typeface = Typeface.DEFAULT_BOLD
        title.setTextColor(Color.parseColor("#F3F0F8"))
        title.gravity = Gravity.CENTER
        val tp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        tp.topMargin = dp(10)
        root.addView(title, tp)

        val rem = TextView(this)
        rem.text = remainingText()
        rem.textSize = 34f
        rem.typeface = Typeface.DEFAULT_BOLD
        rem.setTextColor(Color.parseColor("#C98BFF"))
        rem.gravity = Gravity.CENTER
        val rp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        rp.topMargin = dp(10)
        root.addView(rem, rp)
        remainingView = rem

        val sub = TextView(this)
        sub.text = "다른 앱은 잠시 내려두고, 지금 집중에만 집중해요."
        sub.textSize = 14f
        sub.setTextColor(Color.parseColor("#B8B2C8"))
        sub.gravity = Gravity.CENTER
        val sp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        sp.topMargin = dp(8)
        root.addView(sub, sp)

        val back = Button(this)
        back.text = "모멘트타이머로 돌아가기"
        back.textSize = 16f
        back.setTypeface(Typeface.DEFAULT_BOLD)
        back.setTextColor(Color.parseColor("#0A0A12"))
        back.setBackgroundColor(Color.parseColor("#8FB8FF"))
        val bp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        bp.topMargin = dp(28)
        root.addView(back, bp)
        back.setOnClickListener {
            hideOverlay()
            lastForeground = null
            val i = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            try {
                startActivity(i)
            } catch (_: Exception) {
            }
        }

        val off = Button(this)
        off.text = "잠금 강제 끄기 (비상 해제)"
        off.textSize = 13f
        off.setTextColor(Color.parseColor("#FFB3B3"))
        off.setBackgroundColor(Color.TRANSPARENT)
        val op = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        op.topMargin = dp(10)
        root.addView(off, op)
        off.setOnClickListener {
            AppLockStore.setEmergencyOff(this)
            AppLockStore.save(this, false, 0L, emptyList())
            hideOverlay()
            stopSelf()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.CENTER
        try {
            wm.addView(root, params)
            overlayView = root
        } catch (_: Exception) {
            overlayView = null
        }
    }

    private fun hideOverlay() {
        val v = overlayView ?: return
        try {
            windowManager?.removeView(v)
        } catch (_: Exception) {
        }
        overlayView = null
        remainingView = null
    }

    private fun updateRemaining() {
        remainingView?.let { it.text = remainingText() }
    }
}
