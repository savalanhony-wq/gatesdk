package com.example.sensornode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.io.IOException

class HubService : Service(), HubServer.Host {
    companion object {
        const val ACTION_START = "com.example.sensornode.START"
        const val ACTION_STOP = "com.example.sensornode.STOP"
        private const val CHANNEL = "node"
        private const val NOTIF_ID = 1
    }

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private var server: HubServer? = null
    private var streamer: SensorStreamer? = null
    private var location: LocationFeed? = null
    private var torch: Torch? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val statusTask = object : Runnable {
        override fun run() { statusTick(); handler.postDelayed(this, 2000) }
    }

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("node").also { it.start() }
        handler = Handler(thread.looper)
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Sensor Node server", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        startInForeground()
        if (server == null) startServer()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { server?.stop() } catch (e: Exception) { }
        server = null
        streamer?.stop(); location?.stop()
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (e: Exception) { }
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (e: Exception) { }
        NodeState.running = false; NodeState.status = "Stopped"; NodeState.clients = 0
        thread.quitSafely()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ start / notification

    private fun startServer() {
        val port = Cfg.port(this)
        val s = HubServer(this, port, Cfg.user(this), Cfg.password(this), this)
        try {
            s.start(60_000, false)
        } catch (e: IOException) {
            NodeState.status = "Cannot open port $port: ${e.message}"
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            return
        }
        server = s
        streamer = SensorStreamer(this, handler) { s.broadcast(it) }
        location = LocationFeed(this, handler) { s.broadcast(it) }
        torch = Torch(this)
        acquireLocks()
        NodeState.running = true
        NodeState.status = "Server running on port $port"
        handler.postDelayed(statusTask, 2000)
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SensorNode:server").apply { setReferenceCounted(false); acquire() }
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "SensorNode:wifi").apply { setReferenceCounted(false); acquire() }
    }

    private fun startInForeground() {
        val ip = Net.ipv4().firstOrNull() ?: "phone-ip"
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, HubService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("Sensor Node is running")
            .setContentText("http://$ip:${Cfg.port(this)}")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop", stop).build())
            .setOngoing(true)
            .build()
        val locOk = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        when {
            Build.VERSION.SDK_INT >= 34 -> {
                var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                if (locOk) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                startForeground(NOTIF_ID, n, t)
            }
            Build.VERSION.SDK_INT >= 29 && locOk -> startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else -> startForeground(NOTIF_ID, n)
        }
    }

    // ------------------------------------------------------------------ periodic reconciliation

    private fun services(): JSONObject {
        val o = JSONObject()
        for (n in Svc.all) o.put(n, Cfg.service(this, n))
        return o
    }

    /** Every 2 s: send status, and make sure running features match what the owner allows and who is connected. */
    private fun statusTick() {
        val s = server ?: return
        if (!Cfg.service(this, Svc.SENSORS)) streamer?.stop()
        val wantLoc = Cfg.service(this, Svc.LOCATION) && s.clientCount() > 0
        if (wantLoc) { if (location?.isStarted() != true) location?.start() } else location?.stop()
        s.broadcast(JSONObject().put("type", "status").put("t", System.currentTimeMillis().toDouble())
            .put("battery", DeviceInfo.battery(this)).put("services", services())
            .put("clients", s.clientCount())
            .put("invalid", streamer?.invalid ?: 0L).toString())
    }

    // ------------------------------------------------------------------ HubServer.Host

    override fun info(): JSONObject = JSONObject().put("device", DeviceInfo.name())
        .put("android", Build.VERSION.RELEASE).put("services", services())

    override fun hello(): JSONObject = JSONObject().put("type", "hello")
        .put("device", DeviceInfo.name()).put("android", Build.VERSION.RELEASE)
        .put("services", services())
        .put("baseWallMs", (streamer?.baseWallMs ?: 0L).toDouble())
        .put("sensors", if (Cfg.service(this, Svc.SENSORS)) streamer?.catalogJson() else org.json.JSONArray())

    override fun serviceEnabled(name: String) = Cfg.service(this, name)

    override fun onClients(count: Int) {
        NodeState.clients = count
        handler.post {
            if (count == 0) { streamer?.stop(); location?.stop() }   // nobody watching: save battery
            else statusTick()
        }
    }

    override fun onConfigure(sensors: List<String>, periodUs: Int, maxLatencyUs: Int) {
        handler.post {
            if (Cfg.service(this, Svc.SENSORS)) streamer?.start(sensors, periodUs, maxLatencyUs)
        }
    }

    override fun torch(on: Boolean) = torch?.set(on) ?: false
    override fun vibrate(ms: Long) = Haptics.vibrate(this, ms)
}
