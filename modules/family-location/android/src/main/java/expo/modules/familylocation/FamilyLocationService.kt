package expo.modules.familylocation

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.hardware.*
import android.location.*
import android.os.*
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.sqrt

class FamilyLocationService : Service(), SensorEventListener {
  private lateinit var locationManager: LocationManager
  private lateinit var sensorManager: SensorManager
  private var accelerometer: Sensor? = null
  private var significantMotion: Sensor? = null
  private var lastMotionAtElapsed = 0L
  private var motionSamples = 0
  private var stillSamples = 0
  private var triggerArmed = false
  private val syncHandler = android.os.Handler(android.os.Looper.getMainLooper())
  private var syncInFlight = false
  private var consecutiveSyncFailures = 0
  private val syncRunnable: Runnable = object : Runnable {
    override fun run() {
      if (!FamilyLocationStore.isSharingEnabled(applicationContext)) return
      if (!syncInFlight) {
        syncInFlight = true
        Thread {
          var failure: String? = null
          try {
            FamilyLocationSync.synchronize(applicationContext)
          } catch (error: Exception) {
            failure = error.message ?: error.javaClass.simpleName
          }
          syncHandler.post {
            syncInFlight = false
            if (!FamilyLocationStore.isSharingEnabled(applicationContext)) {
              syncHandler.removeCallbacks(syncRunnable)
              FamilyLocationStore.setNextSyncAt(applicationContext, null)
              return@post
            }
            val delayMs = if (failure == null) {
              consecutiveSyncFailures = 0
              SYNC_INTERVAL_MS
            } else {
              consecutiveSyncFailures = (consecutiveSyncFailures + 1).coerceAtMost(MAX_SYNC_FAILURES)
              FamilyLocationStore.setSyncStatus(applicationContext, "FAILED", failure)
              retryDelayMs(consecutiveSyncFailures)
            }
            FamilyLocationStore.setNextSyncAt(applicationContext, System.currentTimeMillis() + delayMs)
            syncHandler.postDelayed(syncRunnable, delayMs)
          }
        }.start()
      }
    }
  }

  private val locationListener = object : LocationListener {
    override fun onLocationChanged(location: Location) = FamilyLocationStore.saveLocation(applicationContext, location)
    override fun onProviderEnabled(provider: String) = Unit
    override fun onProviderDisabled(provider: String) = Unit
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
  }

  private val significantMotionListener = object : TriggerEventListener() {
    override fun onTrigger(event: TriggerEvent?) {
      triggerArmed = false
      FamilyLocationStore.markSensorEvent(applicationContext)
      FamilyLocationStore.setActivity(applicationContext, "SIGNIFICANT_MOTION", 100)
      if (FamilyLocationStore.isSharingEnabled(applicationContext) && FamilyLocationStore.isAutoMode(applicationContext)) {
        FamilyLocationStore.setMode(applicationContext, "MOVING")
        initializeRuntime("MOVING")
      }
    }
  }

  override fun onCreate() {
    super.onCreate()
    locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
    sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
    accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    significantMotion = sensorManager.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION)
    createNotificationChannels()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val stickyRestart = intent == null
    val reason = if (stickyRestart) "STICKY_RESTART" else intent.getStringExtra(EXTRA_START_REASON) ?: "EXPLICIT"
    FamilyLocationStore.markServiceStarted(applicationContext, reason)

    if (!FamilyLocationStore.isSharingEnabled(applicationContext)) {
      stopRuntime()
      stopSelf()
      return START_NOT_STICKY
    }

    startForeground(NOTIFICATION_ID, buildNotification())
    syncHandler.removeCallbacks(syncRunnable)
    consecutiveSyncFailures = 0

    if (!hasLocationPermission()) {
      FamilyLocationStore.setRunning(applicationContext, false)
      FamilyLocationStore.setRequestState(applicationContext, "FAILED", error = "Location permission is not granted")
      stopSelf()
      return START_NOT_STICKY
    }

