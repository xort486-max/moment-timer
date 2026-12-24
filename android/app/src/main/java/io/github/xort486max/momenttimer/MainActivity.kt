package io.github.xort486max.momenttimer

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject

/**
 * 모멘트타이머 Android 앱 (v0.32)
 * - 저장소의 index.html·privacy.html 등을 assets/www 에 내장해 WebViewAssetLoader
 *   (https://appassets.androidplatform.net/assets/www/) 로 연다 → 웹 버전과 같은 출처·localStorage·서비스워커.
 * - 웹 앱에는 window.MomentAndroid 브리지만 더한다:
 *   checkPermissions / openUsageAccessSettings / openOverlaySettings / getLaunchableApps / updateLock
 * - v0.31: 앱을 처음 열었을 때 사용 정보 접근(PACKAGE_USAGE_STATS) 또는 다른 앱 위에 표시(SYSTEM_ALERT_WINDOW)
 *   권한이 꺼져 있으면 네이티브 AlertDialog 로 바로 안내하고 각 설정 화면으로 이동한다.
 *   설정 화면에서 돌아오면(onResume) 상태를 다시 확인하며, "나중에"를 누르면 이 실행 세션에서는 다시 띄우지 않는다.
 * - v0.31: 오버레이의 '비상 해제' 버튼을 없앴다. 타이머를 일시정지하면 즉시 풀리고 다시 시작하면 즉시 잠긴다.
 * - v0.32: 앱 잠금 온/오프 토글을 없앴다. 잠글 앱을 1개 이상 고르고 두 권한을 허용하면 집중 타이머 시작·재개 시 자동으로 잠긴다.
 * - getLaunchableApps 의 각 항목은 {pkg, label, category} — category 는 ApplicationInfo.category(API 26+) 정수값
 *   (0 게임·1 오디오·2 비디오·4 소셜, 정의 없음은 -1). JS가 이 값과 패키지명/앱 이름 키워드로 카테고리를 나눈다.
 * - 앱 잠금은 AppLockService(UsageStatsManager + SYSTEM_ALERT_WINDOW 오버레이)가 담당한다.
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private val uiHandler = Handler(Looper.getMainLooper())
    private var permDialog: AlertDialog? = null
    private var permDialogDismissed = false   // "나중에" → 이 실행 세션에서는 자동으로 다시 띄우지 않음 (v0.31)
    private var awaitingPermReturn = false    // 설정 화면을 열고 돌아오는 중 (v0.31)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this)
        webView.setBackgroundColor(0xFF0A0A12.toInt())
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.allowFileAccess = false
        s.allowContentAccess = false
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.mediaPlaybackRequiresUserGesture = true
        s.userAgentString = s.userAgentString + " MomentTimerAndroid/0.32"

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                val host = url.host ?: ""
                if (host == "appassets.androidplatform.net") return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this@MainActivity, "열 수 없는 링크예요", Toast.LENGTH_SHORT).show()
                }
                return true
            }
        }

        webView.addJavascriptInterface(MomentBridge(this), "MomentAndroid")
        setContentView(webView)
        webView.loadUrl("https://appassets.androidplatform.net/assets/www/index.html")

        // v0.31: 앱을 처음 열면 권한이 꺼져 있을 때 바로 안내 다이얼로그를 띄운다
        webView.postDelayed({ maybeShowPermissionDialog(false) }, 600L)
    }

    /** 설정 화면에서 돌아오면 권한 상태를 즉시 갱신하고, 아직 남은 권한이 있으면 다시 안내한다 (v0.31) */
    override fun onResume() {
        super.onResume()
        if (awaitingPermReturn) {
            awaitingPermReturn = false
            webView.postDelayed({ maybeShowPermissionDialog(true) }, 300L)
        }
        if (::webView.isInitialized) {
            webView.post {
                try {
                    webView.evaluateJavascript(
                        "(function(){try{if(typeof appLockOnResume==='function')appLockOnResume();}catch(e){}})();",
                        null
                    )
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun missingPermissions(): List<String> {
        val out = ArrayList<String>()
        if (!AppLockStore.hasUsagePermission(this)) out.add("usage")
        if (!Settings.canDrawOverlays(this)) out.add("overlay")
        return out
    }

    /** 사용 정보 접근 / 다른 앱 위에 표시 권한 안내 다이얼로그 (v0.31) */
    private fun maybeShowPermissionDialog(fromSettings: Boolean) {
        if (permDialogDismissed || isFinishing) return
        val missing = missingPermissions()
        if (missing.isEmpty()) {
            try {
                permDialog?.dismiss()
            } catch (_: Exception) {
            }
            permDialog = null
            return
        }
        if (permDialog?.isShowing == true) return
        val needUsage = missing.contains("usage")
        val needOverlay = missing.contains("overlay")
        val msg = when {
            needUsage && needOverlay ->
                "집중 중 다른 앱을 잠그려면 두 가지 권한이 필요해요.\n\n" +
                    "① 사용 정보 접근 — 지금 열린 앱 확인\n" +
                    "② 다른 앱 위에 표시 — 잠금 안내 화면 표시\n\n" +
                    "각 설정 화면에서 모멘트타이머를 찾아 허용해 주세요."
            needUsage ->
                "집중 중 다른 앱을 잠그려면 ‘사용 정보 접근’ 권한이 필요해요.\n" +
                    "설정 화면에서 모멘트타이머를 찾아 허용해 주세요."
            else ->
                "집중 중 다른 앱 위에 잠금 안내를 띄우려면 ‘다른 앱 위에 표시’ 권한이 필요해요.\n" +
                    "설정 화면에서 모멘트타이머를 허용해 주세요."
        }
        val builder = AlertDialog.Builder(this)
            .setTitle("앱 잠금 권한을 허용해 주세요")
            .setMessage(msg)
            .setNegativeButton("나중에") { d, _ ->
                permDialogDismissed = true
                d.dismiss()
            }
            .setOnCancelListener {
                permDialogDismissed = true
                permDialog = null
            }
        if (needUsage) {
            builder.setPositiveButton("사용 정보 접근 설정 열기") { _, _ ->
                awaitingPermReturn = true
                openUsageAccessSettings()
            }
        } else {
            builder.setPositiveButton("다른 앱 위에 표시 설정 열기") { _, _ ->
                awaitingPermReturn = true
                openOverlaySettings()
            }
        }
        if (needUsage && needOverlay) {
            builder.setNeutralButton("다른 앱 위에 표시 설정 열기") { _, _ ->
                awaitingPermReturn = true
                openOverlaySettings()
            }
        }
        val dlg = builder.create()
        dlg.setOnDismissListener { if (permDialog === dlg) permDialog = null }
        permDialog = dlg
        try {
            dlg.show()
        } catch (_: Exception) {
            permDialog = null
        }
    }

    private fun openUsageAccessSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun openOverlaySettings() {
        try {
            val i = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + packageName)
            )
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        try {
            permDialog?.dismiss()
        } catch (_: Exception) {
        }
        permDialog = null
        uiHandler.removeCallbacksAndMessages(null)
        if (::webView.isInitialized) {
            webView.destroy()
        }
        super.onDestroy()
    }

    inner class MomentBridge(private val activity: MainActivity) {

        @JavascriptInterface
        fun isSupported(): Boolean = true

        /** {"usage": 사용 정보 접근 권한, "overlay": 다른 앱 위에 표시 권한} */
        @JavascriptInterface
        fun checkPermissions(): String {
            val o = JSONObject()
            o.put("usage", AppLockStore.hasUsagePermission(activity))
            o.put("overlay", Settings.canDrawOverlays(activity))
            return o.toString()
        }

        @JavascriptInterface
        fun openUsageAccessSettings() {
            activity.openUsageAccessSettings()
        }

        @JavascriptInterface
        fun openOverlaySettings() {
            activity.openOverlaySettings()
        }

        /** 잠글 앱 후보: 홈 화면 런처에 나타나는 앱 중 화이트리스트(전화·문자·설정·자신·긴급)를 뺀 목록 */
        @JavascriptInterface
        fun getLaunchableApps(): String {
            val arr = JSONArray()
            try {
                val intent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
                val pm = activity.packageManager
                val resolved = pm.queryIntentActivities(intent, 0)
                val seen = HashSet<String>()
                val items = ArrayList<Triple<String, String, Int>>()
                for (ri in resolved) {
                    val pkg = ri.activityInfo?.packageName ?: continue
                    if (seen.contains(pkg)) continue
                    if (AppLockStore.isWhitelisted(activity, pkg)) continue
                    val label = try {
                        ri.loadLabel(pm).toString()
                    } catch (_: Exception) {
                        pkg
                    }
                    // v0.30: ApplicationInfo.category (API 26+, minSdk 26) — 정의 없음은 CATEGORY_UNDEFINED(-1)
                    val category = try {
                        ri.activityInfo?.applicationInfo?.category ?: ApplicationInfo.CATEGORY_UNDEFINED
                    } catch (_: Exception) {
                        ApplicationInfo.CATEGORY_UNDEFINED
                    }
                    seen.add(pkg)
                    items.add(Triple(pkg, label, category))
                }
                items.sortBy { it.second.lowercase() }
                for (item in items) {
                    val o = JSONObject()
                    o.put("pkg", item.first)
                    o.put("label", item.second)
                    o.put("category", item.third)
                    arr.put(o)
                }
            } catch (_: Exception) {
            }
            return arr.toString()
        }

        /**
         * JS의 renderClock → appLockSync 가 상태 변화 때만 호출한다.
         * active=true 이면 잠금 시작(또는 갱신), false 이면 즉시 해제.
         * endsAtMs: 카운트다운 종료 시각(epoch ms), 자유 스톱워치는 0.
         * v0.31: 비상 해제 플래그를 없앴다 — 일시정지→false(즉시 해제), 재개→true(즉시 잠금).
         * v0.32: JS는 토글 없이 집중 타이머 시작·재개 때마다 active=true 를 보낸다(잠글 앱 0개·권한 없음이면 false).
         */
        @JavascriptInterface
        fun updateLock(active: Boolean, endsAtMs: Long, blockedCsv: String) {
            val requested = blockedCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val blocked = AppLockStore.filterBlocked(activity, requested)
            val canRun = active && blocked.isNotEmpty() &&
                AppLockStore.hasUsagePermission(activity) &&
                Settings.canDrawOverlays(activity)
            AppLockStore.save(
                activity,
                canRun,
                if (canRun) endsAtMs else 0L,
                if (canRun) blocked else emptyList()
            )
            AppLockService.sync(activity, canRun)
        }
    }
}
