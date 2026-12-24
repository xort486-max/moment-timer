package io.github.xort486max.momenttimer

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.Telephony
import android.telecom.TelecomManager

/**
 * 앱 잠금 설정 저장소 (기기 전용 — 서버로 보내지 않는다).
 * - active/endsAt/blocked: 잠금이 켜져 있는 동안의 상태
 * - blocked 목록과 켜짐 여부는 기기 SharedPreferences 에만 저장
 */
object AppLockStore {
    private const val PREFS = "moment_app_lock"
    private const val KEY_ACTIVE = "active"
    private const val KEY_ENDS_AT = "ends_at"
    private const val KEY_BLOCKED = "blocked"
    private const val KEY_EMERGENCY = "emergency_off"

    // 전화 · 문자 · 설정 · 긴급전화 · 시스템 UI 는 절대 차단하지 않는다 (고정 화이트리스트)
    private val FIXED_WHITELIST = setOf(
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.phone",
        "com.samsung.android.incallui",
        "com.android.server.telecom",
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.android.settings",
        "com.android.systemui",
        "com.android.emergency",
        "com.samsung.android.emergency",
        "com.google.android.apps.safetyhub",
        "android"
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 사용 정보 접근 권한(UsageStatsManager)이 켜져 있는지 */
    fun hasUsagePermission(ctx: Context): Boolean {
        return try {
            val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val mode: Int = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    /** 절대 차단할 수 없는 앱인지 (모멘트타이머 자신 · 전화 · 문자 · 설정 · 긴급전화 · 시스템 UI) */
    fun isWhitelisted(ctx: Context, pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return true
        if (pkg == ctx.packageName) return true
        if (FIXED_WHITELIST.contains(pkg)) return true
        try {
            val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
            val dialer = tm?.defaultDialerPackage
            if (!dialer.isNullOrEmpty() && pkg == dialer) return true
        } catch (_: Exception) {
        }
        try {
            val sms = Telephony.Sms.getDefaultSmsPackage(ctx)
            if (!sms.isNullOrEmpty() && pkg == sms) return true
        } catch (_: Exception) {
        }
        return false
    }

    fun filterBlocked(ctx: Context, pkgs: List<String>): List<String> {
        return pkgs.map { it.trim() }
            .filter { it.isNotEmpty() && !isWhitelisted(ctx, it) }
            .distinct()
    }

    fun save(ctx: Context, active: Boolean, endsAtMs: Long, blocked: List<String>) {
        prefs(ctx).edit()
            .putBoolean(KEY_ACTIVE, active)
            .putLong(KEY_ENDS_AT, endsAtMs)
            .putString(KEY_BLOCKED, blocked.joinToString(","))
            .apply()
    }

    fun isActive(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ACTIVE, false)

    fun endsAt(ctx: Context): Long = prefs(ctx).getLong(KEY_ENDS_AT, 0L)

    fun blocked(ctx: Context): Set<String> {
        val raw = prefs(ctx).getString(KEY_BLOCKED, "") ?: ""
        if (raw.isEmpty()) return emptySet()
        return raw.split(",").filter { it.isNotBlank() }.toSet()
    }

    /** 오버레이의 '잠금 강제 끄기(비상 해제)' — 앱으로 돌아오면 JS가 이 값을 읽어 토글을 끈다 */
    fun setEmergencyOff(ctx: Context) {
        prefs(ctx).edit().putBoolean(KEY_EMERGENCY, true).apply()
    }

    fun isEmergencyOff(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_EMERGENCY, false)

    fun consumeEmergencyOff(ctx: Context): Boolean {
        val v = isEmergencyOff(ctx)
        if (v) prefs(ctx).edit().putBoolean(KEY_EMERGENCY, false).apply()
        return v
    }
}
