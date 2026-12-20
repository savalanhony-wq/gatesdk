package com.example.sensornode

import android.content.Context
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

/** Services the phone OWNER can enable. The web page can only use the ones enabled here. */
object Svc {
    const val SENSORS = "sensors"
    const val LOCATION = "location"
    const val TORCH = "torch"
    const val VIBRATE = "vibrate"
    val all = listOf(SENSORS, LOCATION, TORCH, VIBRATE)
}

object Cfg {
    private fun p(c: Context) = c.getSharedPreferences("node", Context.MODE_PRIVATE)

    fun port(c: Context) = p(c).getInt("port", 8080)
    fun setPort(c: Context, v: Int) = p(c).edit().putInt("port", v).apply()

    fun user(c: Context): String = p(c).getString("user", "admin") ?: "admin"
    fun setUser(c: Context, v: String) = p(c).edit().putString("user", v).apply()

    fun password(c: Context): String = p(c).getString("pass", null) ?: regenerate(c)
    fun setPassword(c: Context, v: String) = p(c).edit().putString("pass", v).apply()

    fun regenerate(c: Context): String {
        val alphabet = "abcdefghijkmnpqrstuvwxyz23456789"
        val r = SecureRandom()
        val s = (1..10).map { alphabet[r.nextInt(alphabet.length)] }.joinToString("")
        setPassword(c, s)
        return s
    }

    fun service(c: Context, name: String): Boolean = p(c).getBoolean("svc_$name", name == Svc.SENSORS)
    fun setService(c: Context, name: String, on: Boolean) = p(c).edit().putBoolean("svc_$name", on).apply()
}

object NodeState {
    @Volatile var running = false
    @Volatile var status = "Stopped"
    @Volatile var clients = 0
}

object Net {
    /** IPv4 addresses of this phone on all active interfaces (Wi-Fi, hotspot, USB tethering...). */
    fun ipv4(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress ?: "" }
            .filter { it.isNotEmpty() }
    } catch (e: Exception) { emptyList() }
}
