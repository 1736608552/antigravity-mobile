package com.antigravity.mobile.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.antigravity.mobile.network.TokenManager
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

// ============================================================
// 主 Activity (WebView 封装方案)
// 直接加载 Antigravity Web 端，UI 和功能与 Web 端完全一致
// ============================================================

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var swipeRefreshLayout: SwipeRefreshLayout
    private lateinit var rootContainer: FrameLayout
    private val tokenManager by lazy { TokenManager(applicationContext) }
    private var currentToken: String = ""
    private var currentServerUrl: String = TokenManager.DEFAULT_SERVER_URL
    private var showingConfigScreen: Boolean = false
    private var configCanCancel: Boolean = false

    private var filePathCallback: android.webkit.ValueCallback<Array<Uri>?>? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var nativeVoiceAvailable: Boolean = false
    private var pendingNativeVoiceLang: String? = null
    private var speechDialogFallbackUsed: Boolean = false

    private val speechIntentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val text = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) {
                emitVoiceResult(text, true)
            }
            emitVoiceEnd()
        } else {
            emitVoiceError("aborted")
        }
    }
    private val recorderLock = Any()
    private var nativeMediaRecorder: MediaRecorder? = null
    private var nativeAudioFile: File? = null
    private var nativeRecordStartMs: Long = 0L
    private var pendingAudioPermJsCallbackId: String? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        pendingWebPermissionRequest?.let { req ->
            if (granted) req.grant(req.resources) else req.deny()
            pendingWebPermissionRequest = null
        }
        pendingAudioPermJsCallbackId?.let { cbId ->
            pendingAudioPermJsCallbackId = null
            dispatchAudioPermToJs(cbId, granted)
        }
        pendingNativeVoiceLang?.let { lang ->
            pendingNativeVoiceLang = null
            if (granted) {
                beginNativeVoiceRecognition(lang)
            } else {
                emitVoiceError("not-allowed")
            }
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        filePathCallback?.onReceiveValue(uris?.toTypedArray())
        filePathCallback = null
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        nativeVoiceAvailable = SpeechRecognizer.isRecognitionAvailable(this)

        // 开启 edge-to-edge 布局，由 WindowInsets 统一控制 Padding 避免挡住任务栏和输入框
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.parseColor("#181A1F")
        window.navigationBarColor = Color.parseColor("#181A1F")
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        // 异步读取已保存的服务器地址和 Token，首次使用无保存记录时展示地址配置页
        lifecycleScope.launch {
            currentToken = tokenManager.getToken() ?: ""
            val savedUrl = tokenManager.getSavedServerUrl()?.trim().orEmpty()
            if (savedUrl.isEmpty()) {
                showServerConfigScreen(
                    initialUrl = TokenManager.DEFAULT_SERVER_URL,
                    allowCancel = false
                )
            } else {
                showWebView(tokenManager.normalizeUrl(savedUrl))
            }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun roundedBg(colorHex: String, radiusDp: Int, strokeColorHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
            if (strokeColorHex != null) {
                setStroke(dp(1), Color.parseColor(strokeColorHex))
            }
        }
    }

    private fun destroyCurrentWebView() {
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
    }

    private fun showServerConfigScreen(initialUrl: String, allowCancel: Boolean) {
        showingConfigScreen = true
        configCanCancel = allowCancel
        destroySpeechRecognizer()
        destroyCurrentWebView()
        window.statusBarColor = Color.parseColor("#181A1F")
        window.navigationBarColor = Color.parseColor("#181A1F")
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val previousUrl = currentServerUrl

        val scrollView = ScrollView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#181A1F"))
            isFillViewport = true
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(32), dp(24), dp(32))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val titleView = TextView(this).apply {
            text = "Google Antigravity"
            setTextColor(Color.parseColor("#3186FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        }

        val subtitleView = TextView(this).apply {
            text = if (allowCancel) {
                "修改服务器访问地址（支持 DDNS 域名、局域网 IP 或公网 IPv6）"
            } else {
                "首次使用请确认或输入服务器访问地址（支持 DDNS 域名、局域网 IP 或公网 IPv6）"
            }
            setTextColor(Color.parseColor("#B0B7C3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(28))
        }

        val labelView = TextView(this).apply {
            text = "服务器地址"
            setTextColor(Color.parseColor("#E0E4EC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(2), 0, 0, dp(8))
        }

        val urlInput = EditText(this).apply {
            setText(initialUrl)
            hint = TokenManager.DEFAULT_SERVER_URL
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            background = roundedBg("#232730", 12, "#38404F")
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setSelection(text.length)
        }

        val connectButton = Button(this).apply {
            text = "保存并连接"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = roundedBg("#3186FF", 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(50)
            ).apply {
                topMargin = dp(18)
            }
            setOnClickListener {
                val normalized = tokenManager.normalizeUrl(urlInput.text.toString())
                if (normalized.isEmpty()) {
                    Toast.makeText(this@MainActivity, "请输入服务器地址", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    tokenManager.saveServerUrl(normalized)
                    showWebView(normalized)
                }
            }
        }

        val defaultButton = Button(this).apply {
            text = "填入默认地址 (${TokenManager.DEFAULT_SERVER_URL})"
            isAllCaps = false
            setTextColor(Color.parseColor("#C7D2FE"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = roundedBg("#232730", 12, "#38404F")
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44)
            ).apply {
                topMargin = dp(12)
            }
            setOnClickListener {
                urlInput.setText(TokenManager.DEFAULT_SERVER_URL)
                urlInput.setSelection(urlInput.text.length)
            }
        }

        container.addView(titleView)
        container.addView(subtitleView)
        container.addView(labelView)
        container.addView(urlInput)
        container.addView(connectButton)
        container.addView(defaultButton)

        if (allowCancel) {
            val cancelButton = Button(this).apply {
                text = "取消并返回"
                isAllCaps = false
                setTextColor(Color.parseColor("#9CA3AF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                background = roundedBg("#181A1F", 12, "#2D3340")
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(44)
                ).apply {
                    topMargin = dp(12)
                }
                setOnClickListener {
                    showWebView(previousUrl)
                }
            }
            container.addView(cancelButton)
        }

        val tipView = TextView(this).apply {
            text = "示例：http://192.168.1.196:3200 或 http://fn0.xx.kg:3100\n后续如需切换，可在连接异常页点击“修改服务器地址”。"
            setTextColor(Color.parseColor("#6B7280"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        }
        container.addView(tipView)

        scrollView.addView(container)

        ViewCompat.setOnApplyWindowInsetsListener(scrollView) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomPadding = if (ime.bottom > 0) ime.bottom else systemBars.bottom
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, bottomPadding)
            insets
        }

        setContentView(scrollView)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWebView(baseUrl: String) {
        showingConfigScreen = false
        configCanCancel = false
        currentServerUrl = baseUrl
        destroyCurrentWebView()

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // --- WebView 配置 ---
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            // 采用标准 Chrome Mobile User-Agent，确保与手机浏览器 100% 体验完全一致
            userAgentString = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
        }

        // WebView 背景设为深色
        webView.setBackgroundColor(Color.parseColor("#1A1A1A"))

        // --- Cookie 管理 ---
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
            if (currentToken.isNotBlank()) {
                setCookie(baseUrl, "agy_auth_token=$currentToken; path=/; max-age=2592000")
            }
        }

        // --- 下拉刷新组件（仅屏幕上方 20% 区域向下滑动才触发刷新，下方 80% 区域完全放行给对话历史自由滚动） ---
        swipeRefreshLayout = object : SwipeRefreshLayout(this) {
            private var allowSwipeInCurrentGesture = false

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val h = height
                        allowSwipeInCurrentGesture = h > 0 && ev.y <= h * 0.20f
                    }
                }
                if (!allowSwipeInCurrentGesture) {
                    return false
                }
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (!allowSwipeInCurrentGesture) {
                    return false
                }
                return super.onTouchEvent(ev)
            }
        }.apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setColorSchemeColors(
                Color.parseColor("#3186FF"),
                Color.parseColor("#FBBC04"),
                Color.parseColor("#00B95C"),
                Color.parseColor("#FC413D")
            )
            setProgressBackgroundColorSchemeColor(Color.parseColor("#222428"))
            setOnRefreshListener {
                webView.reload()
            }
            setOnChildScrollUpCallback { _, _ ->
                webView.canScrollVertically(-1)
            }
        }
        swipeRefreshLayout.addView(webView)

        // --- 容器 ---
        rootContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#1A1A1A"))
        }
        rootContainer.addView(swipeRefreshLayout)

        // --- JavaScript 接口 ---
        webView.addJavascriptInterface(
            object {
                @JavascriptInterface
                fun getToken(): String = currentToken

                @JavascriptInterface
                fun setToken(t: String) {
                    if (t.isNotBlank()) {
                        currentToken = t
                        lifecycleScope.launch {
                            tokenManager.saveAuthInfo(t, "DJSeven")
                        }
                    }
                }

                @JavascriptInterface
                fun getServerUrl(): String = currentServerUrl

                @JavascriptInterface
                fun reloadServer() {
                    runOnUiThread {
                        if (::webView.isInitialized) {
                            webView.loadUrl(currentServerUrl)
                        }
                    }
                }

                @JavascriptInterface
                fun openServerSettings() {
                    runOnUiThread {
                        showServerConfigScreen(
                            initialUrl = currentServerUrl,
                            allowCancel = true
                        )
                    }
                }

                @JavascriptInterface
                fun hasNativeVoice(): Boolean = nativeVoiceAvailable

                @JavascriptInterface
                fun startNativeVoice(lang: String?) {
                    val resolvedLang = lang?.trim().takeUnless { it.isNullOrEmpty() } ?: "zh-CN"
                    speechDialogFallbackUsed = false
                    runOnUiThread {
                        if (!SpeechRecognizer.isRecognitionAvailable(this@MainActivity)) {
                            emitVoiceError("service-not-allowed")
                            return@runOnUiThread
                        }
                        val hasPerm = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!hasPerm) {
                            pendingNativeVoiceLang = resolvedLang
                            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            return@runOnUiThread
                        }
                        beginNativeVoiceRecognition(resolvedLang)
                    }
                }

                @JavascriptInterface
                fun stopNativeVoice() {
                    runOnUiThread {
                        try {
                            speechRecognizer?.stopListening()
                        } catch (_: Exception) {
                            emitVoiceEnd()
                        }
                    }
                }

                @JavascriptInterface
                fun cancelNativeVoice() {
                    runOnUiThread {
                        destroySpeechRecognizer()
                    }
                }

                @JavascriptInterface
                fun setSystemBarColor(color: String) {
                    runOnUiThread {
                        if (showingConfigScreen) return@runOnUiThread
                        try {
                            val parsed = parseWebColor(color)
                            rootContainer.setBackgroundColor(parsed)
                            window.statusBarColor = parsed
                            window.navigationBarColor = parsed
                            val isLight = isColorLight(parsed)
                            WindowInsetsControllerCompat(window, window.decorView).apply {
                                isAppearanceLightStatusBars = isLight
                                isAppearanceLightNavigationBars = isLight
                            }
                        } catch(e: Exception) {
                            e.printStackTrace()
                        }
                    }
                }

                @JavascriptInterface
                fun requestAudioPermission(callbackId: String) {
                    runOnUiThread {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            dispatchAudioPermToJs(callbackId, true)
                        } else {
                            pendingAudioPermJsCallbackId?.let { oldId ->
                                dispatchAudioPermToJs(oldId, false)
                            }
                            pendingAudioPermJsCallbackId = callbackId
                            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                }

                @JavascriptInterface
                fun startNativeAudioRecord(): String {
                    return synchronized(recorderLock) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            return@synchronized "请先允许麦克风权限"
                        }
                        releaseNativeRecorderLocked(deleteFile = true)
                        try {
                            val outFile = File(cacheDir, "agy_voice_${System.currentTimeMillis()}.m4a")
                            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                MediaRecorder(this@MainActivity)
                            } else {
                                @Suppress("DEPRECATION")
                                MediaRecorder()
                            }
                            recorder.apply {
                                setAudioSource(MediaRecorder.AudioSource.MIC)
                                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                                setAudioSamplingRate(16000)
                                setAudioEncodingBitRate(64000)
                                setAudioChannels(1)
                                setOutputFile(outFile.absolutePath)
                                prepare()
                                start()
                            }
                            nativeMediaRecorder = recorder
                            nativeAudioFile = outFile
                            nativeRecordStartMs = System.currentTimeMillis()
                            ""
                        } catch (e: Exception) {
                            releaseNativeRecorderLocked(deleteFile = true)
                            e.message ?: "启动录音失败"
                        }
                    }
                }

                @JavascriptInterface
                fun stopNativeAudioRecord(callbackId: String) {
                    Thread {
                        var base64Data = ""
                        var errorMsg = ""
                        synchronized(recorderLock) {
                            val recorder = nativeMediaRecorder
                            val file = nativeAudioFile
                            val elapsedMs = System.currentTimeMillis() - nativeRecordStartMs
                            nativeMediaRecorder = null
                            nativeAudioFile = null
                            nativeRecordStartMs = 0L

                            if (recorder == null || file == null) {
                                errorMsg = "当前未在录音"
                            } else {
                                try {
                                    recorder.stop()
                                } catch (e: Exception) {
                                    errorMsg = if (elapsedMs < 400) "录音时间太短" else (e.message ?: "停止录音失败")
                                } finally {
                                    try { recorder.release() } catch (_: Exception) {}
                                }

                                if (errorMsg.isEmpty()) {
                                    try {
                                        val bytes = file.readBytes()
                                        if (bytes.size < 800) {
                                            errorMsg = "录音时间太短"
                                        } else {
                                            base64Data = Base64.encodeToString(bytes, Base64.NO_WRAP)
                                        }
                                    } catch (e: Exception) {
                                        errorMsg = e.message ?: "读取录音数据失败"
                                    }
                                }
                                try { if (file.exists()) file.delete() } catch (_: Exception) {}
                            }
                        }
                        runOnUiThread {
                            if (::webView.isInitialized) {
                                val js = "window.__agyNativeAudioStop && window.__agyNativeAudioStop(${JSONObject.quote(callbackId)}, ${JSONObject.quote(base64Data)}, 'audio/mp4', ${JSONObject.quote(errorMsg)});"
                                webView.evaluateJavascript(js, null)
                            }
                        }
                    }.start()
                }

                @JavascriptInterface
                fun cancelNativeAudioRecord() {
                    synchronized(recorderLock) {
                        releaseNativeRecorderLocked(deleteFile = true)
                    }
                }
            },
            "AndroidBridge"
        )

        // --- WebViewClient ---
        webView.webViewClient = object : WebViewClient() {

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                if (url.startsWith("http://") || url.startsWith("https://")) {
                    return false
                }
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    return true
                } catch(e: Exception) {
                    return false
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                if (::swipeRefreshLayout.isInitialized) {
                    swipeRefreshLayout.isRefreshing = false
                }

                // 注入 token 到 localStorage
                view.evaluateJavascript(
                    """
                    (function() {
                        try {
                            if (typeof localStorage !== 'undefined') {
                                var token = AndroidBridge.getToken();
                                if (token) {
                                    localStorage.setItem('agy-auth-token', token);
                                    localStorage.setItem('token', token);
                                }
                            }
                        } catch(e) { console.log('Token inject error:', e); }
                    })();
                    """.trimIndent(),
                    null
                )

                // 实时监听网页主题/背景色变化，动态同步 Android 状态栏与导航栏颜色
                view.evaluateJavascript(
                    """
                    (function() {
                        function updateSystemBar() {
                            try {
                                function getBg(el) {
                                    if (!el) return null;
                                    var bg = window.getComputedStyle(el).backgroundColor;
                                    if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') return bg;
                                    return null;
                                }
                                var color = getBg(document.querySelector('header'))
                                    || getBg(document.body)
                                    || getBg(document.documentElement)
                                    || '#181A1F';
                                AndroidBridge.setSystemBarColor(color);
                            } catch(e) {}
                        }
                        updateSystemBar();
                        if (!window.__themeObserverAttached) {
                            window.__themeObserverAttached = true;
                            var obs = new MutationObserver(updateSystemBar);
                            obs.observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme', 'class', 'style'] });
                            if (document.body) obs.observe(document.body, { attributes: true, attributeFilter: ['class', 'style'] });
                            setInterval(updateSystemBar, 1500);
                        }
                    })();
                    """.trimIndent(),
                    null
                )

                // 注入 CSS：优化移动端适配
                view.evaluateJavascript(
                    """
                    (function() {
                        if (document.getElementById('mobile-fix-css')) return;
                        var style = document.createElement('style');
                        style.id = 'mobile-fix-css';
                        style.textContent = `
                            html, body {
                                overscroll-behavior: none !important;
                            }
                            [class*="install-prompt"], [class*="pwa-install"] { display: none !important; }
                        `;
                        document.head.appendChild(style);
                    })();
                    """.trimIndent(),
                    null
                )

                // 为 HTTP（非安全上下文）页面注入原生录音桥接，确保网页麦克风按钮直接可用
                injectNativeVoicePolyfill(view)
            }

            override fun onReceivedSslError(
                view: WebView,
                handler: android.webkit.SslErrorHandler,
                error: android.net.http.SslError
            ) {
                handler.proceed()
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: android.webkit.WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                if (::swipeRefreshLayout.isInitialized) {
                    swipeRefreshLayout.isRefreshing = false
                }
                if (request.isForMainFrame) {
                    showErrorPage(currentServerUrl)
                }
            }
        }

        // --- WebChromeClient ---
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: android.webkit.ConsoleMessage?): Boolean {
                android.util.Log.d("AntigravityWeb", "${consoleMessage?.message()} (Line ${consoleMessage?.lineNumber()})")
                return true
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: android.webkit.ValueCallback<Array<Uri>?>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback = filePathCallback
                fileChooserLauncher.launch("*/*")
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread {
                    val resources = request.resources ?: emptyArray()
                    if (resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            request.grant(resources)
                        } else {
                            pendingWebPermissionRequest?.deny()
                            pendingWebPermissionRequest = request
                            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    } else {
                        request.grant(resources)
                    }
                }
            }
        }

        // 加载 Web 端
        webView.loadUrl(baseUrl)

        // 应用 WindowInsets：避免状态栏挡住顶部 UI，避免底部手势条/导航栏挡住输入框
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomPadding = if (ime.bottom > 0) ime.bottom else systemBars.bottom
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, bottomPadding)
            insets
        }

        setContentView(rootContainer)
    }

    /**
     * 解析网页返回的颜色字符串为 Android Color int。
     * 支持 "rgb(r, g, b)"、"rgba(r, g, b, a)"、"#RRGGBB" 格式。
     */
    private fun parseWebColor(color: String): Int {
        return try {
            val trimmed = color.trim()
            when {
                trimmed.startsWith("#") -> Color.parseColor(trimmed)
                trimmed.startsWith("rgb") -> {
                    val nums = trimmed
                        .replace(Regex("[^0-9,.]"), "")
                        .split(",")
                        .map { it.trim().toFloat() }
                    val r = nums.getOrElse(0) { 0f }.toInt()
                    val g = nums.getOrElse(1) { 0f }.toInt()
                    val b = nums.getOrElse(2) { 0f }.toInt()
                    Color.rgb(r, g, b)
                }
                else -> Color.parseColor("#1A1A1A")
            }
        } catch(e: Exception) {
            Color.parseColor("#1A1A1A")
        }
    }

    /**
     * 判断颜色是否为浅色（用于决定状态栏文字用深色还是浅色）。
     * 使用 W3C 标准的相对亮度公式。
     */
    private fun isColorLight(color: Int): Boolean {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        // 使用感知亮度公式：0.299R + 0.587G + 0.114B
        val brightness = 0.299 * r + 0.587 * g + 0.114 * b
        return brightness > 128
    }

    private fun showErrorPage(baseUrl: String) {
        val safeUrl = TextUtils.htmlEncode(baseUrl)
        val html = """
            <!DOCTYPE html>
            <html><head><meta name="viewport" content="width=device-width, initial-scale=1.0"/></head>
            <body style="background:#181A1F;color:#e0e0e0;font-family:sans-serif;
            display:flex;flex-direction:column;align-items:center;justify-content:center;
            height:100vh;margin:0;padding:20px;text-align:center;box-sizing:border-box;">
            <h2 style="color:#3186FF;margin-bottom:8px;">连接异常</h2>
            <p style="color:#aaa;margin-bottom:6px;">无法连接到后端服务器</p>
            <p style="color:#666;font-size:13px;word-break:break-all;">$safeUrl</p>
            <div style="display:flex;gap:12px;flex-wrap:wrap;justify-content:center;margin-top:24px;">
                <button onclick="window.AndroidBridge && window.AndroidBridge.reloadServer()" style="padding:12px 24px;
                background:#3186FF;color:white;border:none;border-radius:8px;font-size:15px;
                cursor:pointer;font-weight:600;">重新加载</button>
                <button onclick="window.AndroidBridge && window.AndroidBridge.openServerSettings()" style="padding:12px 24px;
                background:#2A2F3A;color:#e0e0e0;border:1px solid #3D4554;border-radius:8px;font-size:15px;
                cursor:pointer;font-weight:600;">修改服务器地址</button>
            </div>
            </body></html>
        """.trimIndent()
        webView.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
    }

    override fun onBackPressed() {
        if (showingConfigScreen && configCanCancel) {
            showWebView(currentServerUrl)
        } else if (!showingConfigScreen && ::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun emitVoiceResult(text: String, isFinal: Boolean) {
        if (!::webView.isInitialized) return
        val quoted = JSONObject.quote(text)
        webView.post {
            webView.evaluateJavascript(
                "window.__onNativeVoiceResult && window.__onNativeVoiceResult($quoted, $isFinal);",
                null
            )
        }
    }

    private fun emitVoiceError(code: String) {
        if (!::webView.isInitialized) return
        val quoted = JSONObject.quote(code)
        webView.post {
            webView.evaluateJavascript(
                "window.__onNativeVoiceError && window.__onNativeVoiceError($quoted);",
                null
            )
        }
    }

    private fun emitVoiceEnd() {
        if (!::webView.isInitialized) return
        webView.post {
            webView.evaluateJavascript(
                "window.__onNativeVoiceEnd && window.__onNativeVoiceEnd();",
                null
            )
        }
    }

    private fun destroySpeechRecognizer() {
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        } finally {
            speechRecognizer = null
        }
    }

    private fun launchSystemVoiceDialog(lang: String) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "请说话…")
        }
        try {
            speechIntentLauncher.launch(intent)
        } catch (_: Exception) {
            emitVoiceError("recognition-service-denied")
        }
    }

    private fun beginNativeVoiceRecognition(lang: String) {
        destroySpeechRecognizer()
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    val appHasMic = ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED
                    destroySpeechRecognizer()
                    if (appHasMic && !speechDialogFallbackUsed) {
                        // HyperOS/MIUI/Android 11+ may deny delegated SpeechRecognizer even when
                        // the app holds RECORD_AUDIO; fall back to the foreground system voice UI.
                        speechDialogFallbackUsed = true
                        launchSystemVoiceDialog(lang)
                        return
                    }
                    emitVoiceError(if (appHasMic) "recognition-service-denied" else "not-allowed")
                    return
                }
                val code = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "audio-capture"
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no-speech"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "busy"
                    else -> "native-$error"
                }
                emitVoiceError(code)
                destroySpeechRecognizer()
            }

            override fun onResults(results: Bundle?) {
                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    emitVoiceResult(text, true)
                }
                emitVoiceEnd()
                destroySpeechRecognizer()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (text.isNotEmpty()) {
                    emitVoiceResult(text, false)
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            recognizer.startListening(intent)
        } catch (_: Exception) {
            emitVoiceError("audio-capture")
            destroySpeechRecognizer()
        }
    }

    override fun onPause() {
        super.onPause()
        destroySpeechRecognizer()
        if (!showingConfigScreen && ::webView.isInitialized) webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (!showingConfigScreen && ::webView.isInitialized) webView.onResume()
    }

    private fun dispatchAudioPermToJs(callbackId: String, granted: Boolean) {
        runOnUiThread {
            if (::webView.isInitialized) {
                val js = "window.__agyNativeAudioPerm && window.__agyNativeAudioPerm(${JSONObject.quote(callbackId)}, $granted);"
                webView.evaluateJavascript(js, null)
            }
        }
    }

    private fun releaseNativeRecorderLocked(deleteFile: Boolean) {
        nativeMediaRecorder?.let { rec ->
            try { rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
        }
        nativeMediaRecorder = null
        nativeRecordStartMs = 0L
        if (deleteFile) {
            nativeAudioFile?.let { f ->
                try { if (f.exists()) f.delete() } catch (_: Exception) {}
            }
            nativeAudioFile = null
        }
    }

    private fun injectNativeVoicePolyfill(view: WebView) {
        val script = """
            (function() {
                if (window.__agyNativeVoiceInstalled || !window.AndroidBridge) return;
                var isSecure = (location.protocol === 'https:' || location.hostname === 'localhost' || location.hostname === '127.0.0.1');
                if (isSecure && navigator.mediaDevices && typeof navigator.mediaDevices.getUserMedia === 'function' && typeof window.MediaRecorder !== 'undefined') {
                    return;
                }
                window.__agyNativeVoiceInstalled = true;

                var seq = 0;
                var permCallbacks = {};
                var stopCallbacks = {};

                window.__agyNativeAudioPerm = function(cbId, granted) {
                    var cb = permCallbacks[cbId];
                    delete permCallbacks[cbId];
                    if (cb) cb(!!granted);
                };

                window.__agyNativeAudioStop = function(cbId, b64, mimeType, err) {
                    var cb = stopCallbacks[cbId];
                    delete stopCallbacks[cbId];
                    if (cb) cb(b64 || '', mimeType || 'audio/mp4', err || '');
                };

                function nativeGetUserMedia(constraints) {
                    return new Promise(function(resolve, reject) {
                        var cbId = 'perm_' + (++seq) + '_' + Date.now();
                        permCallbacks[cbId] = function(granted) {
                            if (!granted) {
                                var e = new Error('请先允许麦克风权限');
                                e.name = 'NotAllowedError';
                                reject(e);
                                return;
                            }
                            var fakeTrack = {
                                kind: 'audio',
                                enabled: true,
                                readyState: 'live',
                                stop: function() {
                                    try { window.AndroidBridge.cancelNativeAudioRecord(); } catch (_) {}
                                }
                            };
                            resolve({
                                getTracks: function() { return [fakeTrack]; },
                                getAudioTracks: function() { return [fakeTrack]; },
                                getVideoTracks: function() { return []; }
                            });
                        };
                        try {
                            window.AndroidBridge.requestAudioPermission(cbId);
                        } catch (err) {
                            delete permCallbacks[cbId];
                            reject(err);
                        }
                    });
                }

                var md = navigator.mediaDevices || {};
                if (!navigator.mediaDevices) {
                    try {
                        Object.defineProperty(navigator, 'mediaDevices', {
                            configurable: true,
                            writable: true,
                            value: md
                        });
                    } catch (_) {
                        try { navigator.mediaDevices = md; } catch (_) {}
                    }
                }
                try {
                    Object.defineProperty(md, 'getUserMedia', {
                        configurable: true,
                        writable: true,
                        value: nativeGetUserMedia
                    });
                } catch (_) {
                    md.getUserMedia = nativeGetUserMedia;
                }

                function NativeMediaRecorder(stream, opts) {
                    this.stream = stream;
                    this.mimeType = (opts && opts.mimeType) || 'audio/mp4';
                    this.state = 'inactive';
                    this.ondataavailable = null;
                    this.onstop = null;
                    this.onerror = null;
                }

                NativeMediaRecorder.isTypeSupported = function(mime) {
                    return mime === 'audio/mp4' || mime === 'audio/mp4;codecs=mp4a.40.2';
                };

                NativeMediaRecorder.prototype.start = function() {
                    if (this.state !== 'inactive') return;
                    var err = window.AndroidBridge.startNativeAudioRecord();
                    if (err) {
                        this.state = 'inactive';
                        throw new Error(err);
                    }
                    this.state = 'recording';
                };

                NativeMediaRecorder.prototype.stop = function() {
                    if (this.state === 'inactive') return;
                    this.state = 'inactive';
                    var self = this;
                    var cbId = 'rec_' + (++seq) + '_' + Date.now();
                    stopCallbacks[cbId] = function(b64, mimeType, err) {
                        if (err || !b64) {
                            try {
                                if (typeof self.ondataavailable === 'function') {
                                    self.ondataavailable({ data: new Blob([], { type: self.mimeType }) });
                                }
                                if (typeof self.onstop === 'function') {
                                    self.onstop();
                                }
                            } catch (_) {}
                            return;
                        }
                        try {
                            var bin = atob(b64);
                            var len = bin.length;
                            var bytes = new Uint8Array(len);
                            for (var i = 0; i < len; i++) {
                                bytes[i] = bin.charCodeAt(i);
                            }
                            var blob = new Blob([bytes], { type: mimeType || self.mimeType || 'audio/mp4' });
                            if (typeof self.ondataavailable === 'function') {
                                self.ondataavailable({ data: blob });
                            }
                            if (typeof self.onstop === 'function') {
                                self.onstop();
                            }
                        } catch (decodeErr) {
                            if (typeof self.onerror === 'function') self.onerror(decodeErr);
                            if (typeof self.onstop === 'function') self.onstop();
                        }
                    };
                    window.AndroidBridge.stopNativeAudioRecord(cbId);
                };

                window.MediaRecorder = NativeMediaRecorder;
            })();
        """.trimIndent()
        view.evaluateJavascript(script, null)
    }

    override fun onDestroy() {
        destroySpeechRecognizer()
        pendingNativeVoiceLang = null
        synchronized(recorderLock) {
            releaseNativeRecorderLocked(deleteFile = true)
        }
        pendingWebPermissionRequest?.deny()
        pendingWebPermissionRequest = null
        pendingAudioPermJsCallbackId = null
        destroyCurrentWebView()
        super.onDestroy()
    }
}
