import com.examtranslator.demo.*
fun chk(n: String, ok: Boolean) { println((if (ok) "PASS " else "FAIL ") + n); if (!ok) System.exit(1) }
fun main() {
    chk("rate 1.0 when voice keeps up", VoiceBacklog.rateFor(2_000) == 1.0f)
    chk("rate 1.3 at 8 s behind", VoiceBacklog.rateFor(8_000) == 1.3f)
    chk("rate capped 1.5", VoiceBacklog.rateFor(60_000) == 1.5f)
    chk("catch up above 15 s", VoiceBacklog.mustCatchUp(16_000, 15_000) && !VoiceBacklog.mustCatchUp(14_000, 15_000))
    chk("TTS_MAX_LAG_SEC=0 never skips", !VoiceBacklog.mustCatchUp(600_000, 0))
    val q = VoiceBacklog(10.0)
    q.queued("a", "x".repeat(100), 1.0f, VoiceBacklog.key("Isn't he playing cricket."))
    chk("backlog 10 s for 100 chars at 10 c/s", q.backlogMs(0) == 10_000L)
    chk("repeat detected (punctuation/case ignored)", q.isWaiting(VoiceBacklog.key("isn't he PLAYING cricket")))
    q.started("a", 1_000)
    chk("backlog counts down while speaking", q.backlogMs(6_000) == 5_000L)
    chk("no longer 'waiting' once it is spoken", !q.isWaiting(VoiceBacklog.key("Isn't he playing cricket.")))
    q.ended("a", 1_000 + 20_000)   // 100 chars took 20 s -> 5 c/s
    chk("learns a slower voice", q.charsPerSec < 10.0)
    q.queued("b", "y".repeat(50), 1.0f, "k1"); q.queued("b#2", "z".repeat(50), 1.0f, null)
    chk("waiting sentences counts sentences, not pieces", q.waitingSentences() == 1)
    q.clear(); chk("clear empties the backlog", q.backlogMs(0) == 0L)
    chk("short sentence keeps 280 ms pause", SegmentPolicy.pauseFor(3_000, 280) == 280)
    chk("7 s sentence -> 160 ms", SegmentPolicy.pauseFor(7_000, 280) == 160)
    chk("12 s sentence -> 100 ms", SegmentPolicy.pauseFor(12_000, 280) == 100)
    chk("pause cut 0 (off) stays off", SegmentPolicy.pauseFor(12_000, 0) == 0)
}