    val requestedMode = normalizeMode(intent?.getStringExtra(EXTRA_MODE) ?: FamilyLocationStore.getMode(applicationContext))
    FamilyLocationStore.setMode(applicationContext, requestedMode)
    FamilyLocationStore.setRunning(applicationContext, true)
    initializeRuntime(requestedMode)
    FamilyLocationStore.setNextSyncAt(applicationContext, System.currentTimeMillis())
    syncHandler.post(syncRunnable)
    return START_STICKY
  }

  private fun initializeRuntime(mode: String) {
    stopRuntimeRegistrations()
    bootstrapLastLocation()
    registerLocation(mode)
    registerMotion(mode)
  }

  private fun stopRuntimeRegistrations() {
    try { locationManager.removeUpdates(locationListener) } catch (_: Exception) {}
    sensorManager.unregisterListener(this)
    significantMotion?.let { sensor ->
      try { sensorManager.cancelTriggerSensor(significantMotionListener, sensor) } catch (_: Exception) {}
    }
    triggerArmed = false
  }

  private fun stopRuntime() {
    syncHandler.removeCallbacks(syncRunnable)
    FamilyLocationStore.setNextSyncAt(applicationContext, null)
    stopRuntimeRegistrations()
    FamilyLocationStore.setRunning(applicationContext, false)
    FamilyLocationStore.setRequestState(applicationContext, "STOPPED")
    FamilyLocationStore.setActivityRegistration(applicationContext, "STOPPED")
  }

  private fun registerLocation(mode: String) {
    FamilyLocationStore.setRequestState(applicationContext, "REGISTERING")
    val (minTimeMs, minDistanceM, preferGps) = when (mode) {
      "IDLE" -> Triple(5 * 60_000L, 100f, false)
      "LIVE" -> Triple(5_000L, 0f, true)
      else -> Triple(30_000L, 20f, false)
    }
    val primaryProvider = chooseProvider(preferGps)
    if (primaryProvider == null) {
      FamilyLocationStore.setRequestState(applicationContext, "FAILED", error = "No enabled Android location provider")
      return
    }

    val fallbackProvider = when (primaryProvider) {
      LocationManager.GPS_PROVIDER -> LocationManager.NETWORK_PROVIDER
      else -> LocationManager.GPS_PROVIDER
    }.takeIf { provider ->
      try {
        locationManager.isProviderEnabled(provider)
      } catch (_: Exception) {
        false
      }
    }
    val registered = mutableListOf<String>()
    val failures = mutableListOf<String>()
    listOfNotNull(primaryProvider, fallbackProvider).forEach { provider ->
      val fallback = provider != primaryProvider
      val interval = if (fallback) maxOf(minTimeMs, LOCATION_FALLBACK_INTERVAL_MS) else minTimeMs
      try {
        locationManager.requestLocationUpdates(provider, interval, minDistanceM, locationListener)
        registered.add(provider)
      } catch (error: Exception) {
        failures.add("$provider: ${error.message ?: error.javaClass.simpleName}")
      }
    }

    if (registered.isEmpty()) {
      FamilyLocationStore.setRequestState(
        applicationContext,
        "FAILED",
        error = "LocationManager could not register any provider (${failures.joinToString()})",
      )
    } else {
      val warning = failures.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Some providers unavailable: ")
      FamilyLocationStore.setRequestState(applicationContext, "REGISTERED", activeMode = mode, error = warning)
    }
  }

  private fun registerMotion(mode: String) {
    if (!FamilyLocationStore.isAutoMode(applicationContext)) {
      FamilyLocationStore.setActivityRegistration(applicationContext, "DISABLED")
      return
    }
    if (mode == "IDLE") armSignificantMotion() else registerMovingAccelerometer()
  }

  private fun armSignificantMotion() {
    val sensor = significantMotion
    if (sensor == null) {
      FamilyLocationStore.setActivityRegistration(applicationContext, "FAILED", "Significant motion sensor is unavailable")
      return
    }
    triggerArmed = sensorManager.requestTriggerSensor(significantMotionListener, sensor)
    if (triggerArmed) {
      FamilyLocationStore.markSensorRegistered(applicationContext)
      FamilyLocationStore.setActivityRegistration(applicationContext, "TRIGGER_ARMED")
      FamilyLocationStore.setActivity(applicationContext, "IDLE_WAIT", 100)
    } else {
      FamilyLocationStore.setActivityRegistration(applicationContext, "FAILED", "Significant motion trigger registration failed")
    }
  }

  private fun registerMovingAccelerometer() {
    val sensor = accelerometer
    if (sensor == null) {
      FamilyLocationStore.setActivityRegistration(applicationContext, "FAILED", "Accelerometer is unavailable")
      return
    }
    motionSamples = 0
    stillSamples = 0
    lastMotionAtElapsed = SystemClock.elapsedRealtime()
    if (sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)) {
      FamilyLocationStore.markSensorRegistered(applicationContext)
      FamilyLocationStore.setActivityRegistration(applicationContext, "MOVING_MONITOR")
    } else {
      FamilyLocationStore.setActivityRegistration(applicationContext, "FAILED", "Accelerometer registration failed")
    }
  }

  override fun onSensorChanged(event: SensorEvent) {
    if (!FamilyLocationStore.isSharingEnabled(applicationContext) || !FamilyLocationStore.isAutoMode(applicationContext)) return
    FamilyLocationStore.markSensorEvent(applicationContext)
    val magnitude = sqrt(event.values[0] * event.values[0] + event.values[1] * event.values[1] + event.values[2] * event.values[2])
    val deviation = abs(magnitude - SensorManager.GRAVITY_EARTH)
    if (deviation >= MOTION_THRESHOLD) {
      motionSamples++
      stillSamples = 0
      lastMotionAtElapsed = SystemClock.elapsedRealtime()
      FamilyLocationStore.setActivity(applicationContext, "MOTION", (motionSamples * 20).coerceAtMost(100))
    } else {
      motionSamples = 0
      stillSamples++
      val quietFor = SystemClock.elapsedRealtime() - lastMotionAtElapsed
      FamilyLocationStore.setActivity(applicationContext, "STILL", (quietFor / 600).toInt().coerceIn(0, 100))
      if (stillSamples >= STILL_SAMPLES_TO_IDLE && quietFor >= STILL_MIN_DURATION_MS && FamilyLocationStore.getMode(applicationContext) == "MOVING") {
        FamilyLocationStore.setMode(applicationContext, "IDLE")
        initializeRuntime("IDLE")
      }
    }
  }

  private fun chooseProvider(preferGps: Boolean): String? {
    val gps = LocationManager.GPS_PROVIDER
    val network = LocationManager.NETWORK_PROVIDER
    if (preferGps && locationManager.isProviderEnabled(gps)) return gps
    if (locationManager.isProviderEnabled(network)) return network
    if (locationManager.isProviderEnabled(gps)) return gps
    return null
  }

  private fun bootstrapLastLocation() {
    if (!hasLocationPermission()) return
    listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
      .mapNotNull { try { locationManager.getLastKnownLocation(it) } catch (_: Exception) { null } }
      .maxByOrNull { it.time }?.let { FamilyLocationStore.saveLocation(applicationContext, it, false) }
  }

  override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

  override fun onTaskRemoved(rootIntent: Intent?) {
    FamilyLocationStore.markStopped(applicationContext, "RECENT_SWIPE")
    showResumeSharingNotification()
    stopRuntimeRegistrations()
    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelf()
    super.onTaskRemoved(rootIntent)
  }

  override fun onDestroy() {
    stopRuntime()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun hasLocationPermission() =
    ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
      ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

  private fun normalizeMode(mode: String) = when (mode.uppercase()) { "IDLE" -> "IDLE"; "LIVE" -> "LIVE"; else -> "MOVING" }

  private fun retryDelayMs(failureCount: Int): Long {
    val exponent = (failureCount - 1).coerceIn(0, MAX_SYNC_FAILURES - 1)
    val baseDelay = (SYNC_INTERVAL_MS * (1L shl exponent)).coerceAtMost(MAX_SYNC_RETRY_MS)
    val jitteredDelay = (baseDelay * (0.8 + Math.random() * 0.4)).toLong()
    return jitteredDelay.coerceAtLeast(SYNC_INTERVAL_MS).coerceAtMost(MAX_SYNC_RETRY_MS)
  }

  private fun createNotificationChannels() {
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Family location sharing", NotificationManager.IMPORTANCE_LOW))
    manager.createNotificationChannel(NotificationChannel(ALERT_CHANNEL_ID, "Family location alerts", NotificationManager.IMPORTANCE_HIGH))
  }

  private fun showResumeSharingNotification() {
    val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
      flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
      putExtra(EXTRA_RESUME_SHARING, true)
    } ?: return
    val pendingIntent = PendingIntent.getActivity(
      this, 1002, launchIntent,
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
    val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
      .setSmallIcon(android.R.drawable.ic_dialog_alert)
      .setContentTitle("Location sharing stopped")
      .setContentText("Tap to reopen Family Location and resume sharing")
      .setContentIntent(pendingIntent)
      .setAutoCancel(true)
      .setPriority(NotificationCompat.PRIORITY_HIGH)
      .build()
    getSystemService(NotificationManager::class.java).notify(ALERT_NOTIFICATION_ID, notification)
  }

  private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
    .setSmallIcon(android.R.drawable.ic_menu_mylocation).setContentTitle("Family Location")
    .setContentText("Location sharing is running").setOngoing(true).setPriority(NotificationCompat.PRIORITY_LOW).build()

  companion object {
    const val EXTRA_MODE = "mode"
    const val EXTRA_START_REASON = "start_reason"
    const val EXTRA_RESUME_SHARING = "resume_sharing"
    private const val CHANNEL_ID = "family_location_sharing"
    private const val ALERT_CHANNEL_ID = "family_location_alerts"
    private const val NOTIFICATION_ID = 1001
    private const val ALERT_NOTIFICATION_ID = 1002
    private const val MOTION_THRESHOLD = 1.35f
    private const val STILL_SAMPLES_TO_IDLE = 40
    private const val STILL_MIN_DURATION_MS = 30_000L
    private const val LOCATION_FALLBACK_INTERVAL_MS = 60_000L
    private const val SYNC_INTERVAL_MS = 30_000L
    private const val MAX_SYNC_RETRY_MS = 5 * 60_000L
    private const val MAX_SYNC_FAILURES = 5
  }
}
