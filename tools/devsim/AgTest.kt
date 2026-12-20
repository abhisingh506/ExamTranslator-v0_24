import com.examtranslator.demo.*
import kotlin.random.Random
import kotlin.math.*

/** Blocks of 100 ms: noise at floorDb always, speech at speechDb 3 s on / 2 s off. */
fun block(r: Random, floorDb: Double, speechDb: Double?, t: Int): ShortArray {
    val nAmp = 32768 * 10.0.pow(floorDb / 20) * sqrt(3.0)
    val sAmp = if (speechDb != null) 32768 * 10.0.pow(speechDb / 20) * sqrt(2.0) else 0.0
    return ShortArray(1600) { i -> ((r.nextDouble() * 2 - 1) * nAmp + sAmp * sin(2 * PI * 300 * (t * 1600 + i) / 16000.0)).roundToInt().coerceIn(-32768, 32767).toShort() }
}
fun run(name: String, floorDb: Double, speechDb: Double?) {
    val r = Random(1); val out = ShortArray(1600)
    val newG = AutoGain(); val oldG = AutoGainOld()
    var nSpeech = 0; var newHit = 0; var oldHit = 0; var newFalse = 0; var oldFalse = 0; var nQuiet = 0
    for (t in 0 until 600) {        // 60 s
        val on = speechDb != null && (t % 50) < 30
        val b = block(r, floorDb, if (on) speechDb else null, t)
        newG.process(b, out, 1600); oldG.process(b, out, 1600)
        if (on) { nSpeech++; if (newG.isSpeech) newHit++; if (oldG.isSpeech) oldHit++ } else { nQuiet++; if (newG.isSpeech) newFalse++; if (oldG.isSpeech) oldFalse++ }
    }
    println("%-46s speech seen: old %3d%%  new %3d%% | false 'speech' in quiet: old %2d%%  new %2d%% | gain: old %.1fx  new %.1fx".format(name,
        if (nSpeech > 0) oldHit * 100 / nSpeech else 0, if (nSpeech > 0) newHit * 100 / nSpeech else 0,
        oldFalse * 100 / max(1, nQuiet), newFalse * 100 / max(1, nQuiet), oldG.gain, newG.gain))
}
fun main() {
    run("#176 Xiaomi weak card (floor -67, voice -54)", -67.0, -54.0)
    run("weak, slightly better (floor -67, voice -50)", -67.0, -50.0)
    run("normal USB (floor -56, voice -20)", -56.0, -20.0)
    run("cable unplugged: hiss only (floor -80)", -80.0, null)
    run("noisy unplugged card (floor -66)", -66.0, null)
}
