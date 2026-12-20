import com.examtranslator.demo.ListenGate
import com.examtranslator.demo.ListenGate.Mode.*
fun check(name: String, got: ListenGate.Mode, want: ListenGate.Mode) { println((if (got == want) "PASS " else "FAIL ") + name + " -> " + got); if (got != want) System.exit(1) }
fun main() {
    // session #164: no USB card, phone mic, voice speaking
    check("phone mic, require USB, after 3 s", ListenGate.decide(false, true, 3000, true, 0, "auto"), PAUSED_NO_USB)
    check("phone mic, first 2 s (card being re-plugged)", ListenGate.decide(false, true, 2000, false, 99999, "auto"), LISTEN)
    check("demo REQUIRE_USB=0, phone mic, voice speaking", ListenGate.decide(false, false, 60000, true, 0, "auto"), MUTE_ECHO)
    check("demo, phone mic, 0.2 s after voice ended (room echo tail)", ListenGate.decide(false, false, 60000, false, 200, "auto"), MUTE_ECHO)
    check("demo, phone mic, 1 s after voice ended", ListenGate.decide(false, false, 60000, false, 1000, "auto"), LISTEN)
    check("USB card, voice speaking, guard auto (exam audio keeps flowing)", ListenGate.decide(true, true, 0, true, 0, "auto"), LISTEN)
    check("USB card, voice speaking, guard always (leaky card)", ListenGate.decide(true, true, 0, true, 0, "always"), MUTE_ECHO)
    check("phone mic, guard off, demo", ListenGate.decide(false, false, 0, true, 0, "off"), LISTEN)
}
