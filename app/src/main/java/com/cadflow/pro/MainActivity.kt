package com.cadflow.pro

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Base64
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : ComponentActivity() {

    private var webView: WebView? = null
    private var pendingExportBytes: ByteArray = ByteArray(0)
    private var pendingIncomingUri: Uri? = null
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null

    @Volatile private var servedFileBytes: ByteArray? = null
    @Volatile private var servedFileToken: Int = 0
    private val tokenGen = AtomicInteger(1)

    private var lastSafeTopDp: Float = 0f
    private var lastSafeBottomDp: Float = 0f

    private val openDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let { loadUriIntoEngine(it) }
    }

    private val webFileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        fileChooserCallback?.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        fileChooserCallback = null
    }

    private val createDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        uri?.let { targetUri ->
            contentResolver.openOutputStream(targetUri)?.use { out ->
                out.write(pendingExportBytes)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // True Edge-to-Edge with 100% transparent status & navigation bars (zero black bars!)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }

        if (intent?.action == Intent.ACTION_VIEW) {
            pendingIncomingUri = intent.data
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null) {
                    wv.evaluateJavascript(
                        "window.CadFlowNative ? window.CadFlowNative.handleAndroidBack() : false"
                    ) { result ->
                        if (result != "true") {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        setContent {
            val darkTheme = isSystemInDarkTheme()
            val context = LocalContext.current
            val colorScheme = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
                    if (darkTheme) dynamicDarkColorScheme(context)
                    else dynamicLightColorScheme(context)
                }
                darkTheme -> darkColorScheme()
                else -> lightColorScheme()
            }

            MaterialTheme(colorScheme = colorScheme) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color(0xFF0C0E13)
                ) {
                    CadWebViewContainer(colorScheme = colorScheme)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) {
            intent.data?.let { loadUriIntoEngine(it) }
        }
    }

    private fun pushSafeInsetsToWebView() {
        val wv = webView ?: return
        wv.post {
            wv.evaluateJavascript(
                "window.CadFlowNative && window.CadFlowNative.applySafeInsets(${lastSafeTopDp}, ${lastSafeBottomDp});",
                null
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Composable
    private fun CadWebViewContainer(colorScheme: ColorScheme) {
        val tokensJson = colorSchemeToCssTokens(colorScheme)
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val assetLoader = WebViewAssetLoader.Builder()
                    .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(ctx))
                    .build()

                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(AndroidColor.parseColor("#0C0E13"))
                    webView = this

                    // Capture real system bar + notch insets and forward to CSS --safe-top / --safe-bottom
                    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                        val sys = insets.getInsets(
                            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                        )
                        val density = resources.displayMetrics.density.coerceAtLeast(1f)
                        lastSafeTopDp = sys.top / density
                        lastSafeBottomDp = sys.bottom / density
                        pushSafeInsetsToWebView()
                        WindowInsetsCompat.CONSUMED
                    }

                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = true
                    settings.allowContentAccess = true
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    settings.setSupportZoom(false)

                    addJavascriptInterface(AndroidBridge(), "AndroidBridge")

                    webChromeClient = object : WebChromeClient() {
                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?
                        ): Boolean {
                            fileChooserCallback?.onReceiveValue(null)
                            fileChooserCallback = filePathCallback
                            val accept = fileChooserParams?.acceptTypes?.firstOrNull()
                            val mime = if (accept != null && accept.startsWith("image")) "image/*" else "*/*"
                            webFileChooserLauncher.launch(arrayOf(mime))
                            return true
                        }
                    }

                    webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest
                        ): WebResourceResponse? {
                            val path = request.url.path ?: ""
                            // Serve picked local CAD binary directly (handles 20+ MB DWG files with zero Base64 bloat!)
                            if (path.startsWith("/local_cad_file/")) {
                                val bytes = servedFileBytes
                                if (bytes != null) {
                                    val resp = WebResourceResponse(
                                        "application/octet-stream",
                                        null,
                                        200,
                                        "OK",
                                        mapOf(
                                            "Access-Control-Allow-Origin" to "*",
                                            "Cache-Control" to "no-store"
                                        ),
                                        ByteArrayInputStream(bytes)
                                    )
                                    return resp
                                }
                            }

                            val resp = assetLoader.shouldInterceptRequest(request.url)
                            if (resp != null) {
                                when {
                                    path.endsWith(".wasm", ignoreCase = true) -> resp.mimeType = "application/wasm"
                                    path.endsWith(".js", ignoreCase = true) ||
                                    path.endsWith(".mjs", ignoreCase = true) ||
                                    path.endsWith(".cjs", ignoreCase = true) -> resp.mimeType = "application/javascript"
                                    path.endsWith(".css", ignoreCase = true) -> resp.mimeType = "text/css"
                                    path.endsWith(".html", ignoreCase = true) -> resp.mimeType = "text/html"
                                }
                                val headers = HashMap(resp.responseHeaders ?: emptyMap())
                                headers["Access-Control-Allow-Origin"] = "*"
                                resp.responseHeaders = headers
                            }
                            return resp
                        }

                        override fun onReceivedError(
                            view: WebView,
                            request: WebResourceRequest,
                            error: WebResourceError
                        ) {
                            super.onReceivedError(view, request, error)
                            if (request.isForMainFrame) {
                                val msg = error.description?.toString() ?: "Unknown error"
                                view.loadDataWithBaseURL(
                                    null,
                                    "<html><body style='background:#0c0e13;color:#e3e2e6;font-family:sans-serif;padding:32px;direction:rtl'><h3>تعذر تحميل واجهة CadFlow</h3><p>$msg</p></body></html>",
                                    "text/html",
                                    "UTF-8",
                                    null
                                )
                            }
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            super.onPageFinished(view, url)
                            view.evaluateJavascript(
                                "window.CadFlowNative && window.CadFlowNative.applyMaterialYouTokens($tokensJson);",
                                null
                            )
                            pushSafeInsetsToWebView()
                            pendingIncomingUri?.let {
                                loadUriIntoEngine(it)
                                pendingIncomingUri = null
                            }
                        }
                    }

                    loadUrl("https://appassets.androidplatform.net/assets/cad_engine/index.html")
                }
            }
        )
    }

    private fun loadUriIntoEngine(uri: Uri) {
        Thread {
            try {
                val fileName = resolveFileName(uri)
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@Thread
                val tok = tokenGen.incrementAndGet()
                servedFileBytes = bytes
                servedFileToken = tok
                val safeName = JSONObject.quote(fileName)
                val fileUrl = "https://appassets.androidplatform.net/local_cad_file/$tok"
                runOnUiThread {
                    webView?.evaluateJavascript(
                        "window.CadFlowNative && window.CadFlowNative.loadFileFromUrl($safeName, '$fileUrl');",
                        null
                    )
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }.start()
    }

    private fun resolveFileName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) return cursor.getString(idx)
        }
        return uri.lastPathSegment ?: "drawing.dwg"
    }

    private fun Color.toCssHex(): String = String.format("#%06X", 0xFFFFFF and this.toArgb())

    private fun colorSchemeToCssTokens(cs: ColorScheme): String {
        val obj = JSONObject()
        obj.put("--md-sys-color-primary", cs.primary.toCssHex())
        obj.put("--md-sys-color-on-primary", cs.onPrimary.toCssHex())
        obj.put("--md-sys-color-primary-container", cs.primaryContainer.toCssHex())
        obj.put("--md-sys-color-on-primary-container", cs.onPrimaryContainer.toCssHex())
        obj.put("--md-sys-color-secondary-container", cs.secondaryContainer.toCssHex())
        obj.put("--md-sys-color-on-secondary-container", cs.onSecondaryContainer.toCssHex())
        obj.put("--md-sys-color-surface", cs.surface.toCssHex())
        obj.put("--md-sys-color-surface-container-low", cs.surfaceContainerLow.toCssHex())
        obj.put("--md-sys-color-surface-container", cs.surfaceContainer.toCssHex())
        obj.put("--md-sys-color-surface-container-high", cs.surfaceContainerHigh.toCssHex())
        obj.put("--md-sys-color-surface-container-highest", cs.surfaceContainerHighest.toCssHex())
        obj.put("--md-sys-color-on-surface", cs.onSurface.toCssHex())
        obj.put("--md-sys-color-on-surface-variant", cs.onSurfaceVariant.toCssHex())
        obj.put("--md-sys-color-outline-variant", cs.outlineVariant.toCssHex())
        return obj.toString()
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun requestOpenFile() {
            runOnUiThread {
                openDocLauncher.launch(arrayOf("*/*"))
            }
        }

        @JavascriptInterface
        fun saveExportedFile(fileName: String, mime: String, content: String) {
            pendingExportBytes = content.toByteArray(Charsets.UTF_8)
            runOnUiThread {
                createDocLauncher.launch(fileName)
            }
        }

        @JavascriptInterface
        fun saveExportedBase64(fileName: String, mime: String, base64Data: String) {
            pendingExportBytes = Base64.decode(base64Data, Base64.DEFAULT)
            runOnUiThread {
                createDocLauncher.launch(fileName)
            }
        }
    }
}
