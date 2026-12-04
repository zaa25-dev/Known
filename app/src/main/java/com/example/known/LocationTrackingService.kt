package com.example.known

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.android.gms.location.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

// MapFragment and this file do the same thing regarding the xp system and mapping
// This file was made because of how Fragments work
// Android needs a different class that extends Service and is declared in Manifest
class LocationTrackingService : Service() {

    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var locationCallback: LocationCallback
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        const val CHANNEL_ID = "known_location_tracking"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.example.known.ACTION_STOP_TRACKING"
    }

    override fun onCreate() {
        super.onCreate()
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        createNotificationChannel()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {

                val loc = result.lastLocation ?: return
                val cellId = GridHelper.getCellId(loc.latitude, loc.longitude)
                val prefs = getSharedPreferences("known_prefs", MODE_PRIVATE)
                val savedLastCellId = prefs.getString("last_recorded_cell_id", null)

                // Ignore if still standing in the exact same square as last time
                if (cellId == savedLastCellId) return

                prefs.edit().putString("last_recorded_cell_id", cellId).apply()

                serviceScope.launch {
                    val existingCells = FirebaseRepository.loadVisitedCells()
                    val isActuallyNew = !existingCells.containsKey(cellId)

                    val reward = GridHelper.VisitReward(
                        xpEarned = if (isActuallyNew) 100 else 25,
                        isNewDiscovery = isActuallyNew,
                        isSpecialBonus = false
                    )

                    FirebaseRepository.recordCellVisit(
                        cellId = cellId,
                        mode = "BACKGROUND",
                        reward = reward
                    )

                    // If Turf Mode is active, also claim/fortify/raid this sector in the background
                    // so now turf mode on/off records properly in the background too
                    var isRivalAction = false
                    if (prefs.getBoolean("turf_mode_enabled", false)) {
                        val (turfResult, _) = FirebaseRepository.recordTurfTouch(cellId)
                        if (turfResult.bonusXp > 0) {
                            FirebaseRepository.awardBonusXp(turfResult.bonusXp)
                        }
                        isRivalAction = turfResult.action == "RAIDED" || turfResult.action == "CAPTURED"
                    }

                    // Advance Daily Bounty progress in the background and award completion XP if finished
                    val questBonusXp = DailyQuestManager.recordProgress(
                        context = this@LocationTrackingService,
                        isNewDiscovery = isActuallyNew,
                        isSpecialBonus = false,
                        isRivalTurf = isRivalAction
                    )
                    if (questBonusXp > 0) {
                        FirebaseRepository.awardBonusXp(questBonusXp)
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {

        if (intent?.action == ACTION_STOP) {
            getSharedPreferences("known_prefs", MODE_PRIVATE)
                .edit()
                .putBoolean("bg_tracking_enabled", false)
                .apply()
            stopSelf()
            return START_NOT_STICKY
        }

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        )

        startLocationUpdates()
        return START_STICKY
    }

    private fun startLocationUpdates() {
        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }

        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5000L)
            .setMinUpdateIntervalMillis(3000L)
            .setMinUpdateDistanceMeters(15f)
            .build()

        fusedLocationClient.requestLocationUpdates(
            request,
            locationCallback,
            Looper.getMainLooper()
        )
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Known is exploring")
            .setContentText("Mapping new sectors in the background")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true) // Prevents accidental swipe-away while active
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    // Check if the device is running Android 8 or newer,
    // create a new notification category,
    // pin the notification silently (no one likes sound every time),
    // and register with Android to allow this all to work.
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Background Exploration",
                NotificationManager.IMPORTANCE_LOW // Persistent in shade without constant sound/vibration
            ).apply {
                description = "Shows while Known is actively mapping sectors in the background"
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        fusedLocationClient.removeLocationUpdates(locationCallback)
        serviceScope.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}