package com.ahmadfd.winfd

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.Display
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var displayManager: DisplayManager
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private var fullscreenEnabled = true
    private var pageLoaded = false
    private val iconCache = ConcurrentHashMap<String, String>()

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val results = WebChromeClient.FileChooserParams.parseResult(
                result.resultCode,
                result.data
            )
            fileUploadCallback?.onReceiveValue(results)
            fileUploadCallback = null
        }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val req = pendingPermissionRequest ?: return@registerForActivityResult
            if (results[Manifest.permission.CAMERA] == true) {
                req.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
            } else {
                req.deny()
            }
            pendingPermissionRequest = null
        }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = pushExternalDisplay()
        override fun onDisplayRemoved(displayId: Int) = pushExternalDisplay()
        override fun onDisplayChanged(displayId: Int) = pushExternalDisplay()
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent != null) pushBatteryFromIntent(intent)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        displayManager.registerDisplayListener(displayListener, null)

        webView = WebView(this)
        setContentView(webView)
        hideSystemBars()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            setSupportZoom(false)
        }

        // WAJIB bernama "AndroidBridge" agar cocok dengan index.html dan tidak menimpa window.WinFD
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageLoaded = true
                pushInstalledApps()
                pushExternalDisplay()
                pushBatterySnapshot()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                if (url.startsWith("file://") ||
                    url.startsWith("about:") ||
                    url.startsWith("blob:") ||
                    url.startsWith("data:")
                ) {
                    return false
                }
                if (url.startsWith("intent://")) {
                    return try {
                        val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                        if (packageManager.resolveActivity(intent, 0) != null) {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(intent)
                        } else {
                            val fallbackUrl = intent.getStringExtra("browser_fallback_url")
                            if (!fallbackUrl.isNullOrEmpty()) {
                                safeStartActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl)))
                            }
                        }
                        true
                    } catch (_: Exception) {
                        true
                    }
                }
                safeStartActivity(Intent(Intent.ACTION_VIEW, request.url))
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                fileUploadCallback?.onReceiveValue(null)
                fileUploadCallback = filePathCallback
                return try {
                    val intent = fileChooserParams?.createIntent()
                        ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                    fileChooserLauncher.launch(intent)
                    true
                } catch (_: Exception) {
                    fileUploadCallback = null
                    false
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val wantsVideo = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                    if (!wantsVideo) {
                        request.deny()
                        return@runOnUiThread
                    }
                    if (ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.CAMERA
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_VIDEO_CAPTURE))
                    } else {
                        pendingPermissionRequest = request
                        cameraPermissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                    }
                }
            }
        }

        ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                evalJs("if(window.WinFD && window.WinFD.onBackPressed){window.WinFD.onBackPressed();}")
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)) {
            evalJs("if(window.WinFD && window.WinFD.onHomePressed){window.WinFD.onHomePressed();}")
        }
        if (fullscreenEnabled) {
            hideSystemBars()
        }
    }

    override fun onResume() {
        super.onResume()
        if (fullscreenEnabled) {
            hideSystemBars()
        }
        if (pageLoaded) {
            pushInstalledApps()
            pushExternalDisplay()
            pushBatterySnapshot()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && fullscreenEnabled) {
            window.decorView.postDelayed({ hideSystemBars() }, 150)
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: Exception) { }
        if (::displayManager.isInitialized) {
            displayManager.unregisterDisplayListener(displayListener)
        }
        webView.destroy()
        super.onDestroy()
    }

    private fun evalJs(script: String) {
        if (!pageLoaded || isFinishing || isDestroyed) return
        webView.post {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun showSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun safeStartActivity(intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun queryInstalledAppsJson(): String {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, 0)
            }
            val seen = mutableSetOf<String>()
            val list = mutableListOf<JSONObject>()
            for (info in apps) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (pkg == packageName || !seen.add(pkg)) continue
                val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty().ifEmpty { pkg }
                list.add(JSONObject().apply {
                    put("name", label)
                    put("label", label)
                    put("packageName", pkg)
                    put("pkg", pkg)
                })
            }
            list.sortBy { it.optString("name").lowercase() }
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            arr.toString()
        } catch (_: Exception) {
            "[]"
        }
    }

    private fun pushInstalledApps() {
        Thread {
            val json = queryInstalledAppsJson()
            val quoted = JSONObject.quote(json)
            evalJs("if(window.WinFD && window.WinFD.onAppsLoaded){window.WinFD.onAppsLoaded($quoted);}")
        }.start()
    }

    private fun drawableToBase64(drawable: Drawable, sizePx: Int = 128): String {
        val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null &&
            drawable.bitmap.width == sizePx && drawable.bitmap.height == sizePx
        ) {
            drawable.bitmap
        } else {
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).also { bmp ->
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
            }
        }
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 85, output)
        return "data:image/png;base64," + Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }

    private fun pushExternalDisplay() {
        val connected = displayManager.displays.any { it.displayId != Display.DEFAULT_DISPLAY }
        evalJs("if(window.WinFD && window.WinFD.onHdmiChanged){window.WinFD.onHdmiChanged($connected);}")
    }

    private fun pushBatterySnapshot() {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (intent != null) pushBatteryFromIntent(intent)
    }

    private fun pushBatteryFromIntent(intent: Intent) {
        val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (rawLevel < 0 || scale <= 0) return
        val level = (rawLevel * 100) / scale
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        evalJs("if(window.WinFD && window.WinFD.onBatteryUpdate){window.WinFD.onBatteryUpdate($level,$isCharging);}")
    }

    inner class AndroidBridge {

        @JavascriptInterface
        @SuppressLint("HardwareIds")
        fun getDeviceId(): String {
            return Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        }

        @JavascriptInterface
        fun getDeviceInfo(): String {
            return JSONObject().apply {
                put("deviceId", getDeviceId())
                put("manufacturer", Build.MANUFACTURER)
                put("brand", Build.BRAND)
                put("model", Build.MODEL)
                put("sdkInt", Build.VERSION.SDK_INT)
                put("release", Build.VERSION.RELEASE)
            }.toString()
        }

        @JavascriptInterface
        fun getInstalledApps(): String {
            return queryInstalledAppsJson()
        }

        @JavascriptInterface
        fun getAppIcon(pkg: String): String {
            if (pkg.isBlank()) return ""
            iconCache[pkg]?.let { return it }
            return try {
                val drawable = packageManager.getApplicationIcon(pkg)
                val b64 = drawableToBase64(drawable, 128)
                iconCache[pkg] = b64
                b64
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun openApp(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
            if (launchIntent != null) {
                return safeStartActivity(launchIntent)
            }
            return when (pkg) {
                "com.android.camera" -> openCamera()
                else -> false
            }
        }

        @JavascriptInterface
        fun openAppInfo(pkg: String): Boolean {
            if (pkg.isBlank()) return false
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", pkg, null)
            }
            return safeStartActivity(intent)
        }

        @JavascriptInterface
        fun openUrl(url: String): Boolean {
            return try {
                safeStartActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun openCamera(): Boolean {
            return safeStartActivity(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
        }

        @JavascriptInterface
        fun openDialer(): Boolean {
            return safeStartActivity(Intent(Intent.ACTION_DIAL))
        }

        @JavascriptInterface
        fun openGallery(): Boolean {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_GALLERY)
            }
            return safeStartActivity(intent) || safeStartActivity(
                Intent(Intent.ACTION_VIEW).apply { type = "image/*" }
            )
        }

        @JavascriptInterface
        fun openSettings(): Boolean = safeStartActivity(Intent(Settings.ACTION_SETTINGS))

        @JavascriptInterface
        fun openDefaultLauncherSettings(): Boolean {
            return safeStartActivity(Intent(Settings.ACTION_HOME_SETTINGS)) ||
                safeStartActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) ||
                safeStartActivity(Intent(Settings.ACTION_SETTINGS))
        }

        @JavascriptInterface
        fun openWifiSettings(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                safeStartActivity(Intent(Settings.Panel.ACTION_WIFI)) ||
                    safeStartActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            } else {
                safeStartActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
            }
        }

        @JavascriptInterface
        fun openBluetoothSettings(): Boolean =
            safeStartActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))

        @JavascriptInterface
        fun openSoundSettings(): Boolean = safeStartActivity(Intent(Settings.ACTION_SOUND_SETTINGS))

        @JavascriptInterface
        fun openDisplaySettings(): Boolean =
            safeStartActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS))

        @JavascriptInterface
        fun setImmersiveMode(enabled: Boolean) {
            fullscreenEnabled = enabled
            runOnUiThread {
                if (enabled) hideSystemBars() else showSystemBars()
                evalJs("if(window.WinFD && window.WinFD.setImmersive){window.WinFD.setImmersive($enabled);}")
            }
        }

        @SuppressLint("WrongConstant")
        @JavascriptInterface
        fun openNotificationShade() {
            runOnUiThread {
                try {
                    val statusBarService = getSystemService("statusbar") ?: return@runOnUiThread
                    val statusBarManager = Class.forName("android.app.StatusBarManager")
                    val expand = statusBarManager.getMethod("expandNotificationsPanel")
                    expand.invoke(statusBarService)
                } catch (_: Exception) {
                    showSystemBars()
                }
            }
        }

        @JavascriptInterface
        fun getBatteryLevel(): Int {
            return try {
                val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            } catch (_: Exception) {
                -1
            }
        }

        @JavascriptInterface
        fun isCharging(): Boolean {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return false
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            return status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        }

        @JavascriptInterface
        fun isExternalDisplayConnected(): Boolean {
            return displayManager.displays.any { it.displayId != Display.DEFAULT_DISPLAY }
        }

        @JavascriptInterface
        fun vibrate(durationMs: Long) {
            val safeMs = durationMs.coerceIn(10L, 400L)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator.vibrate(
                        VibrationEffect.createOneShot(safeMs, VibrationEffect.DEFAULT_AMPLITUDE)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vibrator.vibrate(
                            VibrationEffect.createOneShot(safeMs, VibrationEffect.DEFAULT_AMPLITUDE)
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator.vibrate(safeMs)
                    }
                }
            } catch (_: Exception) { }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }
    }
}
