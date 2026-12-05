package com.shebasathi.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Geocoder
import android.location.Location
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class BusLocationService : Service() {

    companion object {
        const val ACTION_START = "com.shebasathi.app.ACTION_START_BUS_GPS"
        const val ACTION_STOP = "com.shebasathi.app.ACTION_STOP_BUS_GPS"
        const val EXTRA_SCRIPT_URL = "scriptUrl"
        const val EXTRA_ROUTE_ID = "routeId"
        const val EXTRA_DRIVER_ID = "driverId"
        const val EXTRA_BUS_NAME = "busName"
        const val EXTRA_TO_PLACE = "toPlace"
        const val EXTRA_DEST_LAT = "destLat"
        const val EXTRA_DEST_LNG = "destLng"

        private const val CHANNEL_ID = "shebasathi_bus_gps_channel"
        private const val NOTIF_ID = 4021
        private const val PREFS_NAME = "ss_bus_gps_prefs"

        @Volatile
        var isServiceRunning: Boolean = false
    }

    private lateinit var fusedClient: FusedLocationProviderClient
    private var locationCallback: LocationCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var scriptUrl: String = ""
    private var routeId: String = ""
    private var driverId: String = ""
    private var busName: String = "ShebaSathi Bus"
    private var toPlace: String = ""
    private var destLat: Double = 0.0
    private var destLng: Double = 0.0

    private var startedAtMs: Long = 0L
    private var lastPostMs: Long = 0L
    private var wasAwayFromDest: Boolean = false

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            clearSavedState()
            stopTrackingAndSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (intent != null && intent.action == ACTION_START) {
            scriptUrl = intent.getStringExtra(EXTRA_SCRIPT_URL) ?: ""
            routeId = intent.getStringExtra(EXTRA_ROUTE_ID) ?: ""
            driverId = intent.getStringExtra(EXTRA_DRIVER_ID) ?: ""
            busName = intent.getStringExtra(EXTRA_BUS_NAME)?.ifBlank { "ShebaSathi Bus" } ?: "ShebaSathi Bus"
            toPlace = intent.getStringExtra(EXTRA_TO_PLACE) ?: ""
            destLat = intent.getDoubleExtra(EXTRA_DEST_LAT, 0.0)
            destLng = intent.getDoubleExtra(EXTRA_DEST_LNG, 0.0)
            startedAtMs = System.currentTimeMillis()
            wasAwayFromDest = false
            lastPostMs = 0L

            prefs.edit()
                .putBoolean("active", true)
                .putString("scriptUrl", scriptUrl)
                .putString("routeId", routeId)
                .putString("driverId", driverId)
                .putString("busName", busName)
                .putString("toPlace", toPlace)
                .putString("destLat", destLat.toString())
                .putString("destLng", destLng.toString())
                .putLong("startedAtMs", startedAtMs)
                .apply()
        } else {
            if (!prefs.getBoolean("active", false)) {
                stopSelf()
                return START_NOT_STICKY
            }
            scriptUrl = prefs.getString("scriptUrl", "") ?: ""
            routeId = prefs.getString("routeId", "") ?: ""
            driverId = prefs.getString("driverId", "") ?: ""
            busName = prefs.getString("busName", "ShebaSathi Bus") ?: "ShebaSathi Bus"
            toPlace = prefs.getString("toPlace", "") ?: ""
            destLat = prefs.getString("destLat", "0")?.toDoubleOrNull() ?: 0.0
            destLng = prefs.getString("destLng", "0")?.toDoubleOrNull() ?: 0.0
            startedAtMs = prefs.getLong("startedAtMs", System.currentTimeMillis())
        }

        if (scriptUrl.isBlank() || (routeId.isBlank() && driverId.isBlank()) || !hasLocationPermission()) {
            stopTrackingAndSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification("📡 লাইভ GPS চালু আছে — লোকেশন আপডেট হচ্ছে...")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            stopTrackingAndSelf()
            return START_NOT_STICKY
        }

        isServiceRunning = true
        acquireWakeLock()
        startLocationUpdates()
        return START_STICKY
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShebaSathi::BusGpsWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
    }

    private fun startLocationUpdates() {
        locationCallback?.let { fusedClient.removeLocationUpdates(it) }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 30_000L)
            .setMinUpdateIntervalMillis(20_000L)
            .setWaitForAccurateLocation(false)
            .build()

        val cb = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                handleNewLocation(loc)
            }
        }
        locationCallback = cb

        try {
            fusedClient.requestLocationUpdates(request, cb, Looper.getMainLooper())
            fusedClient.lastLocation.addOnSuccessListener { loc ->
                if (loc != null && lastPostMs == 0L) {
                    handleNewLocation(loc)
                }
            }
        } catch (_: SecurityException) {
            stopTrackingAndSelf()
        }
    }

    private fun handleNewLocation(loc: Location) {
        val now = System.currentTimeMillis()
        if (lastPostMs != 0L && (now - lastPostMs) < 22_000L) return
        lastPostMs = now

        val lat = loc.latitude
        val lng = loc.longitude

        ioExecutor.execute {
            val placeName = resolvePlaceName(lat, lng)

            var arrivedNow = false
            if (destLat != 0.0 && destLng != 0.0) {
                val distRes = FloatArray(1)
                Location.distanceBetween(lat, lng, destLat, destLng, distRes)
                val distMeters = distRes[0]
                if (distMeters > 1000f) {
                    wasAwayFromDest = true
                }
                val elapsedMs = now - startedAtMs
                if (distMeters <= 650f && (wasAwayFromDest || elapsedMs >= 120_000L)) {
                    arrivedNow = true
                }
            }

            val payload = JSONObject().apply {
                put("action", "updateBusLocation")
                put("routeId", routeId)
                put("driverId", driverId)
                put("lat", lat)
                put("lng", lng)
                if (arrivedNow) {
                    val destLbl = if (toPlace.isNotBlank()) "$toPlace (গন্তব্যে পৌঁছে গেছে)" else "$placeName (Arrived)"
                    put("currentLoc", destLbl)
                    put("status", "Arrived")
                    put("arrivedAt", isoUtcNow())
                    put("gpsActive", false)
                } else {
                    put("currentLoc", placeName)
                    put("status", "Running")
                    put("gpsActive", true)
                }
            }

            postJsonToAppsScript(scriptUrl, payload.toString())

            if (arrivedNow) {
                clearSavedState()
                stopTrackingAndSelf()
            } else {
                val timeLbl = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
                val updatedNotif = buildNotification("📍 $placeName • আপডেট: $timeLbl")
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, updatedNotif)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolvePlaceName(lat: Double, lng: Double): String {
        try {
            if (Geocoder.isPresent()) {
                val geocoder = Geocoder(this, Locale("bn", "IN"))
                val list = geocoder.getFromLocation(lat, lng, 1)
                if (!list.isNullOrEmpty()) {
                    val a = list[0]
                    val primary = a.subLocality ?: a.locality ?: a.subAdminArea ?: a.thoroughfare ?: ""
                    val secondary = a.locality ?: a.subAdminArea ?: a.adminArea ?: ""
                    if (primary.isNotBlank() && secondary.isNotBlank() && primary != secondary) {
                        return "$primary, $secondary"
                    }
                    if (primary.isNotBlank()) return primary
                }
            }
        } catch (_: Exception) {}
        return String.format(Locale.US, "GPS (%.4f, %.4f)", lat, lng)
    }

    private fun postJsonToAppsScript(urlStr: String, jsonBody: String) {
        var conn: HttpURLConnection? = null
        try {
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 15_000
                doOutput = true
                instanceFollowRedirects = true
                setRequestProperty("Content-Type", "text/plain; charset=UTF-8")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(jsonBody)
                writer.flush()
            }
            conn.responseCode
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
        }
    }

    private fun isoUtcNow(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "ShebaSathi Live Bus GPS",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "ব্যাকগ্রাউন্ডে লাইভ বাস লোকেশন শেয়ারিং চালু রাখে"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val openPi = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val stopIntent = Intent(this, BusLocationService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bus_notif)
            .setContentTitle("🚌 $busName — Live GPS চালু আছে")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "⏹️ Stop GPS", stopPi)
            .build()
    }

    private fun clearSavedState() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean("active", false).apply()
    }

    private fun stopTrackingAndSelf() {
        isServiceRunning = false
        locationCallback?.let { fusedClient.removeLocationUpdates(it) }
        locationCallback = null
        releaseWakeLock()
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        isServiceRunning = false
        locationCallback?.let { fusedClient.removeLocationUpdates(it) }
        releaseWakeLock()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
