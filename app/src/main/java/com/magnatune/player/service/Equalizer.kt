package com.magnatune.player.service

import android.content.Context
import android.content.SharedPreferences
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 10-band graphic equalizer (Settings → Equalizer). The same bands, presets and filter math as the
 * web player and the iOS app: the shared spec is docs/equalizer.md in the navim4 repo
 * (johnbuckman/magnatune4) — change it there first.
 *
 * Process-wide singleton: the UI changes it, and every [EqAudioProcessor] (one per ExoPlayer in
 * [CrossfadePlayer]) reads the latest [params] on the audio thread. We deliberately don't use
 * android.media.audiofx.Equalizer: its bands and ranges vary by device and it is unreliable on
 * non-GMS tablets. Stored on this device only (no cloud sync — John, 2026-12-09).
 */
object Equalizer {
    val BANDS = doubleArrayOf(31.0, 62.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
    const val Q = 1.41
    const val MIN_DB = -12.0
    const val MAX_DB = 12.0
    const val CUSTOM = "Custom"
    val PRESETS: List<Pair<String, List<Double>>> = listOf(
        "Flat" to listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
        "Bass Boost" to listOf(6.0, 5.0, 4.0, 2.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0),
        "Bass Reducer" to listOf(-6.0, -5.0, -4.0, -2.0, -0.5, 0.0, 0.0, 0.0, 0.0, 0.0),
        "Treble Boost" to listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.5, 2.0, 4.0, 5.0, 6.0),
        "Treble Reducer" to listOf(0.0, 0.0, 0.0, 0.0, 0.0, -0.5, -2.0, -4.0, -5.0, -6.0),
        "Vocal" to listOf(-2.0, -2.0, -1.0, 0.0, 2.0, 3.5, 3.5, 2.0, 0.0, -1.0),
        "Classical" to listOf(3.0, 2.5, 1.5, 0.0, 0.0, 0.0, 0.0, 1.0, 2.0, 3.0),
        "Jazz" to listOf(3.0, 2.0, 1.0, 1.5, -1.0, -1.0, 0.0, 1.0, 2.0, 3.0),
        "Rock" to listOf(4.5, 3.5, 2.0, 0.0, -1.0, -1.0, 0.5, 2.5, 3.5, 4.0),
        "Pop" to listOf(-1.0, 0.0, 1.5, 3.0, 3.5, 2.5, 0.5, -0.5, -1.0, -1.0),
        "Electronic" to listOf(4.5, 4.0, 1.5, 0.0, -1.5, 1.0, 0.5, 1.0, 4.0, 4.5),
        "Acoustic" to listOf(3.0, 3.0, 2.0, 1.0, 1.5, 1.0, 2.0, 2.5, 2.0, 1.5),
        "Loudness" to listOf(6.0, 4.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 3.0, 4.0),
        "Late Night" to listOf(-4.0, -3.0, -1.0, 0.0, 1.0, 2.0, 2.0, 1.0, 0.0, -1.0),
        "Small Speakers" to listOf(-6.0, -4.0, 0.0, 3.0, 2.0, 1.0, 0.0, 1.0, 2.0, 1.0),
    )

    data class UserPreset(val name: String, val gains: List<Double>)
    /** Same shape as the web's localStorage value and iOS's UserDefaults JSON. */
    data class State(
        val enabled: Boolean = false,
        val gains: List<Double> = List(10) { 0.0 },
        val preset: String = "Flat",
        val boost: Double = 0.0,          // Overall boost, dB (pre-gain before the bands)
        val user: List<UserPreset> = emptyList(),
    )
    /** What the audio thread reads: immutable, swapped atomically. */
    class Params(val enabled: Boolean, val gains: DoubleArray, val preGain: Double, val generation: Long)

