package io.github.jfuerth.wiimotetester

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Buttons as packed by the firmware: (core byte 0 << 8) | core byte 1. */
val BUTTONS = listOf(
    "Up" to 0x0800, "Down" to 0x0400, "Left" to 0x0100, "Right" to 0x0200,
    "A" to 0x0008, "B" to 0x0004, "-" to 0x0010, "Home" to 0x0080, "+" to 0x1000,
    "1" to 0x0002, "2" to 0x0001,
)

// MotionPlus: 14-bit values, ~8192 at rest. wiibrew: 8192/595 units per deg/s
// in slow mode; fast mode is 2000/440 times coarser.
private const val MP_SLOW_DPS_PER_UNIT = 595f / 8192f
private const val MP_FAST_FACTOR = 2000f / 440f
private const val MP_ZERO_SAMPLES = 40
const val GYRO_TEST_DPS = 90f   // each axis must exceed this in both directions
const val ACCEL_TEST_G = 0.8f   // each axis must see +/- this much gravity

enum class Tone { GOOD, BAD, WARN, INFO }

data class Verdict(val text: String, val tone: Tone)

data class Check(val label: String, val ok: Boolean)

/** State of the USB link to the dongle, as opposed to the dongle's own state. */
enum class Link { NO_DONGLE, NEEDS_PERMISSION, OPEN, ERROR }

/** Identity and detection results from the dongle's `info` message. */
data class RemoteInfo(
    val addr: String = "",
    val name: String = "",
    val ready: Boolean = false,
    val ext: Boolean = false,
    val extId: String = "",
    val extType: String = "",
    val mpPresent: Boolean = false,
    val mpActive: Boolean = false,
    val mpId: String = "",
    val calib: List<Int>? = null,
) {
    val isWiiRemotePlus get() = name.endsWith("-TR")

    companion object {
        fun from(m: JSONObject) = RemoteInfo(
            addr = m.str("addr"),
            name = m.str("name"),
            ready = m.optBoolean("ready"),
            ext = m.optBoolean("ext"),
            extId = m.str("ext_id"),
            extType = m.str("ext_type"),
            mpPresent = m.optBoolean("mp_present"),
            mpActive = m.optBoolean("mp_active"),
            mpId = m.str("mp_id"),
            calib = m.optJSONArray("calib")?.ints()?.takeIf { it.size == 6 },
        )
    }
}

data class RemoteStatus(val battery: Int? = null, val low: Boolean = false, val leds: Int? = null)

/** Immutable snapshot of everything the UI shows. */
data class TesterState(
    val link: Link = Link.NO_DONGLE,
    val linkDetail: String = "",
    val dongle: String = "",
    val scan: Boolean = true,
    val fw: String = "",
    val local: String = "",
    val verdict: Verdict = Verdict("", Tone.INFO),
    val connected: Boolean = false,
    val info: RemoteInfo = RemoteInfo(),
    val modelName: String = "",
    val batteryPct: Int? = null,
    val batteryLow: Boolean = false,
    val rate: Float = 0f,
    val leds: Int = 1,
    val rumble: Boolean = false,
    val buttons: Int = 0,
    val seenButtons: Int = 0,
    val accelRaw: List<Int>? = null,
    val accelG: List<Float>? = null,
    val accelMin: List<Float> = emptyList(),
    val accelMax: List<Float> = emptyList(),
    val gyroRaw: List<Int>? = null,
    val gyroCalibrating: Boolean = false,
    val gyroDps: List<Float> = emptyList(),
    val gyroMin: List<Float> = emptyList(),
    val gyroMax: List<Float> = emptyList(),
    val gyroSlow: List<Boolean> = emptyList(),
    val mpExtensionPlugged: Boolean = false,
    val nunchuk: List<Int>? = null,
    val extRaw: String? = null,
    val ir: List<Pair<Int, Int>> = emptyList(),
    val checks: List<Check> = emptyList(),
    val logs: List<String> = emptyList(),
)

/**
 * Everything we know about the dongle and the connected Wiimote. A port of the
 * Model class in host/wiimote_tester.py. Call it from one thread only.
 */
class TesterModel(private val clock: () -> Long = System::currentTimeMillis) {
    var link = Link.NO_DONGLE
        private set
    private var linkDetail = ""
    private var dongle = ""
    var scan = true
        private set
    private var local = ""
    private var fw = ""
    private val logs = ArrayDeque<String>()
    var rumble = false
    var leds = 1

