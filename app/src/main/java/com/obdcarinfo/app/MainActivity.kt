package com.obdcarinfo.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.webkit.WebViewAssetLoader
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import com.obdcarinfo.app.obd.CodeLearner
import com.obdcarinfo.app.obd.DirectionDetector
import com.obdcarinfo.app.obd.GearEstimator
import com.obdcarinfo.app.obd.ObdManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The app's screen is a page in a WebView (assets/app/index.html). This activity hosts it and
 * feeds it car data, GPS, music and calls; it also handles permissions, full screen and
 * Do Not Disturb.
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private lateinit var direction: DirectionDetector
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var dndChanged = false
    private var artSent = -1

    private val pickFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val cb = fileCallback
        fileCallback = null
        cb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res.resultCode, res.data))
    }

    private val askPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        LocationTracker.start(this)
        CallWatcher.start(this)
        js("window.obd&&obd.onPermission()")
    }

    fun needsBtPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED

    fun requestBtPermission() {
        if (needsBtPermission()) askPerms.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT))
    }

    private fun missing(vararg p: String) = p.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }

    private val phonePerms = arrayOf(
        Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_CONTACTS,
    )

    fun askPerm(name: String) {
        when (name) {
            "bluetooth" -> requestBtPermission()
            "location" -> askPerms.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            "phone" -> askPerms.launch(phonePerms)
            "music" -> open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "dnd" -> open(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            "overlay" -> open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
    }

    private fun open(i: Intent) { runCatching { startActivity(i) } }

    private fun dndGranted() = getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true

    fun permsJson(): String = JSONObject()
        .put("bluetooth", !needsBtPermission())
        .put("location", LocationTracker.hasPermission(this))
        .put("music", MediaWatcher.hasAccess(this))
        .put("phone", CallWatcher.hasPermission(this))
        .put("dnd", dndGranted())
        .put("overlay", Settings.canDrawOverlays(this))
        .toString()

    /** Turns a "keep in front" setting on or off. Returns why it can't, or "". */
    fun applyPref(key: String, on: Boolean): String {
        when (key) {
            "dnd" -> if (on && !dndGranted()) {
                askPerm("dnd"); return "Allow Do Not Disturb access, then turn this on again."
            }
            "calls" -> if (on && missing(*phonePerms).isNotEmpty()) askPerm("phone")
            "home" -> {
                val alias = ComponentName(this, "$packageName.HomeAlias")
                packageManager.setComponentEnabledSetting(
                    alias,
                    if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP,
                )
                if (on) open(Intent(Settings.ACTION_HOME_SETTINGS))
            }
        }
        UiPrefs.set(this, key, on)
        applyFullscreen()
        applyDnd(true)
        return ""
    }

    private fun applyFullscreen() {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (UiPrefs.get(this, "fullscreen")) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            c.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** Do Not Disturb (priority only) while the app is in front, if the user turned that on. */
    private fun applyDnd(inFront: Boolean) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (!nm.isNotificationPolicyAccessGranted) return
        val want = inFront && UiPrefs.get(this, "dnd")
        runCatching {
            if (want && !dndChanged && nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                dndChanged = true
            } else if (!want && dndChanged) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                dndChanged = false
            }
        }
    }

    fun openWaze(lat: Double, lon: Double) {
        val url = "https://waze.com/ul?ll=$lat,$lon&navigate=yes&utm_source=obdcarinfo"
        val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        runCatching { startActivity(Intent(i).setPackage("com.waze")) }.onFailure { open(i) }
    }

    private val allowedHosts = setOf("nominatim.openstreetmap.org", "router.project-osrm.org")

    fun httpGet(url: String, id: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val (ok, text) = runCatching {
                val u = URL(url)
                require(u.protocol == "https" && u.host in allowedHosts) { "Host not allowed" }
                val c = u.openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", "OBD-CarInfo/1.0 (personal Android app; github.com/ToniczCY/OBD-CARINFO)")
                c.setRequestProperty("Accept-Language", java.util.Locale.getDefault().toLanguageTag())
                c.connectTimeout = 10000; c.readTimeout = 15000
                try {
                    if (c.responseCode !in 200..299) false to "HTTP ${c.responseCode}"
                    else true to c.inputStream.bufferedReader().readText()
                } finally { c.disconnect() }
            }.getOrElse { false to (it.message ?: "Failed") }
            withContext(Dispatchers.Main) {
                js("window.obd&&obd.onFetch(${JSONObject.quote(id)},$ok,${JSONObject.quote(text)})")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.setBackgroundColor(0xFF0D0F12.toInt())
        setContentView(web)
        ViewCompat.setOnApplyWindowInsetsListener(web) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsetsCompat.CONSUMED
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = true
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                loader.shouldInterceptRequest(request.url)

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.host == "appassets.androidplatform.net") return false
                open(Intent(Intent.ACTION_VIEW, request.url))
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams,
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    pickFile.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }
        }
        web.addJavascriptInterface(Bridge(this), "Android")
        web.loadUrl("https://appassets.androidplatform.net/assets/app/index.html")

        direction = DirectionDetector(this)
        ObdManager.direction = direction
        ObdManager.gears = GearEstimator(this)
        CodeLearner.init(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.obd?obd.back():false") { handled ->
                    if (handled != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        // Car data, GPS, music and calls to the page, ten times a second.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    val o = JSONObject(ObdManager.stateJson())
                    o.put("loc", LocationTracker.json())
                    o.put("media", MediaWatcher.json(this@MainActivity))
                    o.put("call", CallWatcher.json())
                    js("window.obd&&obd.onState($o)")
                    if (MediaWatcher.artVersion != artSent) {
                        artSent = MediaWatcher.artVersion
                        js("window.obd&&obd.onArt(${JSONObject.quote(MediaWatcher.art)})")
                    }
                    delay(100)
                }
            }
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WindowInfoTracker.getOrCreate(this@MainActivity)
                    .windowLayoutInfo(this@MainActivity)
                    .collect { info ->
                        val fold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
                        val half = fold != null &&
                            fold.state == FoldingFeature.State.HALF_OPENED &&
                            fold.orientation == FoldingFeature.Orientation.HORIZONTAL
                        js("window.obd&&obd.setPosture('${if (half) "half" else "flat"}')")
                    }
            }
        }

        // First run: Bluetooth for the dongle and location for the map.
        val first = buildList {
            if (needsBtPermission()) add(Manifest.permission.BLUETOOTH_CONNECT)
            addAll(missing(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
        }
        if (first.isNotEmpty()) askPerms.launch(first.toTypedArray())
    }

    private fun js(code: String) = web.evaluateJavascript(code, null)

    override fun onStart() {
        super.onStart()
        direction.start()
        LocationTracker.start(this)
        MediaWatcher.start(this)
        CallWatcher.start(this)
        applyFullscreen()
        applyDnd(true)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen()
    }

    override fun onStop() {
        applyDnd(false)
        direction.stop()
        ObdManager.gears?.save()
        LocationTracker.stop()
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) ObdManager.disconnect()
        web.destroy()
        super.onDestroy()
    }
}