    private const val KEY = "eq.state"
    private var prefs: SharedPreferences? = null
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    @Volatile var params = Params(false, DoubleArray(10), 1.0, 0)
        private set

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
        prefs = p
        _state.value = runCatching { decode(JSONObject(p.getString(KEY, null) ?: "{}")) }.getOrDefault(State())
        publish()
    }

    // ---- reading ----

    val label: String get() = state.value.let { if (it.enabled) it.preset else "Off" }
    fun builtin(name: String): List<Double>? = PRESETS.firstOrNull { it.first == name }?.second
    fun userPreset(name: String): UserPreset? = state.value.user.firstOrNull { it.name == name }
    fun clamp(g: Double): Double = max(MIN_DB, min(MAX_DB, (g * 2).roundToInt() / 2.0))

    /** The preset whose gains equal [g] exactly (user presets first), else "Custom". */
    fun nameFor(g: List<Double>, s: State = state.value): String =
        s.user.firstOrNull { it.gains == g }?.name ?: PRESETS.firstOrNull { it.second == g }?.first ?: CUSTOM

    // ---- filter math (RBJ cookbook peaking; identical to Web Audio's "peaking" biquad) ----

    /** Normalised biquad coefficients b0, b1, b2, a1, a2 written into [out] at [at]. */
    fun coefficients(f0: Double, gainDb: Double, fs: Double, out: DoubleArray, at: Int) {
        val a = 10.0.pow(gainDb / 40)
        val w0 = 2 * PI * f0 / fs
        val alpha = sin(w0) / (2 * Q)
        val c = cos(w0)
        val a0 = 1 + alpha / a
        out[at] = (1 + alpha * a) / a0; out[at + 1] = -2 * c / a0; out[at + 2] = (1 - alpha * a) / a0
        out[at + 3] = -2 * c / a0; out[at + 4] = (1 - alpha / a) / a0
    }

    /** Combined magnitude response in dB at frequency [f] (fs 48 kHz): the curve + headroom. */
    fun responseDb(gains: List<Double>, f: Double, fs: Double = 48000.0): Double {
        val w = 2 * PI * f / fs
        val c1 = cos(w); val s1 = sin(w); val c2 = cos(2 * w); val s2 = sin(2 * w)
        val k = DoubleArray(5)
        var db = 0.0
        for (i in 0 until 10) {
            if (gains[i] == 0.0 || BANDS[i] >= 0.45 * fs) continue
            coefficients(BANDS[i], gains[i], fs, k, 0)
            val nr = k[0] + k[1] * c1 + k[2] * c2; val ni = -(k[1] * s1 + k[2] * s2)
            val dr = 1 + k[3] * c1 + k[4] * c2; val di = -(k[3] * s1 + k[4] * s2)
            db += 10 * log10((nr * nr + ni * ni) / (dr * dr + di * di))
        }
        return db
    }

    fun frequencyGrid(n: Int = 128): List<Double> = List(n) { 20.0 * 1000.0.pow(it / (n - 1.0)) }
    /** Pre-gain in dB before the bands: the Overall boost, only while EQ is on. */
    fun preGainDb(s: State = state.value): Double = if (s.enabled) s.boost else 0.0
    /** The biggest band boost; "Avoid distortion" sets the Overall boost to minus this. */
    fun maxBoost(s: State = state.value): Double = max(0.0, s.gains.maxOrNull() ?: 0.0)
    const val BOOST_MIN = -24.0
    const val BOOST_MAX = 12.0
    fun clampBoost(g: Double): Double = (Math.rint(g * 2) / 2).coerceIn(BOOST_MIN, BOOST_MAX)

    // ---- actions ----

    fun setEnabled(on: Boolean) = update { it.copy(enabled = on) }
    fun setGain(i: Int, g: Double) = update { s ->
        val gains = s.gains.toMutableList().also { it[i] = clamp(g) }
        s.copy(gains = gains, preset = nameFor(gains, s))
    }
    fun usePreset(name: String) = update { s ->
        val g = s.user.firstOrNull { it.name == name }?.gains ?: builtin(name) ?: return@update s
        s.copy(gains = g, preset = name)
    }
    fun setBoost(db: Double) = update { it.copy(boost = clampBoost(db)) }
    fun avoidDistortion() = update { it.copy(boost = clampBoost(-maxBoost(it))) }

    enum class NameError { INVALID, BUILTIN, EXISTS }

    private fun check(name: String, current: String? = null): Pair<String?, NameError?> {
        val n = name.trim()
        if (n.isEmpty() || n.length > 40) return null to NameError.INVALID
        if (n == CUSTOM || builtin(n) != null) return null to NameError.BUILTIN
        if (n != current && userPreset(n) != null) return null to NameError.EXISTS
        return n to null
    }

    /** Saves the current sliders as [name]. EXISTS means: ask, then call again with overwrite. */
    fun saveAs(name: String, overwrite: Boolean = false): NameError? {
        val (n, err) = check(name, if (overwrite) name.trim() else null)
        if (n == null) return err
        update { s ->
            val user = if (s.user.any { it.name == n }) s.user.map { if (it.name == n) it.copy(gains = s.gains) else it }
                       else s.user + UserPreset(n, s.gains)
            s.copy(user = user, preset = n)
        }
        return null
    }

    fun rename(old: String, name: String): NameError? {
        if (userPreset(old) == null) return NameError.INVALID
        val (n, err) = check(name, old)
        if (n == null) return err
        update { s -> s.copy(user = s.user.map { if (it.name == old) it.copy(name = n) else it },
                             preset = if (s.preset == old) n else s.preset) }
        return null
    }

    fun delete(name: String) = update { s ->
        val user = s.user.filter { it.name != name }
        val next = s.copy(user = user)
        if (s.preset == name) next.copy(preset = nameFor(s.gains, next)) else next
    }

    @Synchronized
    private fun update(fn: (State) -> State) {
        _state.value = fn(_state.value)
        prefs?.edit()?.putString(KEY, encode(_state.value).toString())?.apply()
        publish()
    }

    private fun publish() {
        val s = _state.value
        params = Params(s.enabled, s.gains.toDoubleArray(), 10.0.pow(preGainDb(s) / 20), params.generation + 1)
    }

    // ---- JSON ----

    private fun encode(s: State) = JSONObject().apply {
        put("enabled", s.enabled)
        put("gains", JSONArray(s.gains))
        put("preset", s.preset)
        put("boost", s.boost)
        put("user", JSONArray(s.user.map { JSONObject().put("name", it.name).put("gains", JSONArray(it.gains)) }))
    }

    private fun gainsOf(a: JSONArray?): List<Double>? =
        if (a == null || a.length() != 10) null else List(10) { clamp(a.optDouble(it, 0.0)) }

    private fun decode(o: JSONObject): State {
        val users = o.optJSONArray("user")
        return State(
            enabled = o.optBoolean("enabled", false),
            gains = gainsOf(o.optJSONArray("gains")) ?: List(10) { 0.0 },
            preset = o.optString("preset", "Flat"),
            boost = clampBoost(o.optDouble("boost", 0.0).takeIf { !it.isNaN() } ?: 0.0),
            user = if (users == null) emptyList() else (0 until users.length()).mapNotNull { i ->
                val u = users.optJSONObject(i) ?: return@mapNotNull null
                val g = gainsOf(u.optJSONArray("gains")) ?: return@mapNotNull null
                UserPreset(u.optString("name"), g).takeIf { it.name.isNotBlank() }
            },
        )
    }
}

