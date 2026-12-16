package am.jarvis.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.content.pm.ApplicationInfo
import android.speech.RecognizerIntent
import android.util.Base64
import android.util.Log
import android.webkit.ConsoleMessage
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONObject
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat

class MainActivity : AppCompatActivity() {

    lateinit var web: WebView
    private lateinit var bridge: JarvisBridge
    private var pageReady = false
    private var pendingListen = false
    private val pendingCmds = mutableListOf<String>()
    private val debuggable get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    val permissions: Array<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.CALL_PHONE)
        add(Manifest.permission.SEND_SMS)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.CAMERA)
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    private val fileLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data))
        fileCallback = null
    }

    /** Запасной вариант распознавания: системное окно Google «Говорите». */
    val speechLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val t = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (t.isNullOrBlank()) js("jarvisNative.onSpeechEnd()") else js("jarvisNative.onSpeech(${JSONObject.quote(t)})")
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)
        // Android 15 рисует приложение «от края до края»: отодвигаем интерфейс от строки состояния,
        // панели жестов, выреза камеры и клавиатуры.
        ViewCompat.setOnApplyWindowInsetsListener(web) { v, insets ->
            val b = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
        }
        web.setBackgroundColor(0xFF06090F.toInt())

        web.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == "appassets.androidplatform.net") return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, url)) }
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                Log.i("JarvisJS", "${m.messageLevel()}: ${m.message()}")
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread { request.grant(request.resources) }
            }

            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return runCatching { fileLauncher.launch(params.createIntent()); true }.getOrElse {
                    fileCallback = null; false
                }
            }
        }

        bridge = JarvisBridge(this)
        web.addJavascriptInterface(bridge, "Android")
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())

        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i == null) return
        val a = i.action
        Log.i("Jarvis", "intent action=$a cmd=${i.hasExtra("cmd64")}")
        if (a == Intent.ACTION_ASSIST || a == Intent.ACTION_VOICE_COMMAND) {
            if (pageReady) js("jarvisNative.trigger('listen')") else pendingListen = true
        }
        // Только в отладочной сборке: автотест передаёт команды через intent (в обычной версии отключено)
        if (debuggable) {
            i.getStringExtra("cmd64")?.let {
                val cmd = String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)
                if (pageReady) runCmd(cmd) else pendingCmds += cmd
            }
        }
    }

    /** Вызывается из JS, когда страница загрузилась. */
    fun onPageReady() {
        pageReady = true
        if (pendingListen) {
            pendingListen = false
            js("jarvisNative.trigger('listen')")
        }
        pendingCmds.forEach { runCmd(it) }
        pendingCmds.clear()
    }

    private fun runCmd(cmd: String) = js("jarvisNative.test(${JSONObject.quote(cmd)})")

    fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    override fun onDestroy() {
        bridge.shutdown()
        super.onDestroy()
    }
}
