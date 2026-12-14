package com.nashmi.codexquest

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.MediaStore
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    private val home = "https://chatgpt.com/codex"
    private lateinit var webView: WebView
    private lateinit var popupContainer: FrameLayout
    private lateinit var progress: ProgressBar
    private var popup: WebView? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val filePicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            val uris = mutableListOf<Uri>()
            if (result.resultCode == RESULT_OK && data != null) {
                val clip = data.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
                } else {
                    data.data?.let { uris.add(it) }
                }
            }
            // Must always answer, otherwise the file input stops working
            fileCallback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
            fileCallback = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        webView = findViewById(R.id.webView)
        popupContainer = findViewById(R.id.popupContainer)
        progress = findViewById(R.id.progress)

        CookieManager.getInstance().setAcceptCookie(true)
        configure(webView)

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(home)
        }

        findViewById<TextView>(R.id.menuButton).setOnClickListener { showMenu(it) }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val child = popup
                when {
                    child != null && child.canGoBack() -> child.goBack()
                    child != null -> closePopup()
                    webView.canGoBack() -> webView.goBack()
                    else -> moveTaskToBack(true)
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configure(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        applyDesktopIdentity(view.settings)
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
        addBlobBridge(view)

        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.scheme in listOf("http", "https", "about", "blob", "data")) return false
                if (uri.scheme in listOf("mailto", "tel")) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }
                return true
            }

            override fun onPageFinished(v: WebView, url: String) {
                CookieManager.getInstance().flush()
            }

            override fun onRenderProcessGone(v: WebView, detail: RenderProcessGoneDetail): Boolean {
                (v.parent as? ViewGroup)?.removeView(v)
                v.destroy()
                recreate()
                return true
            }
        }

        view.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(v: WebView, value: Int) {
                progress.progress = value
                progress.visibility = if (value < 100) View.VISIBLE else View.GONE
            }

            override fun onShowFileChooser(
                v: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(
                        Intent.EXTRA_ALLOW_MULTIPLE,
                        params.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    )
                }
                return try {
                    filePicker.launch(intent)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    toast("لا يوجد تطبيق لاختيار الملفات")
                    false
                }
            }

            override fun onCreateWindow(
                v: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                closePopup()
                val child = WebView(this@MainActivity)
                configure(child)
                popupContainer.addView(child)
                popupContainer.visibility = View.VISIBLE
                popup = child
                (resultMsg.obj as WebView.WebViewTransport).webView = child
                resultMsg.sendToTarget()
                return true
            }

            override fun onCloseWindow(window: WebView) {
                if (window == popup) closePopup()
            }
        }

        view.setDownloadListener { url, userAgent, disposition, mime, _ ->
            when {
                url.startsWith("blob:") -> readBlob(view, url)
                url.startsWith("data:") -> saveDataUrl(url)
                else -> download(url, userAgent, disposition, mime)
            }
        }
    }

    private fun applyDesktopIdentity(settings: WebSettings) {
        // Keep the real engine version so the UA never goes stale
        val full = Regex("Chrome/([\\d.]+)")
            .find(WebSettings.getDefaultUserAgent(this))?.groupValues?.get(1) ?: "130.0.0.0"
        val major = full.substringBefore('.')
        settings.userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/$major.0.0.0 Safari/537.36"

        if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
            val brands = listOf("Chromium", "Google Chrome").map {
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand(it).setMajorVersion(major).setFullVersion(full).build()
            }
            val metadata = UserAgentMetadata.Builder()
                .setBrandVersionList(brands)
                .setFullVersion(full)
                .setPlatform("Linux")
                .setPlatformVersion("6.5.0")
                .setArchitecture("x86")
                .setBitness(64)
                .setModel("")
                .setMobile(false)
                .build()
            WebSettingsCompat.setUserAgentMetadata(settings, metadata)
        }
    }

    private fun download(url: String, userAgent: String, disposition: String?, mime: String?) {
        runCatching {
            val name = URLUtil.guessFileName(url, disposition, mime)
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                addRequestHeader("User-Agent", userAgent)
                setMimeType(mime)
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            }
            getSystemService(DownloadManager::class.java).enqueue(request)
            toast("جاري تنزيل $name")
        }.onFailure { toast("فشل التنزيل") }
    }

    // Exposed to chatgpt.com only
    private fun addBlobBridge(view: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        WebViewCompat.addWebMessageListener(
            view, "QuestBlob", setOf("https://chatgpt.com")
        ) { _, message, _, _, _ ->
            message.data?.let { saveDataUrl(it) }
        }
    }

    private fun readBlob(view: WebView, url: String) {
        val quoted = JSONObject.quote(url)
        view.evaluateJavascript(
            """
            fetch($quoted).then(r => r.blob()).then(b => {
              const reader = new FileReader();
              reader.onload = () => window.QuestBlob.postMessage(reader.result);
              reader.readAsDataURL(b);
            });
            """.trimIndent(), null
        )
    }

    private fun saveDataUrl(dataUrl: String) {
        runCatching {
            val header = dataUrl.substringBefore(',')
            val body = dataUrl.substringAfter(',')
            val mime = header.removePrefix("data:").substringBefore(';')
                .ifEmpty { "application/octet-stream" }
            val bytes = if (header.endsWith(";base64")) Base64.decode(body, Base64.DEFAULT)
                        else Uri.decode(body).toByteArray()
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "codex_${System.currentTimeMillis()}.$ext")
                put(MediaStore.Downloads.MIME_TYPE, mime)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)!!
            contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            toast("تم الحفظ في التنزيلات")
        }.onFailure { toast("فشل حفظ الملف") }
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "تحديث")
            menu.add(0, 2, 1, "الرئيسية")
            if (popup != null) menu.add(0, 3, 2, "إغلاق النافذة المنبثقة")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> (popup ?: webView).reload()
                    2 -> { closePopup(); webView.loadUrl(home) }
                    3 -> closePopup()
                }
                true
            }
            show()
        }
    }

    private fun closePopup() {
        val child = popup ?: return
        popup = null
        popupContainer.removeView(child)
        popupContainer.visibility = View.GONE
        child.destroy()
        CookieManager.getInstance().flush()
    }

    // Keyboard shortcuts: F5 / Ctrl+R
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val refresh = event.keyCode == KeyEvent.KEYCODE_F5 ||
            (event.isCtrlPressed && event.keyCode == KeyEvent.KEYCODE_R)
        if (refresh) {
            if (event.action == KeyEvent.ACTION_UP) (popup ?: webView).reload()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        closePopup()
        webView.destroy()
        super.onDestroy()
    }
}