/**
 * Media3 audio processor that runs [Equalizer] on 16-bit or float PCM: 10 cascaded peaking
 * biquads per channel (transposed direct form II, double precision). Always active for those
 * encodings so switching EQ on/off needs no flush; while off it copies the buffer through.
 * Placed before the AirPlay tee in [CrossfadePlayer], so AirPlay hears the EQ too.
 */
@UnstableApi
class EqAudioProcessor : BaseAudioProcessor() {
    private var channels = 0
    private var sampleRate = 44100.0
    private var seen = -1L
    private var enabled = false
    private var preGain = 1.0
    private val coef = DoubleArray(50)
    private val active = BooleanArray(10)
    private var z = DoubleArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        channels = inputAudioFormat.channelCount
        sampleRate = inputAudioFormat.sampleRate.toDouble().takeIf { it > 0 } ?: 44100.0
        z = DoubleArray(channels * 20)
        seen = -1L
    }

    override fun onReset() { z = DoubleArray(0); channels = 0; seen = -1L }

    private fun refresh() {
        val p = Equalizer.params
        if (p.generation == seen) return
        seen = p.generation
        enabled = p.enabled
        preGain = p.preGain
        for (b in 0 until 10) {
            active[b] = p.gains[b] != 0.0 && Equalizer.BANDS[b] < 0.45 * sampleRate
            if (active[b]) Equalizer.coefficients(Equalizer.BANDS[b], p.gains[b], sampleRate, coef, b * 5)
        }
    }

    private fun filter(xIn: Double, ch: Int): Double {
        var x = xIn * preGain
        val zc = ch * 20
        for (b in 0 until 10) {
            if (!active[b]) continue
            val c = b * 5; val s = zc + b * 2
            val y = coef[c] * x + z[s]
            z[s] = coef[c + 1] * x - coef[c + 3] * y + z[s + 1]
            z[s + 1] = coef[c + 2] * x - coef[c + 4] * y
            x = y
        }
        return x
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        refresh()
        val out = replaceOutputBuffer(size)
        if (!enabled || channels == 0) {
            out.put(inputBuffer)
            out.flip()
            if (EqSpectrumFeed.active) EqSpectrumFeed.write(out.duplicate().order(ByteOrder.nativeOrder()), inputAudioFormat.encoding, channels, sampleRate)
            return
        }
        inputBuffer.order(ByteOrder.nativeOrder())
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            var ch = 0
            while (inputBuffer.remaining() >= 2) {
                val y = filter(inputBuffer.short.toDouble(), ch)
                out.putShort(y.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                ch = if (ch + 1 == channels) 0 else ch + 1
            }
        } else {
            var ch = 0
            while (inputBuffer.remaining() >= 4) {
                out.putFloat(filter(inputBuffer.float.toDouble(), ch).toFloat())
                ch = if (ch + 1 == channels) 0 else ch + 1
            }
        }
        out.flip()
        if (EqSpectrumFeed.active) EqSpectrumFeed.write(out.duplicate().order(ByteOrder.nativeOrder()), inputAudioFormat.encoding, channels, sampleRate)
    }
}

