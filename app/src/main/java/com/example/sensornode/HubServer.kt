package com.example.sensornode

import android.content.Context
import android.util.Base64
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import fi.iki.elonen.NanoHTTPD.newFixedLengthResponse
import fi.iki.elonen.NanoWSD
import fi.iki.elonen.NanoWSD.WebSocket
import fi.iki.elonen.NanoWSD.WebSocketFrame
import fi.iki.elonen.NanoWSD.WebSocketFrame.CloseCode
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Web server running ON the phone.
 *  - HTTP Basic authentication (user/password shown in the app) on every request
 *  - only private-network clients are accepted (10.x, 172.16-31.x, 192.168.x, link-local, loopback)
 *  - 5 failed logins from one address lock that address for 60 s
 *  - WebSocket needs a short-lived token obtained through an authenticated request
 *  - POST requests must carry the header X-Requested-With: msh (blocks cross-site form posts)
 */
class HubServer(
    private val ctx: Context,
    port: Int,
    private val user: String,
    private val pass: String,
    private val host: Host
) : NanoWSD(port) {

    interface Host {
        fun info(): JSONObject
        fun hello(): JSONObject
        fun serviceEnabled(name: String): Boolean
        fun onClients(count: Int)
        fun onConfigure(sensors: List<String>, periodUs: Int, maxLatencyUs: Int)
        fun torch(on: Boolean): Boolean
        fun vibrate(ms: Long): Boolean
    }

    private class Fail(var count: Int = 0, var until: Long = 0)

    private val clients = CopyOnWriteArraySet<Client>()
    private val tokens = ConcurrentHashMap<String, Long>()
    private val fails = ConcurrentHashMap<String, Fail>()
    private val rnd = SecureRandom()

    fun broadcast(text: String) { for (c in clients) c.offer(text) }
    fun clientCount() = clients.size

    // ------------------------------------------------------------------ HTTP

    override fun serveHttp(session: IHTTPSession): Response {
        val ip = session.remoteIpAddress ?: ""
        if (!isPrivate(ip)) return text(Status.FORBIDDEN, "Only clients on the local network are allowed.")
        val now = System.currentTimeMillis()
        val f = fails[ip]
        if (f != null && f.until > now) return text(Status.FORBIDDEN, "Too many failed logins. Try again in a minute.")

        if (!authorized(session)) {
            if (session.headers["authorization"] != null) {
                val fl = fails.getOrPut(ip) { Fail() }
                fl.count++
                if (fl.count >= 5) { fl.count = 0; fl.until = now + 60_000 }
            }
            return text(Status.UNAUTHORIZED, "Login required").also {
                it.addHeader("WWW-Authenticate", "Basic realm=\"Sensor Node\", charset=\"UTF-8\"")
            }
        }
        fails.remove(ip)

        val uri = session.uri
        return when {
            session.method == Method.GET && (uri == "/" || uri == "/index.html") -> {
                val html = String(ctx.assets.open("web/index.html").readBytes(), Charsets.UTF_8)
                newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", html).also { it.addHeader("Cache-Control", "no-store") }
            }
            session.method == Method.GET && uri == "/api/info" -> json(host.info())
            session.method == Method.GET && uri == "/api/token" -> json(JSONObject().put("token", newToken()))
            session.method == Method.POST && uri == "/api/torch" -> post(session) { b ->
                if (!host.serviceEnabled(Svc.TORCH)) denied("torch")
                else json(JSONObject().put("ok", host.torch(b.optBoolean("on"))))
            }
            session.method == Method.POST && uri == "/api/vibrate" -> post(session) { b ->
                if (!host.serviceEnabled(Svc.VIBRATE)) denied("vibrate")
                else json(JSONObject().put("ok", host.vibrate(b.optLong("ms", 300))))
            }
            else -> text(Status.NOT_FOUND, "Not found")
        }
    }

    private fun post(session: IHTTPSession, block: (JSONObject) -> Response): Response {
        if (session.headers["x-requested-with"] != "msh") return text(Status.FORBIDDEN, "Missing X-Requested-With header")
        val body = try {
            val files = HashMap<String, String>()
            session.parseBody(files)
            JSONObject(files["postData"] ?: "{}")
        } catch (e: Exception) { return text(Status.BAD_REQUEST, "Invalid body") }
        return block(body)
    }

    private fun denied(name: String) = text(Status.FORBIDDEN, "Service '$name' is switched off in the phone app.")
    private fun text(s: Status, t: String) = newFixedLengthResponse(s, "text/plain; charset=utf-8", t)
    private fun json(o: JSONObject) = newFixedLengthResponse(Status.OK, "application/json; charset=utf-8", o.toString())

    private fun authorized(session: IHTTPSession): Boolean {
        val h = session.headers["authorization"] ?: return false
        if (!h.startsWith("Basic ")) return false
        val dec = try { String(Base64.decode(h.substring(6).trim(), Base64.DEFAULT), Charsets.UTF_8) } catch (e: Exception) { return false }
        val i = dec.indexOf(':')
        if (i < 0) return false
        return eq(dec.substring(0, i), user) and eq(dec.substring(i + 1), pass)
    }

    private fun eq(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

    private fun newToken(): String {
        val now = System.currentTimeMillis()
        tokens.entries.removeIf { it.value < now }
        val b = ByteArray(24); rnd.nextBytes(b)
        val t = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        tokens[t] = now + 12 * 3600_000L
        return t
    }

    private fun isPrivate(raw: String): Boolean = try {
        val a = InetAddress.getByName(raw.substringBefore('%').removePrefix("/"))
        val b = a.address
        a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress ||
            (b.size == 16 && (b[0].toInt() and 0xFE) == 0xFC)      // IPv6 unique-local fc00::/7
    } catch (e: Exception) { false }

    // ------------------------------------------------------------------ WebSocket

    override fun openWebSocket(handshake: IHTTPSession): WebSocket {
        val token = handshake.parameters["token"]?.firstOrNull()
        val valid = token != null && (tokens[token] ?: 0) > System.currentTimeMillis() &&
            isPrivate(handshake.remoteIpAddress ?: "")
        return if (valid) Client(handshake) else Rejected(handshake)
    }

    private inner class Rejected(h: IHTTPSession) : WebSocket(h) {
        override fun onOpen() { try { close(CloseCode.PolicyViolation, "unauthorized", false) } catch (e: IOException) { } }
        override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {}
        override fun onMessage(message: WebSocketFrame?) {}
        override fun onPong(pong: WebSocketFrame?) {}
        override fun onException(exception: IOException?) {}
    }

    /** One browser. Messages go through a bounded queue so a slow browser can never block the sensor thread. */
    private inner class Client(h: IHTTPSession) : WebSocket(h) {
        private val q = LinkedBlockingQueue<String>(300)
        @Volatile private var alive = true

        fun offer(s: String) { if (alive) q.offer(s) }   // full queue: batch dropped, receiver sees a seq gap

        override fun onOpen() {
            clients.add(this)
            host.onClients(clients.size)
            Thread {
                try { while (alive) { val m = q.poll(1, TimeUnit.SECONDS); if (m != null) send(m) } }
                catch (e: Exception) { }
                finally { alive = false; try { close(CloseCode.GoingAway, "", false) } catch (e: IOException) { } }
            }.apply { isDaemon = true; start() }
            offer(host.hello().toString())
        }

        override fun onClose(code: CloseCode?, reason: String?, initiatedByRemote: Boolean) {
            alive = false
            clients.remove(this)
            host.onClients(clients.size)
        }

        override fun onMessage(message: WebSocketFrame) {
            try {
                val o = JSONObject(message.textPayload)
                when (o.optString("type")) {
                    "ping" -> offer(JSONObject().put("type", "pong").put("t", o.optDouble("t"))
                        .put("deviceMs", System.currentTimeMillis().toDouble()).toString())
                    "configure" -> {
                        val a: JSONArray = o.optJSONArray("sensors") ?: JSONArray()
                        val ids = (0 until a.length()).map { a.getString(it) }
                        host.onConfigure(ids,
                            o.optInt("periodUs", 20_000).coerceIn(1000, 1_000_000),
                            o.optInt("maxLatencyUs", 50_000).coerceIn(0, 1_000_000))
                    }
                }
            } catch (e: Exception) { /* ignore malformed message */ }
        }

        override fun onPong(pong: WebSocketFrame?) {}
        override fun onException(exception: IOException?) { alive = false }
    }
}
