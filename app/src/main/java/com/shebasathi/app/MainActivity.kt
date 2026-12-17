package com.shebasathi.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : AppCompatActivity() {

    companion object {
        private const val START_URL = "https://shebasathi.blogspot.com/?m=1"
        private const val SCRIPT_URL = "https://script.google.com/macros/s/AKfycbyeka4ew0Hl1LawEfNqoY6n6YMtx3nREo5EfozVYxNfb9OHdLyqh4uyW2V_n0pdkgpU/exec"
    }

    private lateinit var webView: WebView
    private lateinit var splashOverlay: LinearLayout
    private lateinit var offlineOverlay: LinearLayout
    private var lastBackPressMs: Long = 0L

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var cameraPhotoUri: Uri? = null

    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    private data class BusGpsParams(
        val scriptUrl: String,
        val routeId: String,
        val driverId: String,
        val busName: String,
        val toPlace: String,
        val destLat: Double,
        val destLng: Double
    )
    private var pendingBusGps: BusGpsParams? = null

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback ?: return@registerForActivityResult
        filePathCallback = null
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val uris: Array<Uri>? = when {
                data?.clipData != null -> {
                    val count = data.clipData!!.itemCount
                    Array(count) { i -> data.clipData!!.getItemAt(i).uri }
                }
                data?.data != null -> arrayOf(data.data!!)
                cameraPhotoUri != null -> arrayOf(cameraPhotoUri!!)
                else -> null
            }
            cb.onReceiveValue(uris)
        } else {
            cb.onReceiveValue(null)
        }
        cameraPhotoUri = null
    }

    private val webGeoPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        pendingGeoCallback?.invoke(pendingGeoOrigin, granted, false)
        pendingGeoCallback = null
        pendingGeoOrigin = null
    }

    private val busGpsPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val locOk = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        val params = pendingBusGps
        pendingBusGps = null
        if (locOk && params != null) {
            launchBusLocationService(params)
            promptBackgroundLocationIfNeeded()
        } else if (!locOk) {
            Toast.makeText(this, "⚠️ লাইভ বাস GPS চালু করতে Location পারমিশন Allow করুন।", Toast.LENGTH_LONG).show()
        }
    }

    private val bgLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Toast.makeText(this, "✅ ব্যাকগ্রাউন্ড লাইভ GPS অনুমোদিত হয়েছে!", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        setupFirebasePush()

        webView = findViewById(R.id.webView)
        splashOverlay = findViewById(R.id.splashOverlay)
        offlineOverlay = findViewById(R.id.offlineOverlay)
        findViewById<Button>(R.id.btnRetryOffline).setOnClickListener {
            offlineOverlay.visibility = View.GONE
            splashOverlay.visibility = View.VISIBLE
            webView.reload()
        }

        setupWebView()
        setupBackNavigation()

        if (savedInstanceState == null) {
            webView.loadUrl(START_URL)
        }
    }

    private fun setupFirebasePush() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                "shebasathi_push",
                "ShebaSathi Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Booking, Offer & Admin Push Notifications"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        try {
            FirebaseMessaging.getInstance().subscribeToTopic("all_users")
        } catch (_: Exception) {}
    }

    private fun syncFcmTokenToServer(userId: String) {
        if (userId.isBlank()) return
        try {
            FirebaseMessaging.getInstance().token.addOnSuccessListener { token ->
                if (token.isNullOrBlank()) return@addOnSuccessListener
                Thread {
                    try {
                        val url = URL(SCRIPT_URL)
                        val conn = url.openConnection() as HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.connectTimeout = 12000
                        conn.readTimeout = 12000
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type", "text/plain;charset=utf-8")
                        val body = JSONObject().apply {
                            put("action", "saveFcmToken")
                            put("userId", userId.trim())
                            put("token", token.trim())
                        }.toString()
                        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                        conn.responseCode
                        conn.disconnect()
                    } catch (_: Exception) {}
                }.start()
            }
        } catch (_: Exception) {}
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.allowFileAccess = true
        ws.allowContentAccess = true
        ws.setGeolocationEnabled(true)
        ws.mediaPlaybackRequiresUserGesture = false
        ws.useWideViewPort = true
        ws.loadWithOverviewMode = true
        ws.setSupportZoom(false)
        ws.builtInZoomControls = false
        ws.displayZoomControls = false
        ws.textZoom = 100
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        ws.userAgentString = ws.userAgentString + " ShebaSathiAPK/2.3"

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(webView, true)

        webView.addJavascriptInterface(ShebaSathiBridge(), "ShebaSathiNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val url = uri.toString()
                val scheme = uri.scheme?.lowercase() ?: ""

                if (scheme in listOf("upi", "tez", "phonepe", "paytmmp", "bhim", "gpay")) {
                    openUpiUri(uri)
                    return true
                }
                if (scheme in listOf("tel", "mailto", "sms", "whatsapp", "geo")) {
                    openExternalUri(uri)
                    return true
                }
                if (url.contains("wa.me/") || url.contains("api.whatsapp.com/") ||
                    url.contains("maps.google.com") || url.contains("google.com/maps") ||
                    url.lowercase().endsWith(".apk")
                ) {
                    openExternalUri(uri)
                    return true
                }
                if (scheme == "intent") {
                    try {
                        val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                        startActivity(intent)
                    } catch (_: Exception) {}
                    return true
                }
                if (scheme != "http" && scheme != "https" && scheme != "about" && scheme != "data" && scheme != "blob") {
                    openExternalUri(uri)
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                splashOverlay.visibility = View.GONE
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                val reqScheme = request?.url?.scheme?.lowercase() ?: ""
                if (request?.isForMainFrame == true && (reqScheme == "http" || reqScheme == "https")) {
                    splashOverlay.visibility = View.GONE
                    offlineOverlay.visibility = View.VISIBLE
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                if (hasForegroundLocation()) {
                    callback?.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    webGeoPermLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                this@MainActivity.filePathCallback?.onReceiveValue(null)
                this@MainActivity.filePathCallback = filePathCallback

                val galleryIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "image/*"
                }

                val extraIntents = mutableListOf<Intent>()
                try {
                    val camDir = File(cacheDir, "camera_photos").apply { mkdirs() }
                    val photoFile = File(camDir, "IMG_${System.currentTimeMillis()}.jpg")
                    val photoUri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        photoFile
                    )
                    cameraPhotoUri = photoUri
                    val camIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                        putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
                        addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }
                    extraIntents.add(camIntent)
                } catch (_: Exception) {
                    cameraPhotoUri = null
                }

                val chooser = Intent.createChooser(galleryIntent, "Select Photo / ছবি বাছুন")
                if (extraIntents.isNotEmpty()) {
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, extraIntents.toTypedArray())
                }
                try {
                    fileChooserLauncher.launch(chooser)
                } catch (_: Exception) {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = null
                    return false
                }
                return true
            }
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript(
                    "(function(){ return (typeof window.handleAndroidBackPress === 'function') ? window.handleAndroidBackPress() : false; })()"
                ) { res ->
                    val handledByJs = res != null && res.trim() == "true"
                    if (handledByJs) return@evaluateJavascript
                    if (webView.canGoBack()) {
                        webView.goBack()
                    } else {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressMs < 2000L) {
                            finish()
                        } else {
                            lastBackPressMs = now
                            Toast.makeText(
                                this@MainActivity,
                                "অ্যাপ থেকে বের হতে আবার Back চাপুন",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
        })
    }

    private fun openUpiUri(uri: Uri) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri)
            startActivity(Intent.createChooser(intent, "পেমেন্ট অ্যাপ বেছে নিন"))
        } catch (_: Exception) {
            Toast.makeText(this, "ফোনে কোনো UPI অ্যাপ (PhonePe/GPay/Paytm) পাওয়া যায়নি।", Toast.LENGTH_LONG).show()
        }
    }

    private fun openExternalUri(uri: Uri) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri)
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "এই লিংক খোলার অ্যাপ পাওয়া যায়নি।", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hasForegroundLocation(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun launchBusLocationService(p: BusGpsParams) {
        val intent = Intent(this, BusLocationService::class.java).apply {
            action = BusLocationService.ACTION_START
            putExtra(BusLocationService.EXTRA_SCRIPT_URL, p.scriptUrl)
            putExtra(BusLocationService.EXTRA_ROUTE_ID, p.routeId)
            putExtra(BusLocationService.EXTRA_DRIVER_ID, p.driverId)
            putExtra(BusLocationService.EXTRA_BUS_NAME, p.busName)
            putExtra(BusLocationService.EXTRA_TO_PLACE, p.toPlace)
            putExtra(BusLocationService.EXTRA_DEST_LAT, p.destLat)
            putExtra(BusLocationService.EXTRA_DEST_LNG, p.destLng)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun promptBackgroundLocationIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val bgGranted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!bgGranted) {
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("🚌 ব্যাকগ্রাউন্ড লাইভ GPS অনুমতি")
                        .setMessage("অ্যাপ মিনিমাইজ বা স্ক্রিন লক থাকলেও কাস্টমারকে লাইভ বাস লোকেশন দেখাতে পরের স্ক্রিনে Location-এ 'Allow all the time' সিলেক্ট করুন।")
                        .setPositiveButton("অনুমতি দিন") { _, _ ->
                            bgLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                        }
                        .setNegativeButton("পরে করব", null)
                        .show()
                }
            }
        }
    }

    inner class ShebaSathiBridge {

        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun setOneSignalUser(userId: String) {
            syncFcmTokenToServer(userId)
        }

        @JavascriptInterface
        fun logoutOneSignal() {
            // Keep all_users topic subscribed
        }

        @JavascriptInterface
        fun isBusGpsRunning(): Boolean = BusLocationService.isServiceRunning

        @JavascriptInterface
        fun startBusGps(
            scriptUrl: String,
            routeId: String,
            driverId: String,
            busName: String,
            toPlace: String,
            destLat: Double,
            destLng: Double
        ) {
            val params = BusGpsParams(scriptUrl, routeId, driverId, busName, toPlace, destLat, destLng)
            runOnUiThread {
                val needed = mutableListOf<String>()
                if (!hasForegroundLocation()) {
                    needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
                    needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    needed.add(Manifest.permission.POST_NOTIFICATIONS)
                }

                if (needed.isEmpty()) {
                    launchBusLocationService(params)
                    promptBackgroundLocationIfNeeded()
                } else {
                    pendingBusGps = params
                    busGpsPermLauncher.launch(needed.toTypedArray())
                }
            }
        }

        @JavascriptInterface
        fun stopBusGps() {
            runOnUiThread {
                val intent = Intent(this@MainActivity, BusLocationService::class.java).apply {
                    action = BusLocationService.ACTION_STOP
                }
                startService(intent)
            }
        }

        @JavascriptInterface
        fun requestBatteryIgnore() {
            runOnUiThread {
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        if (pm.isIgnoringBatteryOptimizations(packageName)) {
                            Toast.makeText(this@MainActivity, "✅ ব্যাটারি Unrestricted ইতিমধ্যেই চালু আছে!", Toast.LENGTH_SHORT).show()
                            return@runOnUiThread
                        }
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    }
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun saveBase64Image(dataUrl: String, fileName: String) {
            runOnUiThread {
                try {
                    val cleanB64 = dataUrl.substringAfter("base64,", dataUrl)
                    val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                    val safeName = if (fileName.endsWith(".png", true)) fileName else "$fileName.png"

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ShebaSathi")
                        }
                        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        if (uri != null) {
                            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                            Toast.makeText(this@MainActivity, "✅ ShebaSathi ID Card গ্যালারিতে সেভ হয়েছে!", Toast.LENGTH_LONG).show()
                            return@runOnUiThread
                        }
                    }
                    val dir = File(getExternalFilesDir(Environment.DIRECTORY_PICTURES), "ShebaSathi").apply { mkdirs() }
                    val outFile = File(dir, safeName)
                    FileOutputStream(outFile).use { it.write(bytes) }
                    Toast.makeText(this@MainActivity, "✅ ID Card সেভ হয়েছে: ${outFile.name}", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "⚠️ ID Card সেভ করা যায়নি।", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun shareBase64Image(dataUrl: String, shareText: String) {
            runOnUiThread {
                try {
                    val cleanB64 = dataUrl.substringAfter("base64,", dataUrl)
                    val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                    val dir = File(cacheDir, "shared_cards").apply { mkdirs() }
                    val file = File(dir, "ShebaSathi_ID_Card.png")
                    FileOutputStream(file).use { it.write(bytes) }
                    val uri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", file)

                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, shareText)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, "Share ShebaSathi ID Card"))
                } catch (_: Exception) {
                    val txtIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, shareText)
                    }
                    startActivity(Intent.createChooser(txtIntent, "Share ShebaSathi ID Card"))
                }
            }
        }
    }
}