/**
 * Post-EQ samples for the Equalizer screen's live spectrum: [EqAudioProcessor] writes a mono mix
 * into a ring buffer while [active] (the screen is open); the UI copies out the latest samples.
 * Note the processor runs ahead of the speaker by the AudioTrack buffer, so the display can lead
 * the sound slightly.
 */
object EqSpectrumFeed {
    const val SIZE = 16384
    @Volatile var active = false
    private val ring = FloatArray(SIZE)
    private var pos = 0
    private var sampleRate = 44100.0
    private var lastWrite = 0L

    @Synchronized
    fun write(b: ByteBuffer, encoding: Int, channels: Int, sr: Double) {
        if (channels <= 0) return
        sampleRate = sr
        if (encoding == C.ENCODING_PCM_16BIT) {
            while (b.remaining() >= 2 * channels) {
                var v = 0f
                for (c in 0 until channels) v += b.short / 32768f
                ring[pos] = v / channels; pos = (pos + 1) and (SIZE - 1)
            }
        } else {
            while (b.remaining() >= 4 * channels) {
                var v = 0f
                for (c in 0 until channels) v += b.float
                ring[pos] = v / channels; pos = (pos + 1) and (SIZE - 1)
            }
        }
        lastWrite = System.nanoTime()
    }

    /** The latest [n] samples, oldest first, and the sample rate; null if nothing for 0.4 s. */
    @Synchronized
    fun latest(n: Int, out: FloatArray): Double? {
        if (System.nanoTime() - lastWrite > 400_000_000L) return null
        var j = (pos - n) and (SIZE - 1)
        for (i in 0 until n) { out[i] = ring[j]; j = (j + 1) and (SIZE - 1) }
        return sampleRate
    }
}

