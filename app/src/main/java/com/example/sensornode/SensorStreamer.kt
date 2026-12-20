package com.example.sensornode

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/**
 * Streams Android sensors as JSON batches to [sink]. Every method must be called on [handler]'s thread
 * (sensor callbacks are delivered there as well).
 * Sample row = [tNs, v0, v1, ...], tNs relative to [baseNs]. Sequence numbers are per sensor and are
 * advanced even for batches that are dropped, so receivers can detect loss.
 */
class SensorStreamer(ctx: Context, private val handler: Handler, private val sink: (String) -> Unit) : SensorEventListener {
    private class Sample(val t: Long, val v: FloatArray)
    private class Buf { var nextSeq = 0L; var accuracy = 0; val samples = ArrayList<Sample>() }

    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    val baseNs = SystemClock.elapsedRealtimeNanos()
    val baseWallMs = System.currentTimeMillis()
    private val catalog = LinkedHashMap<String, Sensor>()
    private val idOf = HashMap<Int, String>()
    private val buffers = HashMap<String, Buf>()
    private var active = false

    var invalid = 0L

    init {
        val used = HashSet<String>()
        for (s in sm.getSensorList(Sensor.TYPE_ALL)) {
            var base = (s.stringType ?: "").removePrefix("android.sensor.").lowercase().replace(Regex("[^a-z0-9_.-]"), "_")
            if (base.isEmpty()) base = "type_${s.type}"
            if (s.isWakeUpSensor) base += "_wakeup"
            var id = base
            var n = 2
            while (!used.add(id)) { id = "${base}_$n"; n++ }
            catalog[id] = s
            idOf[s.id] = id
        }
    }

    private fun streamable(s: Sensor) =
        s.reportingMode == Sensor.REPORTING_MODE_CONTINUOUS || s.reportingMode == Sensor.REPORTING_MODE_ON_CHANGE

    private fun unitOf(type: Int) = when (type) {
        Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
        Sensor.TYPE_GRAVITY, Sensor.TYPE_LINEAR_ACCELERATION -> "m/s2"
        Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> "rad/s"
        Sensor.TYPE_MAGNETIC_FIELD, Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED -> "uT"
        Sensor.TYPE_LIGHT -> "lx"
        Sensor.TYPE_PRESSURE -> "hPa"
        Sensor.TYPE_PROXIMITY -> "cm"
        Sensor.TYPE_AMBIENT_TEMPERATURE -> "degC"
        Sensor.TYPE_RELATIVE_HUMIDITY -> "%"
        Sensor.TYPE_HEART_RATE -> "bpm"
        Sensor.TYPE_STEP_COUNTER -> "steps"
        else -> ""
    }

    fun catalogJson(): JSONArray {
        val a = JSONArray()
        for ((id, s) in catalog) a.put(JSONObject()
            .put("id", id).put("name", s.name ?: "").put("vendor", s.vendor ?: "")
            .put("typeName", s.stringType ?: "").put("unit", unitOf(s.type))
            .put("resolution", s.resolution.toDouble()).put("maxRange", s.maximumRange.toDouble())
            .put("minDelayUs", s.minDelay).put("fifoMax", s.fifoMaxEventCount)
            .put("powerMa", s.power.toDouble()).put("wakeUp", s.isWakeUpSensor)
            .put("streamable", streamable(s)))
        return a
    }

    private val flushTask = object : Runnable {
        override fun run() { flush(); if (active) handler.postDelayed(this, 100) }
    }

    fun start(ids: List<String>, periodUs: Int, maxLatencyUs: Int): String {
        stop()
        val ok = ArrayList<String>(); val bad = ArrayList<String>()
        for (id in ids) {
            val s = catalog[id] ?: continue
            if (!streamable(s)) continue
            buffers.getOrPut(id) { Buf() }
            val r = try { sm.registerListener(this, s, periodUs, maxLatencyUs, handler) } catch (e: SecurityException) { false }
            if (r) ok += id else bad += id
        }
        active = ok.isNotEmpty()
        if (active) handler.postDelayed(flushTask, 100)
        return "streaming ${ok.size} sensor(s)" + if (bad.isNotEmpty()) ", unavailable: ${bad.joinToString()}" else ""
    }

    fun stop() {
        sm.unregisterListener(this)
        handler.removeCallbacks(flushTask)
        active = false
        buffers.values.forEach { it.samples.clear() }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val id = idOf[e.sensor.id] ?: return
        val buf = buffers[id] ?: return
        for (x in e.values) if (x.isNaN() || x.isInfinite()) { invalid++; return }
        buf.accuracy = e.accuracy
        buf.samples.add(Sample(e.timestamp - baseNs, e.values.clone()))
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun flush() {
        val now = System.currentTimeMillis()
        for ((id, buf) in buffers) {
            if (buf.samples.isEmpty()) continue
            val list = ArrayList(buf.samples)
            buf.samples.clear()
            for (chunk in list.chunked(500)) {
                val seq = buf.nextSeq
                buf.nextSeq += chunk.size
                val rows = JSONArray()
                for (s in chunk) {
                    val row = JSONArray()
                    row.put(s.t)
                    for (v in s.v) row.put(java.lang.Float.toString(v).toDouble())
                    rows.put(row)
                }
                sink(JSONObject().put("type", "batch").put("sensorId", id).put("seq", seq)
                    .put("sentAtMs", now.toDouble()).put("baseWallMs", baseWallMs.toDouble())
                    .put("accuracy", buf.accuracy).put("samples", rows).toString())
            }
        }
    }
}
