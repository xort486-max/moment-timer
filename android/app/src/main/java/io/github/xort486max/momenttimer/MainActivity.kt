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
import androidx.browser.customtabs.CustomTabsIntent
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * 모멘트타이머 Android 앱 (v0.34)
 * - 저장소의 index.html·privacy.html 등을 assets/www 에 내장해 WebViewAssetLoader
 *   (https://appassets.androidplatform.net/assets/www/) 로 연다 → 웹 버전과 같은 출처·localStorage·서비스워커.
 * - 웹 앱에는 window.MomentAndroid 브리지만 더한다:
 *   checkPermissions / openUsageAccessSettings / openOverlaySettings / getLaunchableApps / updateLock / startOAuth /
 *   getLockedApps / setLockedApps (v0.34)
 * - v0.31: 앱을 처음 열었을 때 사용 정보 접근(PACKAGE_USAGE_STATS) 또는 다른 앱 위에 표시(SYSTEM_ALERT_WINDOW)
 *   권한이 꺼져 있으면 네이티브 AlertDialog 로 바로 안내하고 각 설정 화면으로 이동한다.
 *   설정 화면에서 돌아오면(onResume) 상태를 다시 확인하며, "나중에"를 누르면 이 실행 세션에서는 다시 띄우지 않는다.
 * - v0.31: 오버레이의 '비상 해제' 버튼을 없앴다. 타이머를 일시정지하면 즉시 풀리고 다시 시작하면 즉시 잠긴다.
 * - v0.32: 앱 잠금 온/오프 토글을 없앴다. 잠글 앱을 1개 이상 고르고 두 권한을 허용하면 집중 타이머 시작·재개 시 자동으로 잠긴다.
 * - v0.33: 독립 앱 Google 로그인 복귀 — WebView 안에서 Google 페이지로 이동하지 않고, JS 브리지 startOAuth(url)로
 *   시스템 브라우저(Custom Tabs)를 연다. Supabase 가 momenttimer://auth-callback 딥링크로 리디렉트하면
 *   Android 가 이 액티비티를 다시 열고(onCreate · onNewIntent) 토큰을 window.__momentAuthCallback(JSON) 으로
 *   내장 WebView 에 넘겨 앱 안의 세션을 만든다. WebView 는 내장 assets/www 만 로드하며
 *   xort486-max.github.io/moment-timer 웹 사이트로는 절대 이동하지 않는다(인증 파라미터가 붙어 있으면 토큰만 추출).
 *   토큰은 로그·토스트·URL 히스토리에 남기지 않는다.
 * - v0.34: '잠글 앱' 저장 버그 수정 — AppLockStore(SharedPreferences · commit())를 단일 진실 원천으로 두고
 *   getLockedApps()/setLockedApps(csv, explicit) 브리지를 더했다. updateLock(active=false, 0, "") 는
 *   더 이상 저장된 잠글 앱 목록을 지우지 않는다. 빈 목록은 explicit=true('모두 해제')일 때만 저장된다.
 * - getLaunchableApps 의 각 항목은 {pkg, label, category} — category 는 ApplicationInfo.category(API 26+) 정수값
 *   (0 게임·1 오디오·2 비디오·4 소셜, 정의 없음은 -1). JS가 이 값과 패키지명/앱 이름 키워드로 카테고리를 나눈다.
 * - 앱 잠금은 AppLockService(UsageStatsManager + SYSTEM_ALERT_WINDOW 오버레이)가 담당한다.
 */
class MainActivity : Activity() {

    companion object {
        private const val SUPABASE_HOST = "wptiyxgzplntbhyhcimy.supabase.co"
        private const val AUTH_SCHEME = "momenttimer"
        private const val AUTH_HOST = "auth-callback"
        private const val MOMENT_SITE_HOST = "xort486-max.github.io"
        private const val MOMENT_SITE_PATH = "/moment-timer"
    }

    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private val uiHandler = Handler(Looper.getMainLooper())
    private var permDialog: AlertDialog? = null
    private var permDialogDismissed = false   // "나중에" → 이 실행 세션에서는 자동으로 다시 띄우지 않음 (v0.31)
    private var awaitingPermReturn = false    // 설정 화면을 열고 돌아오는 중 (v0.31)
    private var pageReady = false             // 내장 index.html 로드 완료 여부 (v0.33)
    private var pendingAuthCallback: String? = null   // 페이지 준비 전에 도착한 딥링크 인증 파라미터 (v0.33)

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
        s.userAgentString = s.userAgentString + " MomentTimerAndroid/0.35"

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                pageReady = false
                super.onPageStarted(view, url, favicon)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                pageReady = true
                // v0.33: 페이지가 준비되기 전에 도착한 딥링크 인증 콜백을 이제 전달한다
                val pending = pendingAuthCallback
                if (pending != null) {
                    pendingAuthCallback = null
                    deliverAuthCallback(pending)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                val scheme = (url.scheme ?: "").lowercase()
                val host = (url.host ?: "").lowercase()
                // 내장 자산(appassets)만 WebView 안에 그대로 로드한다
                if (host == "appassets.androidplatform.net") return false
                // v0.33: 모멘트타이머 웹 사이트로는 절대 WebView를 옮기지 않는다 (독립 앱 유지).
                //        인증 파라미터가 붙어 있으면 토큰만 추출해 앱 세션으로 넘긴다.
                if (isMomentSite(host, url.path ?: "")) {
                    val payload = authPayloadFromUri(url)
                    if (payload != null) deliverAuthCallback(payload)
                    return true
                }
                // v0.33: 앱 안에서 딥링크가 열리면 그 자리에서 처리한다
                if (scheme == AUTH_SCHEME && host == AUTH_HOST) {
                    val payload = authPayloadFromUri(url)
                    if (payload != null) deliverAuthCallback(payload)
                    return true
                }
                // v0.33: Google 로그인·Supabase 인증 페이지는 WebView에 들어오지 못하게 하고 시스템 브라우저로 보낸다
                if (host == "accounts.google.com" || host == SUPABASE_HOST) {
                    openInBrowser(url)
                    return true
                }
                // 그 밖의 외부 링크(mailto:, https://github.com/… 등)는 외부 앱/브라우저로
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

        // v0.33: 딥링크(momenttimer://auth-callback)로 앱이 새로 열렸으면 인증 콜백을 전달한다 (페이지 준비 전이면 보관)
        if (savedInstanceState == null) handleDeepLink(intent)

        // v0.31: 앱을 처음 열면 권한이 꺼져 있을 때 바로 안내 다이얼로그를 띄운다
        webView.postDelayed({ maybeShowPermissionDialog(false) }, 600L)
    }

    /** v0.33: 시스템 브라우저가 momenttimer://auth-callback 딥링크로 앱을 다시 열면 여기로 인증 파라미터가 들어온다 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    private fun isMomentSite(host: String, path: String): Boolean =
        host == MOMENT_SITE_HOST && (path == MOMENT_SITE_PATH || path.startsWith("$MOMENT_SITE_PATH/"))

    /** v0.33: momenttimer://auth-callback 딥링크의 인증 파라미터를 내장 WebView로 넘긴다 (토큰은 로그·토스트에 남기지 않는다) */
    private fun handleDeepLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (!AUTH_SCHEME.equals(data.scheme, true) || !AUTH_HOST.equals(data.host, true)) return
        val payload = authPayloadFromUri(data) ?: return
        deliverAuthCallback(payload)
        try {
            intent.data = null   // 같은 인텐트가 다시 처리되지 않게 비운다
        } catch (_: Exception) {
        }
    }

    /** fragment(#access_token=…)와 query(?code=…)를 모두 읽어 key→value 로 만든다 */
    private fun authParamsFromUri(uri: Uri): Map<String, String> {
        val out = HashMap<String, String>()
        fun parse(encoded: String?) {
            if (encoded.isNullOrEmpty()) return
            for (pair in encoded.split("&")) {
                if (pair.isEmpty()) continue
                val idx = pair.indexOf('=')
                val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
                val rawVal = if (idx >= 0) pair.substring(idx + 1) else ""
                val key = try { URLDecoder.decode(rawKey, "UTF-8") } catch (_: Exception) { rawKey }
                val value = try { URLDecoder.decode(rawVal, "UTF-8") } catch (_: Exception) { rawVal }
                if (key.isNotEmpty() && !out.containsKey(key)) out[key] = value
            }
        }
        parse(uri.encodedFragment)   // implicit flow: #access_token=…&refresh_token=…&type=bearer
        parse(uri.encodedQuery)      // PKCE: ?code=… / ?error=…&error_description=…
        return out
    }

    /** 딥링크·리디렉트 URL에서 앱 세션에 필요한 인증 파라미터만 JSON으로 추출한다 (없으면 null) */
    private fun authPayloadFromUri(uri: Uri): String? {
        val p = authParamsFromUri(uri)
        val access = p["access_token"] ?: ""
        val refresh = p["refresh_token"] ?: ""
        val code = p["code"] ?: ""
        val err = p["error"] ?: ""
        val errDesc = p["error_description"] ?: ""
        val o = JSONObject()
        if (access.isNotEmpty() && refresh.isNotEmpty()) {
            o.put("access_token", access)
            o.put("refresh_token", refresh)
            p["expires_in"]?.let { o.put("expires_in", it) }
            p["token_type"]?.let { o.put("token_type", it) }
            p["type"]?.let { if (it.isNotEmpty()) o.put("type", it) }
        } else if (code.isNotEmpty()) {
            o.put("code", code)
        } else if (err.isNotEmpty() || errDesc.isNotEmpty()) {
            o.put("error", err)
            o.put("error_description", errDesc)
        } else {
            return null
        }
        return o.toString()
    }

    /** v0.33: 인증 JSON을 내장 WebView의 window.__momentAuthCallback(JSON문자열)로 넘긴다 (URL·로그에 남기지 않음) */
    private fun deliverAuthCallback(payload: String) {
        if (!::webView.isInitialized) return
        if (!pageReady) {
            pendingAuthCallback = payload
            return
        }
        val js = "(function(){try{if(typeof window.__momentAuthCallback==='function')window.__momentAuthCallback(" +
            JSONObject.quote(payload) + ");}catch(e){}})();"
        webView.evaluateJavascript(js, null)
    }

    /** 시스템 브라우저(Custom Tabs, 안 되면 ACTION_VIEW)로 연다 */
    private fun openInBrowser(uri: Uri): Boolean {
        try {
            val customTab = CustomTabsIntent.Builder().setShowTitle(true).build()
            customTab.intent.data = uri
            customTab.launchUrl(this, uri)
            return true
        } catch (_: Exception) {
        }
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
            true
        } catch (_: Exception) {
            Toast.makeText(this, "브라우저를 열 수 없어요", Toast.LENGTH_SHORT).show()
            false
        }
    }

    /** v0.33: JS 브리지 startOAuth — Supabase authorize URL(https)만 시스템 브라우저로 연다 */
    private fun openAuthInBrowser(url: String): Boolean {
        val uri = try { Uri.parse(url) } catch (_: Exception) { return false }
        if (!"https".equals(uri.scheme, true) || !SUPABASE_HOST.equals(uri.host, true)) return false
        return openInBrowser(uri)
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

        /**
         * v0.33: 독립 앱 Google 로그인 — JS가 만든 Supabase authorize URL을 WebView 안에서 열지 않고
         * 시스템 브라우저(Custom Tabs)로 연다. Supabase 호스트의 https URL만 허용한다.
         */
        @JavascriptInterface
        fun startOAuth(url: String): Boolean {
            return activity.openAuthInBrowser(url)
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
         * v0.34: active=false(blockedCsv="") 호출은 저장된 '잠글 앱' 목록을 절대 덮어쓰지 않는다.
         *        active=true 이고 목록이 비어 있지 않으면 그 목록을 '잠글 앱' 저장값과도 맞춘다.
         */
        @JavascriptInterface
        fun updateLock(active: Boolean, endsAtMs: Long, blockedCsv: String) {
            val requested = blockedCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val blocked = AppLockStore.filterBlocked(activity, requested)
            if (active && blocked.isNotEmpty() && AppLockStore.lockedApps(activity) != blocked) {
                AppLockStore.saveLocked(activity, blocked, false)
            }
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

        /** v0.34: 기기에 저장된 잠글 앱 목록(JSON 배열 문자열) — 앱 로드·onResume·모달 열기 때 JS가 복원한다 */
        @JavascriptInterface
        fun getLockedApps(): String {
            return JSONArray(AppLockStore.lockedApps(activity)).toString()
        }

        /** v0.34: 잠글 앱 목록 저장(쉼표로 구분한 패키지명). explicit=true 는 사용자가 '저장/모두 해제'를 직접 누른 경우뿐이다 */
        @JavascriptInterface
        fun setLockedApps(csv: String, explicit: Boolean): Boolean {
            val list = csv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            return AppLockStore.saveLocked(activity, list, explicit)
        }
    }
}