/**
 * The spectrum display's analysis, the same as the web and iOS apps: an 8192-point FFT (Blackman
 * window, magnitudes / N, smoothed 0.55 over time) summed into 31 third-octave bands
 * (20 Hz–20 kHz), each mapped −72…−6 dB to 0…1, with fast attack, slow release and peak caps.
 */
class EqSpectrumMeter {
    companion object {
        const val BAND_COUNT = 31
        val BANDS = DoubleArray(BAND_COUNT) { 20.0 * 2.0.pow(it / 3.0) }
    }
    private val n = 8192
    private val input = FloatArray(n)
    private val window = DoubleArray(n) { 0.42 - 0.5 * cos(2 * PI * it / n) + 0.08 * cos(4 * PI * it / n) }
    private val re = DoubleArray(n)
    private val im = DoubleArray(n)
    private val mag = DoubleArray(n / 2)
    private val bitrev = IntArray(n).also { br ->
        val bits = 13
        for (i in 0 until n) { var x = i; var r = 0; repeat(bits) { r = (r shl 1) or (x and 1); x = x shr 1 }; br[i] = r }
    }
    val levels = FloatArray(BAND_COUNT)
    val peaks = FloatArray(BAND_COUNT)
    private val peakTime = LongArray(BAND_COUNT)

    private fun fft() {
        for (i in 0 until n) { val j = bitrev[i]; if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t } }
        var len = 2
        while (len <= n) {
            val ang = -2 * PI / len
            val wr = cos(ang); val wi = kotlin.math.sin(ang)
            var i = 0
            while (i < n) {
                var cr = 1.0; var ci = 0.0
                for (k in 0 until len / 2) {
                    val a = i + k; val b = a + len / 2
                    val tr = re[b] * cr - im[b] * ci; val ti = re[b] * ci + im[b] * cr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                    val ncr = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** Advance one frame; false when everything has fallen to zero (nothing to draw). */
    fun step(nowNanos: Long): Boolean {
        val sr = EqSpectrumFeed.latest(n, input)
        val raw = FloatArray(BAND_COUNT)
        if (sr != null) {
            for (i in 0 until n) { re[i] = input[i] * window[i]; im[i] = 0.0 }
            fft()
            for (k in 0 until n / 2) {
                val m = kotlin.math.sqrt(re[k] * re[k] + im[k] * im[k]) / n
                mag[k] = 0.55 * mag[k] + 0.45 * m
            }
            val bin = sr / n; val last = n / 2 - 1
            for (i in 0 until BAND_COUNT) {
                val f = BANDS[i]
                val k0 = min(last, max(1, (f / 2.0.pow(1 / 6.0) / bin).toInt()))
                val k1 = max(k0, min(last, kotlin.math.ceil(f * 2.0.pow(1 / 6.0) / bin).toInt()))
                var p = 0.0
                for (k in k0..k1) p += mag[k] * mag[k]
                raw[i] = ((10 * log10(p + 1e-12) + 72) / 66).toFloat().coerceIn(0f, 1f)
            }
        } else mag.fill(0.0)
        var any = false
        for (i in 0 until BAND_COUNT) {
            levels[i] = if (raw[i] > levels[i]) raw[i] else max(raw[i], levels[i] - 0.025f)
            if (levels[i] >= peaks[i]) { peaks[i] = levels[i]; peakTime[i] = nowNanos }
            else if (nowNanos - peakTime[i] > 600_000_000L) peaks[i] = max(levels[i], peaks[i] - 0.012f)
            if (levels[i] > 0.001f || peaks[i] > 0.001f) any = true
        }
        return any
    }
}
