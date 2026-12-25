package io.github.xort486max.momenttimer

import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.provider.Telephony
import android.telecom.TelecomManager

/**
 * 앱 잠금 설정 저장소 (기기 전용 — 서버로 보내지 않는다).
 * - active/endsAt/blocked: 잠금이 켜져 있는 동안의 상태 (blocked 는 잠금이 켜져 있을 때만 기록)
 * - v0.34: locked_apps — 사용자가 고른 '잠글 앱' 목록. 이 목록의 단일 진실 원천(SSOT)이다.
 *   - 잠금이 꺼질 때(active=false)는 절대 이 목록을 덮어쓰지 않는다.
 *   - 빈 목록은 사용자가 명시적으로 '모두 해제'한 경우(explicit=true)에만 저장한다.
 *   - 모든 저장은 apply() 대신 commit() 으로 디스크에 즉시 기록한다(강제 종료·스와이프 종료에도 유실 없음).
 * - v0.31: 오버레이의 '비상 해제' 플래그를 없앴다. 잠금은 타이머 일시정지·종료·초기화로만 풀린다.
 */
object AppLockStore {
    private const val PREFS = "moment_app_lock"
    private const val KEY_ACTIVE = "active"
    private const val KEY_ENDS_AT = "ends_at"
    private const val KEY_BLOCKED = "blocked"
    private const val KEY_LOCKED = "locked_apps"   // v0.34: 사용자가 고른 잠글 앱 목록 (JSON 아님 · 쉼표로 구분된 패키지명)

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

    /** 잠금 실행 상태 저장 — v0.34: commit() 으로 즉시 디스크에 기록하고, 잠금이 꺼질 때 '잠글 앱' 저장 목록은 건드리지 않는다 */
    fun save(ctx: Context, active: Boolean, endsAtMs: Long, blocked: List<String>) {
        val e = prefs(ctx).edit()
            .putBoolean(KEY_ACTIVE, active)
            .putLong(KEY_ENDS_AT, endsAtMs)
        if (active) e.putString(KEY_BLOCKED, blocked.joinToString(",")) else e.remove(KEY_BLOCKED)
        e.commit()
    }

    /**
     * v0.34: 사용자가 고른 '잠글 앱' 목록을 SharedPreferences 에 즉시(commit) 저장한다 — 단일 진실 원천.
     * @param explicit 사용자가 '저장' / '모두 해제'를 직접 누른 경우에만 true. 빈 목록은 explicit=true 일 때만 저장한다.
     */
    fun saveLocked(ctx: Context, pkgs: List<String>, explicit: Boolean): Boolean {
        val clean = filterBlocked(ctx, pkgs)
        if (clean.isEmpty() && !explicit) return false   // 초기화·빈 상태 덮어쓰기 방지
        return prefs(ctx).edit().putString(KEY_LOCKED, clean.joinToString(",")).commit()
    }

    /** v0.34: 기기에 저장된 '잠글 앱' 목록 — 읽을 때마다 새 불변 List 로 돌려준다 */
    fun lockedApps(ctx: Context): List<String> {
        val raw = prefs(ctx).getString(KEY_LOCKED, "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return raw.split(",").map { it.trim() }
            .filter { it.isNotEmpty() && !isWhitelisted(ctx, it) }
            .distinct()
    }

    fun isActive(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ACTIVE, false)

    fun endsAt(ctx: Context): Long = prefs(ctx).getLong(KEY_ENDS_AT, 0L)

    fun blocked(ctx: Context): Set<String> {
        val raw = prefs(ctx).getString(KEY_BLOCKED, "") ?: ""
        if (raw.isEmpty()) return emptySet()
        return raw.split(",").filter { it.isNotBlank() }.toSet()
    }
}