    private var info = RemoteInfo()
    private var status = RemoteStatus()
    private var buttons = 0
    private var seenButtons = 0
    private var accel: List<Int>? = null
    private val accelMin = FloatArray(3)
    private val accelMax = FloatArray(3)
    private var ir: List<Pair<Int, Int>> = emptyList()
    private var irSeen = false
    private var mpRaw: List<Int>? = null
    private var mpFlags = 0
    private var mpZero: List<Int>? = null
    private val mpZeroSamples = mutableListOf<List<Int>>()
    private val mpDps = FloatArray(3)
    private val mpMin = FloatArray(3)
    private val mpMax = FloatArray(3)
    private val mpModesSeen = mutableSetOf<Boolean>()
    private var nunchuk: List<Int>? = null
    private var extRaw: String? = null
    private var rate = 0f
    private var rateT = clock()
    private var rateN = 0

    init {
        resetRemote()
    }

    val connected get() = dongle == "initializing" || dongle == "streaming"

    fun setLink(link: Link, detail: String = "") {
        if (link != Link.OPEN) {
            dongle = ""
            fw = ""
            resetRemote()
        }
        if (link != this.link || detail != linkDetail) {
            if (detail.isNotEmpty()) log(detail)
        }
        this.link = link
        linkDetail = detail
    }

    fun log(msg: String) {
        logs.addLast(TIME.get()!!.format(Date(clock())) + " " + msg)
        while (logs.size > 200) logs.removeFirst()
    }

    // ------------------------------------------------------------- messages
    fun handle(m: JSONObject) {
        when (m.optString("t")) {
            "hello" -> fw = m.optString("fw")
            "state" -> {
                val s = m.optString("s", "?")
                if ((s == "scanning" || s == "idle") && (connected || dongle == "connecting")) {
                    resetRemote()
                }
                dongle = s
                scan = m.optBoolean("scan", true)
                local = m.optString("local")
            }
            "log" -> log(m.optString("msg"))
            "info" -> info = RemoteInfo.from(m)
            "status" -> {
                status = RemoteStatus(
                    battery = if (m.has("bat")) m.optInt("bat") else null,
                    low = m.optInt("low") != 0,
                    leds = if (m.has("leds")) m.optInt("leds") else null,
                )
                status.leds?.let { leds = it }
            }
            "in" -> handleInput(m)
            "mem", "ack" -> log(m.toString())
        }
    }

    private fun handleInput(m: JSONObject) {
        rateN++
        val now = clock()
        if (now - rateT >= 1000) {
            rate = rateN * 1000f / (now - rateT)
            rateT = now
            rateN = 0
        }

        buttons = m.optInt("b")
        seenButtons = seenButtons or buttons
        m.optJSONArray("a")?.ints()?.takeIf { it.size == 3 }?.let { a ->
            accel = a
            accelG()?.let { g ->
                for (i in 0..2) {
                    accelMin[i] = min(accelMin[i], g[i])
                    accelMax[i] = max(accelMax[i], g[i])
                }
            }
        }
        m.optJSONArray("ir")?.let { pts ->
            ir = (0 until pts.length()).mapNotNull { i ->
                pts.optJSONArray(i)?.let { p -> p.optInt(0) to p.optInt(1) }
            }
            if (ir.isNotEmpty()) irSeen = true
        }
        m.optJSONArray("mp")?.ints()?.takeIf { it.size == 4 }?.let { handleMotionPlus(it) }
        m.optJSONArray("n")?.ints()?.let { nunchuk = it }
        if (m.has("e")) extRaw = m.optString("e")
    }

    private fun handleMotionPlus(mp: List<Int>) {
        val raw = mp.subList(0, 3)
        mpRaw = raw
        mpFlags = mp[3]
        val slow = slowFlags()
        mpModesSeen.addAll(slow)
        val zero = mpZero
        if (zero == null) {
            // Auto-zero from the first ~half second, assuming the remote sits still.
            if (slow.all { it }) mpZeroSamples.add(raw)
            if (mpZeroSamples.size >= MP_ZERO_SAMPLES) {
                mpZero = (0..2).map { i -> mpZeroSamples.map { it[i] }.sorted()[mpZeroSamples.size / 2] }
            }
            return
        }
        for (i in 0..2) {
            var d = (raw[i] - zero[i]) * MP_SLOW_DPS_PER_UNIT
            if (!slow[i]) d *= MP_FAST_FACTOR
            mpDps[i] = d
            mpMin[i] = min(mpMin[i], d)
            mpMax[i] = max(mpMax[i], d)
        }
    }

    private fun slowFlags() = listOf(mpFlags and 1 != 0, mpFlags and 2 != 0, mpFlags and 4 != 0)

    // ------------------------------------------------------------- actions
    fun zeroGyro() {
        mpZero = null
        mpZeroSamples.clear()
        mpMin.fill(0f)
        mpMax.fill(0f)
    }

    fun clearChecks() {
        seenButtons = 0
        accelMin.fill(9f)
        accelMax.fill(-9f)
        irSeen = false
        mpMin.fill(0f)
        mpMax.fill(0f)
        mpModesSeen.clear()
    }

    private fun resetRemote() {
        info = RemoteInfo()
        status = RemoteStatus()
        buttons = 0
        accel = null
        ir = emptyList()
        mpRaw = null
        mpFlags = 0
        mpDps.fill(0f)
        nunchuk = null
        extRaw = null
        rate = 0f
        rateN = 0
        rateT = clock()
        rumble = false
        zeroGyro()
        clearChecks()
    }

    // ------------------------------------------------------------- derived
    private fun accelG(): List<Float>? {
        val c = info.calib ?: return null
        val a = accel ?: return null
        return (0..2).map { i ->
            val span = c[3 + i] - c[i]
            if (span != 0) (a[i] - c[i]).toFloat() / span else 0f
        }
    }

    private fun modelName() = when {
        info.isWiiRemotePlus -> "Wii Remote Plus (RVL-CNT-01-TR)"
        info.name == "Nintendo RVL-CNT-01" -> "Wii Remote (RVL-CNT-01)"
        else -> info.name.ifEmpty { "?" }
    }

    private fun batteryPct() = status.battery?.let { (it * 100f / 0xC8).roundToInt().coerceIn(0, 100) }

    fun checks(): List<Check> {
        val out = mutableListOf<Check>()
        out += Check("All 11 buttons pressed", BUTTONS.all { (_, bit) -> seenButtons and bit != 0 })
        out += Check(
            "Accelerometer: ±1 g on X, Y and Z (turn it every way)",
            (0..2).all { accelMin[it] < -ACCEL_TEST_G && accelMax[it] > ACCEL_TEST_G },
        )
        out += Check("IR camera sees a light source", irSeen)
        if (info.mpActive) {
            listOf("yaw", "roll", "pitch").forEachIndexed { i, axis ->
                out += Check("Gyro $axis: rotate both ways", mpMin[i] < -GYRO_TEST_DPS && mpMax[i] > GYRO_TEST_DPS)
            }
            out += Check("Gyro slow and fast modes seen (shake it)", mpModesSeen.size == 2)
        }
        return out
    }

    fun verdict(): Verdict = when {
        link == Link.NO_DONGLE -> Verdict("Plug the ESP32 dongle into this phone (USB OTG)", Tone.INFO)
        link == Link.NEEDS_PERMISSION -> Verdict("Allow USB access to the dongle", Tone.INFO)
        link == Link.ERROR -> Verdict("Dongle connection failed: $linkDetail", Tone.BAD)
        dongle.isEmpty() -> Verdict("Waiting for the dongle…", Tone.INFO)
        !connected -> Verdict("Press 1+2 (or SYNC) on a Wii Remote to connect", Tone.INFO)
        !info.ready -> Verdict("Detecting…", Tone.INFO)
        info.mpActive -> {
            val where = if (info.isWiiRemotePlus) "built in (Wii Remote Plus)" else "external MotionPlus adapter"
            val gyroOk = checks().filter { it.label.startsWith("Gyro") }.all { it.ok }
            if (gyroOk) Verdict("MotionPlus PRESENT and WORKING: $where", Tone.GOOD)
            else Verdict("MotionPlus PRESENT ($where). Now rotate it to test the gyro", Tone.WARN)
        }
        info.mpPresent -> Verdict("MotionPlus answered but would not activate: suspect hardware", Tone.BAD)
        info.isWiiRemotePlus -> Verdict("NO MotionPlus, but it claims to be a Wii Remote Plus: fake or faulty", Tone.BAD)
        else -> Verdict("No MotionPlus (original Wii Remote without an adapter)", Tone.WARN)
    }

    fun snapshot(): TesterState {
        val zero = mpZero
        return TesterState(
            link = link,
            linkDetail = linkDetail,
            dongle = dongle,
            scan = scan,
            fw = fw,
            local = local,
            verdict = verdict(),
            connected = connected,
            info = info,
            modelName = modelName(),
            batteryPct = batteryPct(),
            batteryLow = status.low,
            rate = rate,
            leds = leds,
            rumble = rumble,
            buttons = buttons,
            seenButtons = seenButtons,
            accelRaw = accel,
            accelG = accelG(),
            accelMin = accelMin.toList(),
            accelMax = accelMax.toList(),
            gyroRaw = mpRaw,
            gyroCalibrating = mpRaw != null && zero == null,
            gyroDps = mpDps.toList(),
            gyroMin = mpMin.toList(),
            gyroMax = mpMax.toList(),
            gyroSlow = slowFlags(),
            mpExtensionPlugged = mpFlags and 8 != 0,
            nunchuk = nunchuk,
            extRaw = extRaw,
            ir = ir,
            checks = if (connected) checks() else emptyList(),
            logs = logs.toList(),
        )
    }

    companion object {
        private val TIME = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.US) }
    }
}

/** optString, but JSON null (the dongle's "no value") becomes "" rather than "null". */
private fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key)

private fun JSONArray.ints() = (0 until length()).map { optInt(it) }
