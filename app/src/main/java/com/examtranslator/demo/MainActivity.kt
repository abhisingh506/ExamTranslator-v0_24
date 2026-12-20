package com.examtranslator.demo

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Exam Translator DEMO v0.21 — device dashboard, fully controlled by the admin panel.
 *
 * v0.21 (sessions #164, #166): a session no longer waits for a microphone that does not open (it starts and keeps
 * re-trying every source) or for a language model that never finishes downloading (the server translates online
 * meanwhile, a watchdog finds a model whose download callback was lost, all models are pre-downloaded). The
 * microphone foreground service runs from app start. Decisions are in Resilience.kt (tested off the phone).
 *
 * v0.17 (session #63): sentences end at the speaker's short pauses (PauseCutter) instead of after 13–18 s,
 * option letters A/B/C/D and "Answer" are recognised and kept as labels (OptionLabels), a foreground service
 * keeps the microphone on when the app leaves the screen (CaptureService), and input clipping is a permanent
 * warning on the phone and in the admin panel.
 *
 * v0.16: the audio input repairs itself (USB card re-plugged, capture routed to the phone mic, read errors,
 * a source that gives no signal), permanent "no desktop audio" warning that is also sent to the admin panel,
 * unfinished fragments are joined into one sentence (SentenceJoiner), ghost words are dropped and real last
 * words are kept (AsrFilter), and every session writes a diagnostic log (DiagLog) the admin can download.
 *
 * v0.14: Malayalam (translated online by the server — ML Kit has no Malayalam model) and Tagalog label;
 * noise words from Vosk are filtered (AsrFilter) and sentences are normalised before translation (TextPrep);
 * nothing is spoken after the session stops (speechGen); translations are delivered in order; Google's TTS
 * engine is used when installed, natural TTS pieces, speech rate rises a little when the voice falls behind;
 * 3-second capture buffer (no lost audio while Vosk is busy) and a high-pass filter in AutoGain.
 *
 * v0.10: latency per sentence for the admin panel (T1 source speech starts, T2 source speech ends —
 * from Vosk word timestamps, T3 translated voice starts — TTS onStart), plus the admin glossary
 * (ASR corrections + fixed translations, see Glossary). The Vosk model is chosen at build time.
 * v0.11: new AutoGain (no more clipped first words), input clipping detection (per sentence + live warning),
 * Input Test prefers unprocessed sources, missing Arabic/Urdu voice = no wrong-language voice + visible warning.
 *
 * v0.8: while a session runs, every translated sentence (English + translation) and the exam
 * audio (AAC .m4a, 5-minute parts) are saved to the admin panel -> Sessions -> View.
 * See SessionRecorder (audio) and SessionUploader (upload queue with retry).
 *
 *  1. First start  -> DeviceSetupActivity registers device name + device ID.
 *  2. Dashboard    -> every 5 s GET /api/device/{id}/status shows the candidate the admin
 *                     assigned (name, mobile, exam date, language).
 *  3. Admin START  -> app starts translating in the candidate's language automatically.
 *     Admin STOP   -> app stops.
 *
 * Audio chain (unchanged):
 * Desktop audio -> aux -> USB-C sound card (PINK mic-in)
 *   -> AudioRecord (forced to USB input, best source from Input Test)
 *   -> AutoGain (v0.11: speech-gated, never clips; v0.14: high-pass) -> Vosk offline English STT (continuous)
 *   -> AsrFilter + TextPrep -> ML Kit translate (or the server, for online languages)
 *   -> TextToSpeech -> GREEN port -> headphones
 */
class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    /**
     * code = value used by the API, mlkit = ML Kit target language.
     * mlkit = null: ML Kit has no on-device model for this language (Malayalam) — the server translates it online.
     */
    private data class Lang(val label: String, val code: String, val mlkit: String?, val locales: List<Locale>)

    private data class SourceResult(
        val name: String,
        val source: Int,
        val ok: Boolean,          // AudioRecord initialised
        val rmsDb: Double,
        val peakDb: Double,
        val allZero: Boolean,
        val routedTo: String,
        val routedIsUsb: Boolean,
        val samples: ShortArray?,
        val clipPct: Double = 0.0     // v0.11: raw samples at full scale
    )

    /** Phone clock, epoch ms. srcStart/srcEnd = T1/T2 (null if unknown), asrAt = Vosk final result. */
    private data class Timing(
        val srcStart: Long?, val srcEnd: Long?, val asrAt: Long, val source: String,
        val inDb: Double? = null,       // v0.11: raw speech level of this sentence (dBFS, before gain)
        val clipPct: Double? = null     // v0.11: % of speech samples clipped BEFORE the phone (desktop volume too high)
    )

    private val languages = listOf(
        Lang("Hindi (हिन्दी)", "hi", TranslateLanguage.HINDI, listOf(Locale("hi", "IN"))),
        // Tagalog = Filipino: ML Kit calls it "Tagalog" (tl); the Google TTS voice is called Filipino (fil-PH)
        Lang("Tagalog (Filipino)", "tl", TranslateLanguage.TAGALOG, listOf(Locale("fil", "PH"), Locale("tl", "PH"))),
        Lang("Japanese (日本語)", "ja", TranslateLanguage.JAPANESE, listOf(Locale.JAPAN)),
        // v0.9 — right-to-left languages. Google TTS voices: Arabic (ar-XA), Urdu (ur-PK)
        Lang("Arabic (العربية)", "ar", TranslateLanguage.ARABIC,
            listOf(Locale("ar"), Locale("ar", "XA"), Locale("ar", "SA"), Locale("ar", "AE"), Locale("ar", "EG"))),
        Lang("Urdu (اردو)", "ur", TranslateLanguage.URDU,
            listOf(Locale("ur", "PK"), Locale("ur", "IN"), Locale("ur"))),
        // v0.14 — Malayalam: no ML Kit model, translated online by the server. Google TTS voice: ml-IN
        Lang("Malayalam (മലയാളം)", "ml", null, listOf(Locale("ml", "IN"), Locale("ml")))
    )

    private val candidateSources = listOf(
        "VOICE_RECOGNITION" to MediaRecorder.AudioSource.VOICE_RECOGNITION,
        "MIC" to MediaRecorder.AudioSource.MIC,
        "UNPROCESSED" to MediaRecorder.AudioSource.UNPROCESSED,
        "CAMCORDER" to MediaRecorder.AudioSource.CAMCORDER
    )

    private lateinit var btnInputTest: Button
    private lateinit var txtStatus: TextView
    private lateinit var txtDevice: TextView
    private lateinit var txtEnglish: TextView
    private lateinit var txtTranslated: TextView
    private lateinit var txtDebug: TextView
    private lateinit var txtInputReport: TextView
    private lateinit var levelBar: ProgressBar
    private lateinit var edtTest: EditText
    private lateinit var btnTest: Button
    private lateinit var txtDeviceName: TextView
    private lateinit var txtDeviceId: TextView
    private lateinit var txtConn: TextView
    private lateinit var txtCandidateName: TextView
    private lateinit var txtCandidateMobile: TextView
    private lateinit var txtExamDate: TextView
    private lateinit var txtLanguage: TextView
    private lateinit var txtSession: TextView

    private lateinit var store: DeviceStore
    private lateinit var api: ApiClient
    private var currentSessionId = -1L
    private var hasCandidate = false
    private var micAsked = false
    private var reRegistering = false

    private lateinit var audioManager: AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var currentLang = languages[0]
    private var translator: Translator? = null
    private var languageSetUp = false                   // selectLanguage() has run for currentLang
    private var mlkitReady = false                      // ML Kit model of currentLang downloaded
    private var cloudLangs: Set<String> = emptySet()    // v0.14: languages the server translates online (from status)
    private var cloudProvider = ""
    private var cloudFails = 0
    private var cloudPauseUntil = 0L
    private var cloudDown = false                       // online-only language and the server call is failing
    /** v0.21: languages the server translates while the phone's own model is not ready (from status). */
    private var fallbackLangs: Set<String> = emptySet()
    /** v0.21: looks after a model that stays "downloading" (session #166: 951 s, never finished). */
    private val modelWatch = ModelWatchdog()
    private var lastDmReport = ""
    /** v0.21: model state per ML Kit language, sent to the admin panel: '1' ready, 'd' downloading, 'f' failed, '0' not on phone. */
    private val phoneModels = ConcurrentHashMap<String, Char>()
    private var predownloadStarted = false
    private var predownloadWaitLogged = false
    /** v0.21: Vosk Recognizer could not be created — try again at this time (v0.20: never again for that session). */
    private var recognizerRetryAt = 0L
    private var captureThread: Thread? = null
    private var voskModel: Model? = null

    /**
     * currentLang can be translated right now: on the phone (ML Kit), online by the server, or (v0.21) online as a
     * fallback while the phone's model is still downloading — a session no longer waits for a model download.
     */
    private val canTranslate get() = mlkitReady || currentLang.code in cloudLangs || currentLang.code in fallbackLangs
    /** v0.21: translating online only because the phone's model is not ready yet. */
    private val onFallback get() = !mlkitReady && currentLang.mlkit != null && currentLang.code !in cloudLangs && currentLang.code in fallbackLangs

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsVoiceOk = true
    private var ttsEngine: String? = null               // engine asked for (Google); null = the phone's default engine
    /** Utterances given to TTS and not finished yet = how far the voice is behind (TTS thread + main thread). */
    private val ttsPending: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * v0.14: +1 on every START and STOP. A sentence remembers the value it was heard under; if it is different when
     * its translation arrives (the session was stopped meanwhile), the text is saved but NOT spoken.
     */
    private var speechGen = 0
    // translations are delivered in the order the sentences were heard (main thread only)
    private var seqNext = 0L
    private var seqDeliver = 0L
    private val seqReady = HashMap<Long, () -> Unit>()

    private var lastStatusOkAt = 0L
    private var offlineStopSec = 0                      // from the server; 0 = keep translating while offline

    @Volatile private var glossary = Glossary.EMPTY
    private var glossaryRev: String? = null
    private var glossaryLoading = false
    private var asrModelName = "?"

    @Volatile private var running = false
    @Volatile private var testing = false

    // v0.16 — input health, written by the capture thread
    /** Shown under "Translating" while the phone gets no usable desktop audio; "" = input is fine. */
    @Volatile private var inputWarning = ""
    /** Sent with every status poll -> the admin panel shows it on the device row: "ok" | "silent" | "zero" | "nousb" | "closed". */
    @Volatile private var inputState = ""
    @Volatile private var inputDb = -90.0
    /** An audio device was added / removed: the capture thread checks whether its USB card is still the same one. */
    @Volatile private var audioDevicesChanged = false
    private var serverReachable = true

    // v0.19 — why a session the admin started is not translating yet (session #78: 2 min 40 s of nothing, no log)
    private var waitId = -1L
    private var waitSince = 0L
    private var waitLoggedAt = 0L
    /** Sent with every status poll while waiting -> the admin panel shows the reason on the device row. */
    @Volatile private var waitCode = ""
    private var voskStartedAt = 0L
    private var voskError: String? = null
    private var mlkitStartedAt = 0L
    private var mlkitError: String? = null
    // v0.17 — from the server (status.asr), so they can be changed without a new APK
    @Volatile private var pauseCutMs = 280              // end a sentence after this much pause; 0 = only Vosk's own rule
    @Volatile private var optionLabels = true           // recognise "A" / "B" / "C" / "D" / "Answer" pieces
    @Volatile private var optionJoin = false            // v0.18: an option waits for its comma parts (about 0.9 s later)
    // v0.21 — what the recognizer may hear (ListenGate). From the server: REQUIRE_USB, ECHO_GUARD.
    @Volatile private var requireUsb = true             // never translate the phone's own mic (it hears the room)
    @Volatile private var echoGuard = "auto"            // auto: mute while the voice speaks if the input can hear it
    @Volatile private var ttsTalking = false            // the translated voice is speaking now (TTS callbacks)
    @Volatile private var ttsEndedAt = 0L
    // v0.22 (session #169): voice backlog in seconds; above ttsMaxLagMs the waiting sentences are skipped
    private val voiceQ = VoiceBacklog()
    @Volatile private var ttsMaxLagMs = 15_000L

    /** One open capture. [usbId] = id of the USB input it was opened on (null = no USB card was present). */
    private class Input(val record: AudioRecord, val source: Int, val name: String, val usbId: Int?)

    private val prefs by lazy { getSharedPreferences("cfg", Context.MODE_PRIVATE) }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = devicesChanged("added", added)
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = devicesChanged("removed", removed)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = DeviceStore(this)
        if (!store.isRegistered) {
            startActivity(Intent(this, DeviceSetupActivity::class.java))
            finish(); return
        }
        api = ApiClient(store)
        SessionUploader.init(this)
        TranslatedTrack.init(this)      // v0.20: translated voice as audio for the admin panel (made after a session)
        DiagLog.init(this)
        DiagLog.note("APP", "app opened: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) • server ${store.baseUrl} • ${DiagLog.phoneInfo()}")

        setContentView(R.layout.activity_main)
        title = "Exam Translator"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        btnInputTest = findViewById(R.id.btnInputTest)
        txtStatus = findViewById(R.id.txtStatus)
        txtDevice = findViewById(R.id.txtDevice)
        txtEnglish = findViewById(R.id.txtEnglish)
        txtTranslated = findViewById(R.id.txtTranslated)
        txtDebug = findViewById(R.id.txtDebug)
        txtInputReport = findViewById(R.id.txtInputReport)
        levelBar = findViewById(R.id.levelBar)
        edtTest = findViewById(R.id.edtTest)
        btnTest = findViewById(R.id.btnTest)
        txtDeviceName = findViewById(R.id.txtDeviceName)
        txtDeviceId = findViewById(R.id.txtDeviceId)
        txtConn = findViewById(R.id.txtConn)
        txtCandidateName = findViewById(R.id.txtCandidateName)
        txtCandidateMobile = findViewById(R.id.txtCandidateMobile)
        txtExamDate = findViewById(R.id.txtExamDate)
        txtLanguage = findViewById(R.id.txtLanguage)
        txtSession = findViewById(R.id.txtSession)

        asrModelName = try { assets.open("model-en-us/uuid").bufferedReader().use { it.readText().trim() } } catch (_: Exception) { "?" }
        SessionUploader.asrModel = asrModelName
        DiagLog.asrModel = asrModelName
        if (asrModelName == "?") DiagLog.note("ERR", "the APK has no speech model inside (assets/model-en-us/uuid missing) — wrong / broken build")
        loadCachedGlossary()

        showDevice()
        showCandidate(null)
        showSession(null)

        // Long-press on the device box -> rename device / change server address
        findViewById<View>(R.id.boxDevice).setOnLongClickListener {
            startActivity(Intent(this, DeviceSetupActivity::class.java).putExtra(DeviceSetupActivity.EXTRA_EDIT, true))
            true
        }

        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
        updateDeviceStatus()

        offlineStopSec = prefs.getInt("offlineStopSec", 0)
        pauseCutMs = prefs.getInt("pauseCutMs", 280)
        optionLabels = prefs.getBoolean("optionLabels", true)
        optionJoin = prefs.getBoolean("optionJoin", false)
        ttsMaxLagMs = prefs.getLong("ttsMaxLagMs", 15_000L)
        requireUsb = prefs.getBoolean("requireUsb", true)
        echoGuard = prefs.getString("echoGuard", "auto") ?: "auto"
        lastStatusOkAt = System.currentTimeMillis()
        createTts()
        loadSpeechModel()
        selectLanguage(languages[0])
        hasMicPermission()   // ask once at start so admin START can begin without a tap

        btnInputTest.setOnClickListener { runInputTest() }
        btnTest.setOnClickListener {
            val text = edtTest.text.toString().trim()
            if (text.isNotEmpty()) handleEnglish(text, -1L, null, speechGen, null)     // demo test: not saved to any session
        }

        startPolling()       // follow admin: candidate assignment + START / STOP
    }

    /** Switch translation language (replaces the old language dropdown). */
    private fun selectLanguage(lang: Lang) {
        // v0.18: "translator != null" is never true for an online-only language (Malayalam has no ML Kit model),
        // so every 5 s poll set the language up again: a test sentence to the translation service and a silent
        // "1 2 3" from the voice, for as long as the candidate was assigned (session #65 log, after STOP).
        if (lang == currentLang && languageSetUp) return
        DiagLog.note("LANG", "language set to ${lang.label} (${lang.code}) — " +
            if (lang.mlkit == null) "translated online by the server" else "translation model on the phone")
        languageSetUp = true
        currentLang = lang
        // right font + shaping for the script (Urdu Nastaliq vs Arabic Naskh, Malayalam, Japanese)
        try { txtTranslated.textLocale = lang.locales[0] } catch (_: Exception) { }
        prepareTranslator()
        applyTtsLanguage()
    }

    // ================= Status / device =================

    private fun refreshReadyStatus() {
        if (running) return
        setStatus(
            when {
                voskModel == null -> "Loading English speech model…"
                !canTranslate -> if (currentLang.mlkit == null)
                    "${currentLang.label}: online translation chahiye — internet / server check karo (admin: TRANSLATE_PROVIDER)"
                else "Downloading ${currentLang.label} model (pehli baar ~30 MB)…"
                else -> (if (hasCandidate) "Ready — waiting for admin START" + voiceWarning() else "Ready — waiting for candidate assignment") +
                    if (onFallback) "\n(${currentLang.label} model abhi download ho raha hai — tab tak server online translate karega)" else ""
            }
        )
    }

    private fun isUsb(d: AudioDeviceInfo?) =
        d != null && (d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_HEADSET)

    private fun usbInputDevice(): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { isUsb(it) }

    private fun updateDeviceStatus() {
        val usb = usbInputDevice()
        // short, one line (v0.14 wrapped: "USB sound card connected: USB-Audio - USB PnP Sound Device")
        txtDevice.text = if (usb != null)
            "🎧 USB card: ${usb.productName.toString().removePrefix("USB-Audio - ")}"
        else
            "⚠ USB sound card NOT detected — phone mic use hoga"
    }

    private fun devicesChanged(what: String, devs: Array<out AudioDeviceInfo>) {
        updateDeviceStatus()
        if (devs.none { isUsb(it) }) return
        audioDevicesChanged = true          // the capture thread re-opens its input if the USB card is another one now
        if (running) DiagLog.warn("USB audio $what: " + devs.filter { isUsb(it) }.joinToString { describeDevice(it) })
    }

    private fun describeDevice(d: AudioDeviceInfo) =
        "${d.productName}#${d.id}(${if (d.isSource) "in" else "out"},type ${d.type},rates ${d.sampleRates.joinToString("/")},ch ${d.channelCounts.joinToString("/")})"

    private fun sourceName(source: Int) = candidateSources.firstOrNull { it.second == source }?.first ?: "source $source"

    /** v0.21: why the last openInput() failed, one entry per attempt ("VOICE_RECOGNITION/96000: not initialised"). */
    @Volatile private var lastOpenError = ""

    /**
     * v0.16: open + START a capture and make sure it really records. v0.14 never checked the result of
     * startRecording(): if another app held the microphone the read loop span on an error for the whole session.
     * v0.21 (session #164): every source, then a small buffer without a forced route (MicPlan). [quick] = the first
     * 3 tries only (main thread at START); the capture thread uses the whole plan when it retries.
     */
    private fun openInput(source: Int, quick: Boolean = false): Input? {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { lastOpenError = "getMinBufferSize=$minBuf (16 kHz mono not supported?)"; return null }
        val errors = mutableListOf<String>()
        for (a in MicPlan.attempts(source, minBuf, SAMPLE_RATE * 2 * CAPTURE_BUFFER_SEC, usbInputDevice() != null, quick)) {
            val tag = "${sourceName(a.source)}/${a.bufferBytes}${if (a.preferUsb) "/usb" else ""}"
            val rec = createRecord(a.source, a.bufferBytes, a.preferUsb) { errors += "$tag: $it" } ?: continue
            try { rec.startRecording() } catch (e: Exception) { errors += "$tag: start ${e.javaClass.simpleName}"; rec.release(); continue }
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { errors += "$tag: not recording"; rec.release(); continue }
            lastOpenError = ""
            return Input(rec, a.source, sourceName(a.source), usbInputDevice()?.id)
        }
        lastOpenError = errors.joinToString("; ")
        return null
    }

    private fun isOnScreen() = try { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) } catch (_: Exception) { false }

    private fun describeInput(i: Input): String {
        val r = try { i.record.routedDevice } catch (_: Exception) { null }
        return "${i.name} -> ${r?.productName ?: "?"}${if (isUsb(r)) " (USB)" else " (NOT USB!)"}"
    }

    private fun hasMicPermission(): Boolean {
        val ok = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        if (!ok) {
            DiagLog.note("PERM", "microphone permission NOT granted — asking the user now")
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
        }
        return ok
    }

    // ================= Models =================

    private fun loadSpeechModel() {
        voskStartedAt = System.currentTimeMillis()
        voskError = null
        DiagLog.note("MODEL", "English speech model $asrModelName: unpack + load started (first start of a new APK copies ~40–130 MB)")
        StorageService.unpack(this, "model-en-us", "model",
            { model: Model ->
                voskModel = model
                DiagLog.note("MODEL", "English speech model loaded in ${System.currentTimeMillis() - voskStartedAt}ms")
                debug("English speech model loaded")
                refreshReadyStatus()
            },
            { e: IOException ->
                voskError = e.message ?: e.javaClass.simpleName
                DiagLog.note("ERR", "English speech model load FAILED after ${System.currentTimeMillis() - voskStartedAt}ms: $e • " +
                    "storage ${filesDir.usableSpace / 1048576} MB free — free some storage / reinstall the APK")
                setStatus("Speech model load failed: ${e.message}")
            })
    }

    private fun prepareTranslator() {
        translator?.close()
        translator = null
        mlkitReady = false
        modelWatch.stop()
        refreshReadyStatus()
        val target = currentLang.mlkit
        if (target == null) { warmUpTranslator(); return }     // online-only language (Malayalam)
        val t = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(target)
                .build()
        )
        translator = t
        val lang = currentLang
        val t0 = System.currentTimeMillis()
        mlkitStartedAt = t0
        mlkitError = null
        modelWatch.start(t0)
        if (phoneModels[lang.code] != '1') phoneModels[lang.code] = 'd'
        DiagLog.note("MODEL", "${lang.label} translation model: checking / downloading (first time ~30 MB, needs internet + Google Play services) • network ${DiagLog.network()}")
        requestModel(t, lang, t0, "")
    }

    /** downloadModelIfNeeded() with the result handling. Also used by the watchdog to start a stuck download again. */
    private fun requestModel(t: Translator, lang: Lang, t0: Long, why: String) {
        t.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                val ms = System.currentTimeMillis() - t0
                // already on the phone = a few ms; a real download = seconds
                if (translator === t && !mlkitReady)
                    DiagLog.note("MODEL", "${lang.label} translation model ready in ${ms}ms" + (if (ms > 3000) " (was downloaded now)" else " (was already on the phone)") + why)
                modelReady(t, lang)
            }
            .addOnFailureListener {
                if (translator === t && !mlkitReady) {
                    mlkitError = it.message ?: it.javaClass.simpleName
                    phoneModels[lang.code] = 'f'
                }
                DiagLog.note("ERR", "${lang.label} translation model download FAILED after ${System.currentTimeMillis() - t0}ms$why: $it • " +
                    "network ${DiagLog.network()} • storage ${filesDir.usableSpace / 1048576} MB free" +
                    (if (lang.code in fallbackLangs) " — translating ONLINE meanwhile" else "") +
                    ModelDiag.downloads(this).let { d -> if (d.isEmpty()) "" else " • downloads: $d" })
                if (translator === t && !canTranslate) setStatus("Translation model download failed: ${it.message}")
            }
    }

    private fun modelReady(t: Translator, lang: Lang) {
        phoneModels[lang.code] = '1'
        if (translator !== t || mlkitReady) return
        mlkitReady = true
        mlkitError = null
        modelWatch.stop()
        if (running) setStatus(translatingStatus()) else refreshReadyStatus()
        warmUpTranslator()
        if (running) DiagLog.log("MODEL", "${lang.label}: phone model ready — sentences are translated on the phone from now on")
    }

    /**
     * v0.21 (session #166): called on every status poll while the phone model is not ready.
     * PROBE: ML Kit is asked whether the model is in fact on the phone (a lost download callback left v0.20 waiting
     * for ever) and a test word is translated. RETRY: the download is requested again.
     */
    private fun modelTick() {
        val t = translator ?: return
        val lang = currentLang
        if (mlkitReady || lang.mlkit == null || !modelWatch.active) return
        val now = System.currentTimeMillis()
        when (modelWatch.tick(now)) {
            ModelWatchdog.Action.NONE -> return
            ModelWatchdog.Action.RETRY -> {
                DiagLog.note("MODEL", "${lang.label} model still not ready after ${modelWatch.waitedMs(now) / 1000}s — download requested again (try ${modelWatch.retries})")
                mlkitError = null
                // v0.22: a fresh request through RemoteModelManager — asking the same Translator again can only join
                // its stuck task
                RemoteModelManager.getInstance().download(TranslateRemoteModel.Builder(lang.mlkit).build(), DownloadConditions.Builder().build())
                    .addOnSuccessListener {
                        DiagLog.note("MODEL", "${lang.label} model ready after retry ${modelWatch.retries} (${modelWatch.waitedMs(System.currentTimeMillis()) / 1000}s)")
                        modelReady(t, lang)
                    }
                    .addOnFailureListener { e -> DiagLog.note("ERR", "${lang.label} model retry ${modelWatch.retries} FAILED: $e") }
            }
            ModelWatchdog.Action.PROBE -> {
                val dm = ModelDiag.downloads(this)
                if (dm != lastDmReport) {
                    lastDmReport = dm
                    DiagLog.note("MODEL", "${lang.label} model waiting ${modelWatch.waitedMs(now) / 1000}s • downloads: ${dm.ifEmpty { "none in Android's Download Manager" }}")
                }
                val remote = TranslateRemoteModel.Builder(lang.mlkit).build()
                RemoteModelManager.getInstance().isModelDownloaded(remote).addOnSuccessListener { have ->
                    if (have != true || translator !== t || mlkitReady) return@addOnSuccessListener
                    t.translate("Hello").addOnSuccessListener {
                        DiagLog.note("MODEL", "${lang.label} model IS on the phone and translates — ML Kit's download callback never came; using it now")
                        modelReady(t, lang)
                    }
                }
            }
        }
    }

    /**
     * v0.21: download the models of ALL languages in the background (one after the other), so a candidate of another
     * language — or a language switch by the admin — never waits for a download at START. Low priority: the
     * current language is asked for separately by prepareTranslator().
     */
    private fun predownloadAll() {
        if (predownloadStarted) return
        // v0.24 (session #175, Samsung on mobile data): v0.23 queued the other languages as "Wi-Fi only" downloads;
        // on mobile data they waited — and when the admin then picked Tagalog, ML Kit attached the exam language to
        // that waiting Wi-Fi-only download (PENDING 0.0 MB for 270 s). Now nothing is queued until the phone is on
        // Wi-Fi (checked again at every status poll); the exam language itself always downloads on any network.
        val metered = try { (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager).isActiveNetworkMetered } catch (_: Exception) { true }
        if (metered) {
            if (!predownloadWaitLogged) { predownloadWaitLogged = true; DiagLog.note("MODEL", "other languages' models: waiting for Wi-Fi (not downloaded on mobile data)") }
            return
        }
        predownloadStarted = true
        val mm = RemoteModelManager.getInstance()
        val queue = ArrayDeque(languages.filter { it.mlkit != null })
        if (filesDir.usableSpace < 400L * 1048576) {
            DiagLog.note("MODEL", "background download of all language models SKIPPED: only ${filesDir.usableSpace / 1048576} MB free")
            return
        }
        fun next() {
            val lang = queue.removeFirstOrNull() ?: return
            if (isFinishing || isDestroyed) return
            // v0.22: a download that never answers (session #166) must not block the other languages: 3 min each
            var done = false
            val moveOn = Runnable { if (!done) { done = true; DiagLog.note("MODEL", "${lang.label} background download: no answer in 3 min — next language"); next() } }
            val model = TranslateRemoteModel.Builder(lang.mlkit!!).build()
            mm.isModelDownloaded(model).addOnCompleteListener { have ->
                if (have.isSuccessful && have.result == true) { phoneModels[lang.code] = '1'; next(); return@addOnCompleteListener }
                if (phoneModels[lang.code] != '1') phoneModels[lang.code] = 'd'
                val t0 = System.currentTimeMillis()
                handler.postDelayed(moveOn, 180_000)
                // Wi-Fi only: ~30 MB per language must not use the phone's mobile data (the exam language itself is
                // downloaded on any network by prepareTranslator)
                mm.download(model, DownloadConditions.Builder().build())
                    .addOnSuccessListener {
                        phoneModels[lang.code] = '1'
                        DiagLog.note("MODEL", "${lang.label} model downloaded in the background in ${(System.currentTimeMillis() - t0) / 1000}s")
                        if (lang == currentLang) translator?.let { modelReady(it, lang) }
                        handler.removeCallbacks(moveOn)
                        if (!done) { done = true; next() }
                    }
                    .addOnFailureListener { e ->
                        if (phoneModels[lang.code] != '1') phoneModels[lang.code] = 'f'
                        DiagLog.note("ERR", "${lang.label} model background download FAILED: $e")
                        handler.removeCallbacks(moveOn)
                        if (!done) { done = true; next() }
                    }
            }
        }
        next()
    }

    /**
     * v0.12: the first translate() after loading takes ~0.5–0.7 s (model loaded into memory) — session #35 showed
     * 0.68 s. Translate a throw-away sentence now, so the candidate's first real sentence is fast.
     */
    private fun warmUpTranslator() {
        // online languages: opens the connection to the server, so the first sentence does not pay for it
        if (currentLang.code in cloudLangs) api.translate("Hello, this is a test.", currentLang.code) { }
        else if (onFallback) api.translate("Hello, this is a test.", currentLang.code, true) { }
        val t = translator ?: return
        if (!mlkitReady) return
        t.translate("Hello, this is a test.").addOnSuccessListener { }.addOnFailureListener { }
    }

    /**
     * v0.14: English -> currentLang. cb(translation or null, engine). Online languages go to the server first;
     * if that fails and the phone has an ML Kit model for the language, the phone translates (offline fallback).
     * Callbacks arrive on the main thread.
     */
    private fun translateText(text: String, cb: (String?, String?) -> Unit) {
        val lang = currentLang
        val t = translator
        val phoneCan = t != null && mlkitReady
        val onPhone = {
            if (t != null && phoneCan && translator === t)
                t.translate(text)
                    .addOnSuccessListener { cb(it, "mlkit") }
                    .addOnFailureListener { e -> debug("Translate error: ${e.message}"); DiagLog.err("ML Kit translate: ${e.message}"); cb(null, null) }
            else cb(null, null)
        }
        // server not answering: don't make every sentence wait for a timeout — use the phone for 30 s, then retry
        val paused = System.currentTimeMillis() < cloudPauseUntil
        // v0.21: the phone model is still downloading -> the server translates (fallback) instead of nothing
        val engine = TranslateRoute.choose(phoneCan, lang.code in cloudLangs, lang.code in fallbackLangs, paused)
        if (engine == TranslateRoute.Engine.PHONE) { onPhone(); return }
        if (engine == TranslateRoute.Engine.NONE) { cb(null, null); return }
        val fallback = lang.code !in cloudLangs
        api.translate(text, lang.code, fallback) { r ->
            val json = (r as? ApiClient.Result.Ok)?.json
            val out = json?.optString("translated")?.trim().orEmpty()
            if (out.isNotEmpty()) {
                cloudFails = 0
                if (cloudDown) { cloudDown = false; if (running) setStatus(translatingStatus()) }
                cb(out, (if (fallback) "fallback:" else "online:") + json?.optString("provider").orEmpty().ifEmpty { cloudProvider })
            } else if ((r as? ApiClient.Result.Err)?.code == "NOT_TRANSLATED") {
                // v0.24: the server refused an answer that was not in the target language (MyMemory: "Boy." ->
                // "The name of the female child voice"). Not a server failure: this one line stays unspoken.
                DiagLog.log("TR", "online answer was not ${lang.label} — line not spoken: ${(r as? ApiClient.Result.Err)?.message.orEmpty().take(80)}")
                cb(null, null)
            } else {
                if (++cloudFails >= 2) { cloudFails = 0; cloudPauseUntil = System.currentTimeMillis() + 30_000 }
                debug("Online translation failed: ${(r as? ApiClient.Result.Err)?.message ?: "empty"}")
                DiagLog.err("online translation failed: ${(r as? ApiClient.Result.Err)?.let { "${it.code} ${it.message}" } ?: "empty answer"}")
                // no model on the phone for this language: the candidate hears nothing -> say so on the dashboard
                if (!phoneCan && !cloudDown) { cloudDown = true; if (running) setStatus(translatingStatus()) }
                onPhone()
            }
        }
    }

    /** Runs [action] when every earlier sentence has been delivered — translations can finish out of order. */
    private fun deliverInOrder(seq: Long, action: () -> Unit) {
        if (seq < seqDeliver) { action(); return }       // was skipped as stuck; late is better than never
        seqReady[seq] = action
        flushOrdered()
    }

    private fun flushOrdered() {
        while (true) { val a = seqReady.remove(seqDeliver) ?: break; seqDeliver++; a() }
    }

    /**
     * sessionId > 0: the sentence is also saved to that admin session (text history + latency).
     * Order matters: the line is queued BEFORE speak(), so TTS onStart always finds it (markSpoken).
     * [gen] = speechGen when the sentence was heard: if the session stopped meanwhile, the text is still saved
     * for the admin but nothing is spoken (v0.14 — the device kept talking after STOP).
     */
    private fun handleEnglish(heard: String, sessionId: Long, timing: Timing?, gen: Int, label: String?) {
        val asrAt = timing?.asrAt ?: System.currentTimeMillis()
        val g = glossary
        val corrected = g.correct(heard)
        val body = TextPrep.sentence(corrected)          // "what is your name" -> "What is your name?"
        // v0.17: option letter / "Answer" in front — shown and spoken, but not sent through the translator
        val english = when {
            label == null -> body
            body.isEmpty() -> "$label."
            else -> "$label: $body"
        }
        val labelOut = label?.let { OptionLabels.spoken(it, currentLang.code) }
        fun live() = gen == speechGen && (sessionId <= 0 || running)
        if (live()) txtEnglish.text = english
        val lineId = UUID.randomUUID().toString()
        val extra = JSONObject().put("asr_at", asrAt)
        if (corrected != heard) extra.put("english_raw", heard)
        timing?.srcStart?.let { extra.put("src_start", it) }
        timing?.srcEnd?.let { extra.put("src_end", it) }
        timing?.inDb?.let { extra.put("in_db", Math.round(it * 10) / 10.0) }
        timing?.clipPct?.let { extra.put("clip_pct", Math.round(it * 100) / 100.0) }

        if (!canTranslate && body.isNotEmpty()) {
            SessionUploader.addLine(sessionId, lineId, english, null, asrAt, extra)
            if (live()) toast("Translation abhi ready nahi hai"); return
        }
        val seq = seqNext++
        DiagLog.log("EN", "#$seq s$sessionId \"$english\"" + if (corrected != heard) " (heard: \"$heard\")" else "")
        // safety net: if a translation never comes back, the sentences behind it must not wait for ever
        handler.postDelayed({
            if (seqDeliver == seq) { DiagLog.warn("translation #$seq did not come back in ${STUCK_MS}ms — skipped"); seqDeliver++; flushOrdered() }
        }, STUCK_MS)

        val deliver: (String?, String?) -> Unit = { out, engine ->
            val trAt = System.currentTimeMillis()
            deliverInOrder(seq) {
                DiagLog.log("TR", "#$seq ${trAt - asrAt}ms ${engine ?: "FAILED"} -> \"${out ?: ""}\"" +
                    if (!live()) " (session stopped: not spoken)" else if (!ttsReady || !ttsVoiceOk) " (NO VOICE: not spoken)" else "")
                if (out == null) SessionUploader.addLine(sessionId, lineId, english, null, asrAt, extra)
                else {
                    extra.put("tr_at", trAt)
                    engine?.let { extra.put("tr_engine", it) }
                    val speakIt = live() && ttsReady && ttsVoiceOk
                    if (live()) txtTranslated.text = out
                    SessionUploader.addLine(sessionId, lineId, english, out, asrAt, extra, waitForVoice = speakIt)
                    if (speakIt && !speak(out, lineId)) SessionUploader.release(lineId)
                }
            }
        }
        if (body.isEmpty()) { deliver(labelOut, "label"); return }      // a letter with nothing after it
        val withLabel: (String?, String?) -> Unit = { out, engine ->
            deliver(if (out != null && labelOut != null) "$labelOut $out" else out, engine)
        }
        val prot = g.protect(body, currentLang.code)
        translateText(prot.text) { out, engine ->
            val fixed = out?.let { g.restore(it, prot) }
            when {
                out == null -> withLabel(null, null)
                fixed != null -> withLabel(fixed, engine)
                else -> {
                    debug("Glossary placeholder lost — normal translation")
                    translateText(body, withLabel)
                }
            }
        }
    }

    // ================= Glossary (v0.10) =================

    private fun loadCachedGlossary() {
        val cached = prefs.getString("glossary", null) ?: return
        try {
            glossary = Glossary.fromJson(JSONArray(cached))
            glossaryRev = prefs.getString("glossaryRev", null)
        } catch (_: Exception) { }
    }

    /** status.glossary_rev changed -> download the admin glossary again. */
    private fun syncGlossary(rev: String) {
        if (rev.isEmpty() || rev == glossaryRev || glossaryLoading) return
        glossaryLoading = true
        api.glossary { r ->
            glossaryLoading = false
            if (r !is ApiClient.Result.Ok) return@glossary
            val arr = r.json.optJSONArray("entries") ?: JSONArray()
            glossary = Glossary.fromJson(arr)
            glossaryRev = r.json.optString("rev")
            prefs.edit().putString("glossary", arr.toString()).putString("glossaryRev", glossaryRev).apply()
            debug("Glossary updated: ${glossary.size} rule(s)")
        }
    }

    // ================= TTS =================

    /**
     * v0.14: use Google's engine ("Speech Recognition & Synthesis") when it is installed, whatever the phone's
     * default engine is. On some phones (for example Samsung) the default is the maker's own engine: different
     * (sometimes missing) Hindi / Arabic / Urdu / Malayalam voices, and the voice data installed in Google's
     * settings was never used. If Google's engine is not there, or fails to start, the phone's default engine is used.
     */
    private fun createTts() {
        val google = try { packageManager.getPackageInfo(GOOGLE_TTS, 0); GOOGLE_TTS } catch (_: Exception) { null }
        if (google == null) DiagLog.note("WARN", "Google's voice engine (Speech Recognition & Synthesis) is NOT installed on this phone — using the phone maker's engine; some languages may have no voice")
        ttsEngine = google
        tts = if (google != null) TextToSpeech(this, this, google) else TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        DiagLog.note(if (ttsReady) "TTS" else "ERR", "voice engine ${ttsEngine ?: "phone default"}: " + if (ttsReady) "started" else "did NOT start (status $status)")
        if (!ttsReady) {
            if (ttsEngine != null) {            // Google's engine did not start -> phone's default engine
                ttsEngine = null
                try { tts?.shutdown() } catch (_: Exception) { }
                tts = TextToSpeech(this, this)
                return
            }
            toast("TextToSpeech init failed"); return
        }
        try {
            tts?.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
        } catch (_: Exception) { }
        applyTtsLanguage()
        // v0.10: T3 = translated voice starts. Callbacks arrive on a TTS thread; SessionUploader is thread-safe.
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {
                voiceQ.started(utteranceId, System.currentTimeMillis())
                SessionUploader.markSpoken(utteranceId, System.currentTimeMillis())
                TranslatedTrack.started(utteranceId, System.currentTimeMillis())
                if (utteranceId != "warmup") ttsTalking = true      // v0.21: echo guard (warm-up is silent)
                if (utteranceId != "warmup") DiagLog.log("TTS", "start ${utteranceId.take(8)}${utteranceId.substringAfter('#', "").let { if (it.isEmpty()) "" else "#$it" }} waiting=${ttsPending.size}")
            }
            override fun onDone(utteranceId: String) { voiceQ.ended(utteranceId, System.currentTimeMillis()); ttsPending.remove(utteranceId); voiceQuiet(); TranslatedTrack.ended(utteranceId, System.currentTimeMillis(), false) }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) { voiceQ.ended(utteranceId); ttsPending.remove(utteranceId); voiceQuiet(); SessionUploader.release(utteranceId); TranslatedTrack.dropped(utteranceId); DiagLog.err("TTS error ${utteranceId.take(8)}") }
            override fun onError(utteranceId: String, errorCode: Int) { voiceQ.ended(utteranceId); ttsPending.remove(utteranceId); voiceQuiet(); SessionUploader.release(utteranceId); TranslatedTrack.dropped(utteranceId); DiagLog.err("TTS error $errorCode ${utteranceId.take(8)}") }
            override fun onStop(utteranceId: String, interrupted: Boolean) {
                voiceQ.ended(utteranceId); ttsPending.remove(utteranceId); voiceQuiet(); SessionUploader.release(utteranceId)
                TranslatedTrack.ended(utteranceId, System.currentTimeMillis(), true)   // STOP: only the part already heard
            }
        })
    }

    /** v0.21: the voice has nothing more queued -> the echo guard lets the microphone through again (after a short tail). */
    private fun voiceQuiet() { if (ttsPending.isEmpty() && ttsTalking) { ttsTalking = false; ttsEndedAt = System.currentTimeMillis() } }

    /**
     * v0.11: if the voice for the candidate's language is missing, the engine would keep the PREVIOUS language's
     * voice (e.g. Arabic voice reading Urdu text). Now: nothing is spoken, the dashboard shows a permanent
     * warning, and the admin panel shows "voice missing" for the session.
     */
    private fun applyTtsLanguage() {
        val engine = tts ?: return
        if (!ttsReady) return
        val used = currentLang.locales.firstOrNull { loc ->
            val r = engine.setLanguage(loc)
            r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
        }
        ttsVoiceOk = used != null
        var voiceInfo = used?.toLanguageTag() ?: "missing:${currentLang.code}"
        if (used != null) {
            // v0.12: only installed (offline) voices — a network voice starts late (session #35: 1.89 s) and fails
            // without internet. v0.14: v0.12 took the voice with the LOWEST LATENCY first, i.e. it could prefer a
            // lower-quality voice. Now: keep the engine's own voice for the language if it is offline (that is the
            // voice chosen in the phone's TTS settings); otherwise the best-quality offline voice.
            fun offline(v: Voice) = !v.isNetworkConnectionRequired &&
                !v.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            val current = try { engine.voice } catch (_: Exception) { null }
            val local = try {
                if (current != null && current.locale.language == used.language && offline(current)) current
                else engine.voices.orEmpty().filter { v -> v.locale.language == used.language && offline(v) }
                    .maxWithOrNull(compareBy<Voice>({ it.quality }, { if (it.locale.country == used.country) 1 else 0 }, { -it.latency }))
            } catch (_: Exception) { null }
            if (local != null) {
                if (local != current) engine.voice = local
                voiceInfo = local.name
            } else {
                voiceInfo = (current?.name ?: voiceInfo) + if (current?.isNetworkConnectionRequired == true) " (network)" else ""
            }
            warmUpTts()
        }
        // not Google's engine: tell the admin panel (voices differ per phone maker)
        if (ttsEngine == null) voiceInfo += " · engine " + (try { engine.defaultEngine } catch (_: Exception) { null } ?: "?").substringAfterLast('.')
        SessionUploader.ttsVoice = voiceInfo
        DiagLog.ttsVoice = voiceInfo
        if (used == null) {
            toast("${currentLang.label} voice missing. Settings > Text-to-speech > Google > Install voice data")
            debug("⚠ TTS voice missing for ${currentLang.label}")
            val have = try { engine.voices.orEmpty().map { it.locale.language }.distinct().sorted().joinToString(",") } catch (_: Exception) { "?" }
            DiagLog.note("ERR", "TTS voice MISSING for ${currentLang.label} — the candidate will hear NOTHING (text is still translated). " +
                "Fix: Settings > Text-to-speech > Google > Install voice data. Engine ${ttsEngine ?: "phone default"} has voices for: $have")
        } else { debug("TTS voice: $voiceInfo"); DiagLog.note("TTS", "voice $voiceInfo engine ${ttsEngine ?: "phone default"}") }
        if (running) setStatus(translatingStatus()) else refreshReadyStatus()
    }

    /**
     * Speak a few words at volume 0 so the voice is loaded AND the audio output (USB sound card) is opened before
     * the first real sentence. v0.12 only synthesised to a file, which did not open the output — session #40's
     * first long sentence still took 1.88 s to start. Called when the language is set and again at START.
     */
    private fun warmUpTts() {
        val engine = tts ?: return
        if (!ttsReady || !ttsVoiceOk) return
        try {
            val silent = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 0f) }
            engine.speak("1 2 3", TextToSpeech.QUEUE_ADD, silent, "warmup")
        } catch (_: Exception) { }
    }

    private fun voiceWarning() = if (ttsVoiceOk) "" else
        "\n⚠ ${currentLang.label} voice phone mein nahi hai — candidate ko AWAAZ NAHI milegi.\nSettings > Text-to-speech > Google > Install voice data"

    private fun translatingStatus() = "Translating" + (if (inputWarning.isEmpty()) "" else "\n" + inputWarning) + voiceWarning() +
        (if (onFallback) "\n(online — ${currentLang.label} model phone pe download ho raha hai)" else "") +
        if (cloudDown && (currentLang.code in cloudLangs || onFallback) && !mlkitReady)
        "\n⚠ Online translation nahi ho raha — internet / server check karo. Candidate ko awaaz NAHI mil rahi." else ""

    /**
     * Returns false if nothing was queued (then no onStart will come for [id]).
     * v0.13: spoken in pieces (TtsChunker) — a short first piece starts sooner. Only the first piece carries [id],
     * so its onStart is T3; the other pieces are "$id#2", "$id#3" … and are ignored by SessionUploader.
     */
    private fun speak(text: String, id: String): Boolean {
        if (!ttsReady || !ttsVoiceOk) return false     // never read the text with a wrong-language voice
        val engine = tts ?: return false
        val pieces = TtsChunker.split(text, spaced = currentLang.code != "ja").ifEmpty { listOf(text) }
        val now = System.currentTimeMillis()
        if (!engine.isSpeaking) { ttsPending.clear(); ttsTalking = false; voiceQ.clear() }    // queue is empty: forget ids whose callback never came
        // v0.22 (session #169): the same sentence still waiting is not queued twice
        val key = VoiceBacklog.key(text)
        if (key.isNotEmpty() && voiceQ.isWaiting(key)) {
            DiagLog.log("TTS", "same sentence is still waiting to be spoken — not queued twice: \"${text.take(40)}\"")
            return false
        }
        // v0.22: too far behind (session #169: 40 s) -> skip what is waiting, speak the newest
        var backlog = voiceQ.backlogMs(now)
        if (VoiceBacklog.mustCatchUp(backlog, ttsMaxLagMs)) {
            DiagLog.warn("voice was ${backlog / 1000}s behind the exam audio (limit ${ttsMaxLagMs / 1000}s) — ${voiceQ.waitingSentences()} waiting " +
                "sentence(s) skipped, the newest is spoken now (skipped lines stay in the transcript)")
            try { engine.stop() } catch (_: Exception) { }
            voiceQ.clear(); ttsPending.clear(); backlog = 0
        }
        // v0.14/v0.22: the rate is fixed per utterance when it is queued; it follows the backlog in SECONDS (1.0–1.5×)
        val rate = VoiceBacklog.rateFor(backlog)
        try { engine.setSpeechRate(rate) } catch (_: Exception) { }
        ttsPending.add(id)                             // before speak(): onDone may come from the TTS thread at once
        pieces.forEachIndexed { i, p ->
            voiceQ.queued(if (i == 0) id else "$id#${i + 1}", p, rate, if (i == 0) key else null)
            TranslatedTrack.queued(if (i == 0) id else "$id#${i + 1}", p, rate)   // v0.20
        }
        if (engine.speak(pieces[0], TextToSpeech.QUEUE_ADD, null, id) != TextToSpeech.SUCCESS) {
            ttsPending.remove(id); DiagLog.err("TTS speak() refused ${id.take(8)}"); return false
        }
        for (i in 1 until pieces.size) {
            val pid = "$id#${i + 1}"
            ttsPending.add(pid)
            if (engine.speak(pieces[i], TextToSpeech.QUEUE_ADD, null, pid) != TextToSpeech.SUCCESS) ttsPending.remove(pid)
        }
        return true
    }


    // ================= Audio helpers =================

    /**
     * v0.14: 3 s of buffer (was 8192 bytes = 0.26 s). While Vosk finishes a sentence it can be busy for a few hundred
     * ms; with the small buffer the audio arriving meanwhile was thrown away by Android, so the first words of the
     * NEXT sentence were cut. Adds no delay. v0.21: buffer size and USB preference are chosen by MicPlan.
     */
    private fun createRecord(source: Int, bufferBytes: Int = -1, preferUsb: Boolean = true, onError: (String) -> Unit = {}): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { onError("getMinBufferSize=$minBuf"); return null }
        val size = if (bufferBytes > 0) max(minBuf, bufferBytes) else max(minBuf, SAMPLE_RATE * 2 * CAPTURE_BUFFER_SEC)
        val rec = try {
            AudioRecord(source, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
        } catch (e: Exception) { onError(e.javaClass.simpleName + (e.message?.let { " ${it.take(60)}" } ?: "")); return null }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { onError("not initialised"); rec.release(); return null }
        if (preferUsb) usbInputDevice()?.let { rec.setPreferredDevice(it) }
        return rec
    }

    private fun toDb(v: Double) = 20 * log10(v.coerceAtLeast(1.0) / 32768.0)   // -90 .. 0 dBFS
    private fun dbToLevel(db: Double) = (((db + 60) / 60) * 100).toInt().coerceIn(0, 100)

    // ================= INPUT TEST =================

    private fun runInputTest() {
        if (running) { toast("Translation chal raha hai — pehle admin STOP kare"); return }
        if (testing || !hasMicPermission()) return
        testing = true
        btnInputTest.isEnabled = false
        txtInputReport.text = "Testing… desktop pe English audio chalu rakho (≈8 sec)"

        Thread {
            val results = mutableListOf<SourceResult>()
            for ((name, src) in candidateSources) {
                runOnUiThread { txtInputReport.text = "Testing $name …" }
                results += measureSource(name, src, 1500)
            }
            val usable = results.filter { it.ok }
            // v0.11: don't just take the loudest source — MIC / CAMCORDER often add Android's own AGC + noise
            // suppression, which distorts desktop audio for speech recognition. Prefer the unprocessed sources
            // when they carry the USB signal at a usable level; otherwise the loudest one.
            val loudest = usable.maxByOrNull { it.rmsDb }
            val clean = listOf("UNPROCESSED", "VOICE_RECOGNITION").firstNotNullOfOrNull { name ->
                usable.firstOrNull { it.name == name && !it.allZero && (it.routedIsUsb || loudest?.routedIsUsb != true) && it.rmsDb >= -45 }
            }
            val best = clean ?: loudest

            val sb = StringBuilder()
            sb.append("Source            Level   Routed to\n")
            for (r in results) {
                if (!r.ok) { sb.append(r.name.padEnd(18)).append("not supported\n"); continue }
                val lvl = if (r.allZero) "ZERO" else "%.0fdB".format(r.rmsDb)
                val clip = if (r.clipPct >= 0.05) " CLIP %.1f%%".format(r.clipPct) else ""
                sb.append(r.name.padEnd(18)).append(lvl.padEnd(8)).append(r.routedTo).append(clip).append('\n')
            }
            sb.append('\n')

            when {
                usable.isEmpty() ->
                    sb.append("❌ Koi bhi audio source start nahi hua. Koi aur app (call, recorder, Zoom) mic use to nahi kar raha? Phone restart karke dobara try karo.")
                usable.all { it.allZero } ->
                    sb.append("❌ Phone ko BILKUL ZERO audio mil raha hai.\n→ Mic access OFF hai: notification panel mein 'Mic access' ON karo\n   (Settings > Security and privacy > Privacy > Microphone access).\n→ Ya koi aur app mic pakde hue hai.")
                best != null && !best.routedIsUsb ->
                    sb.append("⚠ Audio phone ke apne mic se aa raha hai, USB card se nahi.\n→ Sound card nikaal ke dobara lagao, 3 sec ruko, test dobara chalao.")
                best != null && best.rmsDb < -55 ->
                    sb.append("❌ USB card se sirf noise aa raha hai (${"%.0f".format(best.rmsDb)} dB) — desktop ki awaaz nahi pahunch rahi.\n→ Desktop: earphone usi jack mein lagake check karo awaaz aati hai? Output 'Headphones' pe set hai?\n→ Aux cable PINK port mein pura andar hai? Doosri aux cable try karo.")
                best != null && best.clipPct >= 0.05 ->
                    sb.append("❌ Awaaz PHAT rahi hai (clipping ${"%.1f".format(best.clipPct)}%) — isi se English galat sunai deti hai.\n→ Desktop volume kam karo (pehle ~60%), test dobara chalao. CLIP gayab hone tak kam karte raho.\n→ Sound card ka PINK port mic ke liye hai; desktop ka line/headphone signal usse kaafi tez hota hai.")
                best != null && best.rmsDb < -40 ->
                    sb.append("⚠ Signal kamzor hai (${"%.0f".format(best.rmsDb)} dB). Desktop volume thoda badhao aur test dobara chalao — par CLIP nahi aana chahiye.")
                best != null && best.rmsDb > -12 ->
                    sb.append("⚠ Signal bahut tez hai (${"%.0f".format(best.rmsDb)} dB) — clipping ke kareeb. Desktop volume thoda kam karo.")
                best != null ->
                    sb.append("✅ Input theek hai (${"%.0f".format(best.rmsDb)} dB, no clipping). Source: ${best.name} — START isi se chalega.")
            }

            if (best != null && !best.allZero) prefs.edit().putInt("source", best.source).putString("sourceName", best.name).apply()

            runOnUiThread {
                txtInputReport.text = sb.toString()
                if (best?.samples != null && !best.allZero) txtInputReport.append("\n\n▶ Headphones mein suno — phone ne jo suna woh replay ho raha hai…")
            }
            best?.samples?.let { if (!best.allZero) playBack(it) }

            runOnUiThread {
                testing = false
                btnInputTest.isEnabled = true
            }
        }.start()
    }

    private fun measureSource(name: String, source: Int, ms: Int): SourceResult {
        val rec = createRecord(source)
            ?: return SourceResult(name, source, false, -90.0, -90.0, true, "-", false, null)
        val total = SAMPLE_RATE * ms / 1000
        val data = ShortArray(total)
        var got = 0
        try {
            rec.startRecording()
            // discard first 200 ms (device warm-up)
            val warm = ShortArray(SAMPLE_RATE / 5)
            rec.read(warm, 0, warm.size)
            while (got < total) {
                val n = rec.read(data, got, minOf(1600, total - got))
                if (n <= 0) break
                got += n
            }
        } catch (_: Exception) { }
        val routed = rec.routedDevice
        val routedName = routed?.let { "${it.productName} (${if (isUsb(it)) "USB" else "type ${it.type}"})" } ?: "unknown"
        try { rec.stop() } catch (_: Exception) { }
        rec.release()

        var sum = 0.0; var peak = 0; var nonZero = false; var clip = 0
        for (i in 0 until got) {
            val v = data[i].toInt()
            if (v != 0) nonZero = true
            val a = abs(v); if (a > peak) peak = a
            if (a >= 32700) clip++
            sum += v.toDouble() * v
        }
        val rms = if (got > 0) sqrt(sum / got) else 0.0
        return SourceResult(name, source, got > 0, toDb(rms), toDb(peak.toDouble()), !nonZero,
            routedName, isUsb(routed), data.copyOf(got), if (got > 0) clip * 100.0 / got else 0.0)
    }

    private fun playBack(samples: ShortArray) {
        try {
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * 2)
                .build()
            track.write(samples, 0, samples.size)
            track.play()
            Thread.sleep(samples.size * 1000L / SAMPLE_RATE + 300)
            track.stop()
            track.release()
        } catch (_: Exception) { }
    }

    // ================= START: continuous translation =================

    /** Starts local audio capture + translation (+ recording for the admin). Returns false if audio could not start. */
    private fun startTranslating(sessionId: Long): Boolean {
        val model = voskModel ?: return false

        DiagLog.begin(sessionId)
        val savedSource = prefs.getInt("source", MediaRecorder.AudioSource.VOICE_RECOGNITION)
        try {
            DiagLog.log("AUDIO", "devices: " + audioManager.getDevices(AudioManager.GET_DEVICES_ALL).joinToString(" | ") { describeDevice(it) })
        } catch (_: Exception) { }
        val recognizer = try { Recognizer(model, SAMPLE_RATE.toFloat()) } catch (e: Exception) {
            // v0.21: try again in 10 s (v0.20: never again for this session)
            recognizerRetryAt = System.currentTimeMillis() + 10_000
            DiagLog.err("Recognizer: ${e.message} — trying again in 10 s • RAM: ${DiagLog.phoneInfo().substringAfter("RAM ").substringBefore(" •")}")
            return false
        }
        recognizer.setWords(true)       // v0.10: word start/end times -> T1 / T2
        // v0.21: the capture of a session that just stopped must have let go of the microphone before we open it
        // (two captures of one app at once fail on many phones)
        captureThread?.let { old -> if (old.isAlive) try { old.join(2000) } catch (_: InterruptedException) { } }
        // v0.21: microphone foreground service FIRST — on Android 11+ the mic is only allowed for an app on the screen
        // or with this service running. v0.20 started it after opening the mic.
        CaptureService.start(this)
        // v0.21 (session #164): if the microphone does not open now, the session starts anyway and the capture thread
        // keeps trying (every source, small buffer, without forcing the USB route). v0.20 gave up here and waited for
        // an INPUT TEST + admin Stop/Start: the candidate heard nothing until the app was killed and opened again.
        val first = openInput(savedSource, quick = true)
        if (first == null) DiagLog.err("audio input could not be opened at START (${lastOpenError.ifEmpty { "?" }}) • ${ModelDiag.mic(this, audioManager, isOnScreen())} — session starts anyway, the app keeps re-trying")

        speechGen++             // sentences of an earlier session that are still being translated stay silent
        cloudDown = false
        val gen = speechGen
        ttsPending.clear(); ttsTalking = false
        warmUpTts()             // v0.12: voice + translation model hot before the first sentence
        warmUpTranslator()
        inputWarning = ""; inputState = if (first != null) "ok" else "closed"; audioDevicesChanged = false
        if (waitId == sessionId) DiagLog.log("WAIT", "all ready after ${(System.currentTimeMillis() - waitSince) / 1000}s of waiting — translation starts")
        waitId = -1; waitCode = ""
        running = true
        btnInputTest.isEnabled = false
        setStatus(translatingStatus())
        val volPct = try {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        } catch (_: Exception) { -1 }
        debug("Listening: ${first?.let { describeInput(it) } ?: "mic NOT open yet — retrying"} • volume $volPct%")
        DiagLog.log("SESS", "start: input ${first?.let { describeInput(it) } ?: "NOT OPEN (retrying)"} (saved source ${sourceName(savedSource)}) • media volume $volPct% • " +
            "language ${currentLang.code} mlkit=$mlkitReady online=${currentLang.code in cloudLangs}($cloudProvider)${if (onFallback) " FALLBACK-ONLINE (phone model not ready)" else ""} • " +
            "voice ${SessionUploader.ttsVoice} ok=$ttsVoiceOk engine ${ttsEngine ?: "phone default"} • speech model $asrModelName • glossary ${glossary.size} • " +
            "pause cut ${pauseCutMs}ms • option labels $optionLabels • option join $optionJoin • require USB $requireUsb • echo guard $echoGuard • voice max lag ${ttsMaxLagMs / 1000}s")
        if (volPct in 0..29) { DiagLog.warn("media volume only $volPct%"); toast("Media volume sirf $volPct% hai — candidate ko awaaz dheemi milegi. Volume badhao.") }

        // v0.8: record what the phone hears (after auto-gain) -> uploaded to the admin panel
        val recorder = SessionRecorder(SessionUploader.audioDir(this), sessionId, SAMPLE_RATE,
            onPart = { start, dur -> TranslatedTrack.englishPart(sessionId, start, dur) }) { SessionUploader.kick() }
        // v0.20: log what the voice speaks; after the session the phone makes the translated audio track from it
        val liveVoice = try { tts?.voice } catch (_: Exception) { null }
        TranslatedTrack.begin(sessionId, liveVoice?.name, liveVoice?.locale?.toLanguageTag() ?: currentLang.locales.firstOrNull()?.toLanguageTag(),
            ttsEngine ?: try { tts?.defaultEngine } catch (_: Exception) { null })

        captureThread = Thread {
            val buf = ShortArray(1600)                 // 100 ms
            val boosted = ShortArray(1600)
            var recordFailShown = false
            val agc = AutoGain(sampleRate = SAMPLE_RATE)   // v0.11: clip-free, speech-gated gain; v0.14: high-pass
            var lastPartialAt = 0L
            var lastDbAt = 0L
            var zeroBlocks = 0
            // v0.10 latency clock: Vosk times are seconds of audio fed to it. wall = offset + audio ms, where
            // offset = (read returned at) − (audio fed so far); the smallest one in the last 5 s is the best estimate.
            var fedSamples = 0L
            val offsets = LongArray(50) { Long.MAX_VALUE }
            var offIdx = 0
            // fallback if word times look wrong: energy VAD on the raw input (AutoGain's adaptive noise floor)
            var voiceStart = 0L
            var lastVoice = 0L
            // v0.11 input quality of the current sentence (raw input) + clipping in the last second (live warning)
            var sentPow = 0.0; var sentSpeech = 0L; var sentClip = 0L
            var clipLastSec = 0
            // v0.14: how far the loop is behind the microphone (phone too slow for the speech model)
            var lagBase = Double.MAX_VALUE
            var lagMs = 0.0
            fun quality(t: Timing): Timing {
                val q = if (sentSpeech > 0) t.copy(inDb = toDb(sqrt(sentPow / sentSpeech)), clipPct = sentClip * 100.0 / sentSpeech) else t
                sentPow = 0.0; sentSpeech = 0; sentClip = 0
                return q
            }

            // ---- v0.16: the input looks after itself ------------------------------------------------------
            var input: Input? = first
            var openFailLogged = first == null       // already logged at START
            val openBackoff = Backoff()              // v0.21: 0.7 s … 3 s between re-open attempts
            var closedSince = if (first == null) System.currentTimeMillis() else 0L
            var readFails = 0
            var openedAt = System.currentTimeMillis()
            var maxDbSinceOpen = -90.0
            var lastSoundAt = openedAt             // last block above SILENT_DB
            var heardSpeech = false                // real speech was heard at least once in this session
            // v0.21 (session #168): the recognizer produced words at this time. The Xiaomi showed "30+ sec no desktop
            // sound (input -66 dB)" while it heard "Question twenty one": the desktop audio was there, only VERY low.
            var lastWordsAt = 0L
            var speechRun = 0
            var notUsbSince = 0L
            var lastRouteFix = 0L
            var routeFixes = 0
            // sources to try when the first one gives no signal at all (CAMCORDER: tuned for the phone's own mics)
            val probeOrder = (listOf(first?.source ?: savedSource) + candidateSources.map { it.second }
                .filter { it != MediaRecorder.AudioSource.CAMCORDER }).distinct()
            var probeIdx = 0
            val probeSeen = LinkedHashMap<String, Double>()
            var clipRun = 0                        // seconds with clipping, minus seconds without (0..6)
            // v0.21: is the capture on the USB card? (updated every second from the routed device)
            var onUsb = first?.let { f -> try { f.record.routedDevice } catch (_: Exception) { null }?.let { isUsb(it) } ?: (usbInputDevice() != null) } ?: false
            var offUsbSince = if (onUsb) 0L else System.currentTimeMillis()
            var listenMode = ListenGate.Mode.LISTEN
            var mutedMs = 0L
            val asrBuf = ShortArray(1600)
            // v0.17: sentence ends at the speaker's short pauses
            val cutter = PauseCutter(SAMPLE_RATE, pauseCutMs)
            // 5-second summary for the debug log
            var sumAt = openedAt; var sumMin = 0.0; var sumMax = -90.0; var sumDb = 0.0; var sumN = 0; var sumSpeech = 0; var sumClip = 0

            fun reopen(source: Int, why: String) {
                input?.record?.let { r -> try { r.stop() } catch (_: Exception) { }; r.release() }
                val i = openInput(source)
                input = i
                // there is a gap in the audio now: the latency clock starts again
                offsets.fill(Long.MAX_VALUE); lagBase = Double.MAX_VALUE
                openedAt = System.currentTimeMillis(); maxDbSinceOpen = -90.0; notUsbSince = 0L; readFails = 0
                if (i != null) {
                    DiagLog.warn("input re-opened ($why): ${describeInput(i)}" +
                        if (closedSince > 0) " — after ${(System.currentTimeMillis() - closedSince) / 1000}s without audio, ${openBackoff.tries} tries" else "")
                    closedSince = 0L; openBackoff.reset()
                } else {
                    if (closedSince == 0L) closedSince = System.currentTimeMillis()
                    // first failure, then every 20th: the reason can change (another app let go, call ended)
                    if (!openFailLogged || openBackoff.tries % 20 == 19)
                        DiagLog.warn("input re-open FAILED ($why): ${lastOpenError.ifEmpty { "?" }} • ${ModelDiag.mic(this@MainActivity, audioManager, isOnScreen())} — will retry")
                }
                openFailLogged = i == null
                if (i != null) runOnUiThread { debug("Input dobara khola ($why): ${describeInput(i)}") }
            }
            fun setInputWarning(state: String, text: String) {
                val changed = state != inputState
                inputState = state
                if (text == inputWarning) return
                inputWarning = text
                // v0.24: the text carries the live dB value; log only when the KIND of warning changes
                // (session #176 logged the same "BAHUT DHEEMI" warning ~300 times, once per second)
                if (changed) { if (text.isEmpty()) DiagLog.log("AUDIO", "input OK again") else DiagLog.warn("shown on phone: $text") }
                runOnUiThread { if (running) setStatus(translatingStatus()) }
            }
            // v0.16: an unfinished fragment waits for the rest of its line; v0.17: option letters wait for their option
            val pipeline = SegmentPipeline<Timing>(
                useLabels = optionLabels, labelWaitMs = LABEL_WAIT_MS, joinOptionParts = optionJoin,
                merge = { first, second -> second.copy(srcStart = first.srcStart ?: second.srcStart) },
                log = { tag, msg -> DiagLog.log(tag, msg) }
            )
            var partialActive = false
            fun send(lines: List<SegmentPipeline.Line<Timing>>) {
                for (l in lines) runOnUiThread { if (!isDestroyed) handleEnglish(l.text, sessionId, l.data, gen, l.label) }
            }
            fun onFinal(res: JSONObject, asrAt: Long, timing: Timing, speechMs: Long) {
                val words = asrWords(res)
                if (words.isEmpty()) return
                val wait = timing.srcEnd?.let { (asrAt - it - lagMs.toLong()).coerceAtLeast(0L) }
                val durMs = if (timing.srcStart != null && timing.srcEnd != null) timing.srcEnd - timing.srcStart else speechMs
                DiagLog.log("IN", "piece in=${timing.inDb?.let { "%.0f".format(it) } ?: "?"}dB clip=${timing.clipPct?.let { "%.1f".format(it) } ?: "0"}% t=${timing.source} dur=${durMs}ms")
                send(pipeline.onFinal(words, durMs, speechMs, wait, timing, asrAt))
                val removed = pipeline.lastRemoved
                if (removed.isNotEmpty()) runOnUiThread { debug("Noise ignored: ${removed.joinToString(" ")}") }
            }

            try {
                while (running) {
                    // USB sound card pulled out / pushed in again (loose USB-C plug): the old capture is dead or
                    // silently moved to the phone's mic. v0.14 kept reading from it until the session ended.
                    if (audioDevicesChanged) {
                        audioDevicesChanged = false
                        val nowId = usbInputDevice()?.id
                        if (nowId != input?.usbId) {
                            Thread.sleep(400)           // let Android finish setting the card up
                            reopen(input?.source ?: savedSource, if (nowId == null) "USB card removed" else "USB card connected")
                            probeIdx = 0
                        }
                    }
                    val inp = input
                    if (inp == null) {
                        setInputWarning("closed", "⚠ Mic/audio input khul nahi raha — app khud baar baar try kar raha hai.\n" +
                            "Koi aur app (call, recorder, voice assistant) band karo; USB sound card nikaal ke dobara lagao.")
                        send(pipeline.poll(System.currentTimeMillis(), false))
                        Thread.sleep(openBackoff.next())
                        if (!running) break
                        reopen(savedSource, "retry")
                        continue
                    }
                    val n = inp.record.read(buf, 0, buf.size)
                    if (n <= 0) {
                        // v0.14: "continue" for ever. A dead capture (card removed, mic taken by another app) returns errors.
                        if (++readFails >= 3) {
                            DiagLog.err("AudioRecord.read() = $n (state ${inp.record.recordingState})")
                            Thread.sleep(300)
                            reopen(inp.source, "read error $n")
                        }
                        continue
                    }
                    readFails = 0
                    fedSamples += n
                    val offNow = System.currentTimeMillis() - fedSamples * 1000 / SAMPLE_RATE
                    offsets[offIdx] = offNow
                    offIdx = (offIdx + 1) % offsets.size
                    val wallOffset = offsets.min()
                    lagBase = minOf(offNow.toDouble(), lagBase + 0.2)      // +0.2 ms / block: allows clock drift
                    lagMs = offNow - lagBase

                    var nonZero = false
                    for (i in 0 until n) if (buf[i].toInt() != 0) { nonZero = true; break }
                    zeroBlocks = if (nonZero) 0 else zeroBlocks + 1

                    agc.process(buf, boosted, n)
                    val rmsDb = agc.rmsDb
                    clipLastSec += agc.clipped
                    if (agc.isSpeech) {
                        val blockEnd = wallOffset + fedSamples * 1000 / SAMPLE_RATE
                        if (voiceStart == 0L) voiceStart = blockEnd - n * 1000L / SAMPLE_RATE
                        lastVoice = blockEnd
                        val lin = Math.pow(10.0, rmsDb / 20) * 32768.0
                        sentPow += lin * lin * n; sentSpeech += n; sentClip += agc.clipped
                    }

                    recorder.write(boosted, n)
                    if (recorder.failed && !recordFailShown) {
                        recordFailShown = true
                        DiagLog.err("audio recording for the admin failed (encoder) — translation continues")
                        runOnUiThread { toast("Audio recording band ho gaya — translation chalu hai") }
                    }

                    val now = System.currentTimeMillis()
                    inputDb = rmsDb
                    if (rmsDb >= SILENT_DB) lastSoundAt = now
                    if (rmsDb > maxDbSinceOpen) maxDbSinceOpen = rmsDb
                    if (agc.isSpeech && rmsDb > -45) { if (++speechRun >= 3) heardSpeech = true } else speechRun = 0
                    sumN++; sumDb += rmsDb; if (rmsDb < sumMin) sumMin = rmsDb; if (rmsDb > sumMax) sumMax = rmsDb
                    if (agc.isSpeech) sumSpeech++
                    sumClip += agc.clipped

                    runOnUiThread { levelBar.progress = dbToLevel(rmsDb) }
                    if (now - lastDbAt > 1000) {
                        lastDbAt = now
                        val msg = when {
                            zeroBlocks > 20 -> "⚠ ZERO audio — Mic access OFF? INPUT TEST chalao"
                            lagMs > 700 -> "⚠ Phone slow: recognition %.1f s peeche — chhota speech model use karo".format(lagMs / 1000)
                            clipLastSec > 16 -> "⚠ INPUT CLIPPING (awaaz phat rahi hai) — desktop volume kam karo"
                            rmsDb < SILENT_DB && now - lastWordsAt < 30_000 -> "Input %.0f dB — desktop audio BAHUT DHEEMA hai".format(rmsDb)
                            rmsDb < SILENT_DB -> "Input %.0f dB — desktop audio nahi aa raha".format(rmsDb)
                            else -> "Input %.0f dB, gain %.1fx".format(rmsDb, agc.gain)
                        }
                        // v0.17: one log line when it starts (session #63 had 180 of them), and a permanent warning
                        val clipNow = clipLastSec > 16
                        if (clipNow && clipRun == 0) DiagLog.warn("input clipping: $clipLastSec samples in 1 s — desktop volume too high")
                        // v0.18: the big warning only from 1 % of the samples (160 a second). Session #67: 0.1 % (which
                        // the recogniser does not notice) put "AWAAZ PHAT RAHI HAI" on the screen and the volume was
                        // turned down to -22 dB for nothing. The small grey line still shows any clipping.
                        clipRun = if (clipLastSec > CLIP_WARN_PER_SEC) minOf(6, clipRun + 1) else maxOf(0, clipRun - 1)
                        if (lagMs > 700) DiagLog.warn("phone slow: recognition ${lagMs.toLong()}ms behind the audio")
                        clipLastSec = 0
                        runOnUiThread { debug(msg) }

                        // ---- where does the audio really come from? ----
                        val routed = try { inp.record.routedDevice } catch (_: Exception) { null }
                        val usbPresent = usbInputDevice() != null
                        onUsb = routed?.let { isUsb(it) } ?: usbPresent
                        if (onUsb) offUsbSince = 0L else if (offUsbSince == 0L) offUsbSince = now
                        val wrongRoute = usbPresent && routed != null && !isUsb(routed)
                        if (wrongRoute) {
                            if (notUsbSince == 0L) notUsbSince = now
                            else if (now - notUsbSince > 3000 && now - lastRouteFix > 10_000) {
                                // Android moved the capture to the phone's own mic although the card is there:
                                // open it again on the card; every second attempt with the next source
                                lastRouteFix = now; routeFixes++
                                val src = if (routeFixes % 2 == 0) probeOrder[(probeOrder.indexOf(inp.source) + 1).coerceAtLeast(0) % probeOrder.size] else inp.source
                                reopen(src, "capture was on ${routed?.productName} (phone mic), not on the USB card")
                                continue
                            }
                        } else notUsbSince = 0L

                        // ---- no signal at all since this source was opened: try the other sources once ----
                        if (!heardSpeech && !wrongRoute && probeIdx < probeOrder.size && now - openedAt > PROBE_MS && maxDbSinceOpen < SILENT_DB) {
                            probeSeen[inp.name] = maxDbSinceOpen
                            probeIdx++
                            if (probeIdx < probeOrder.size) {
                                reopen(probeOrder[probeIdx], "no signal for ${PROBE_MS / 1000} s on ${inp.name} (max ${"%.0f".format(maxDbSinceOpen)} dB) — trying the next source")
                            } else {
                                DiagLog.warn("every input source is silent $probeSeen -> not a software problem: aux cable / PINK port / desktop output / desktop volume")
                                if (inp.source != probeOrder[0]) reopen(probeOrder[0], "all sources silent — back to ${sourceName(probeOrder[0])}")
                            }
                            continue
                        }

                        val silentSec = (now - lastSoundAt) / 1000
                        // v0.22: the decision is InputWarning (Resilience.kt, tested); here only the texts
                        when (InputWarning.decide(listenMode == ListenGate.Mode.PAUSED_NO_USB, zeroBlocks, usbPresent, wrongRoute,
                            clipRun, silentSec, if (lastWordsAt == 0L) Long.MAX_VALUE else now - lastWordsAt)) {
                            "paused" -> setInputWarning("paused",
                                "⛔ TRANSLATION ROKA HAI — USB sound card par nahi. Phone ka apna mic kamre ki awaaz (log, phone ki apni awaaz) sunta hai.\n" +
                                "USB card lagao (PINK port mein desktop ki aux) — translation khud shuru ho jayega.")
                            "zero" -> setInputWarning("zero",
                                "⚠ Phone ko BILKUL ZERO audio mil raha hai — app ko screen par khula rakho (doosra app mat kholo). Phir bhi aaye to notification panel mein 'Mic access' ON karo.")
                            "nousb" -> setInputWarning("nousb", if (!usbPresent)
                                "⚠ USB sound card nahi mila — phone ke apne mic se sun raha hai. Card nikaal ke dobara lagao."
                            else "⚠ Audio USB card se nahi, phone ke mic se aa raha hai — app theek karne ki koshish kar raha hai. Card nikaal ke dobara lagao.")
                            "clip" -> setInputWarning("clip",
                                "⚠ AWAAZ PHAT RAHI HAI (input clipping) — English galat sunai degi, translation galat aayega.\nDesktop volume KAM karo jab tak yeh warning na hate (input -10 dB ke aas-paas theek hai).")
                            "weak" -> setInputWarning("weak",
                                "⚠ Desktop ki awaaz BAHUT DHEEMI hai (input %.0f dB) — English sun raha hai par galtiyan hongi.\n".format(rmsDb) +
                                "Desktop / laptop ka volume 70–100% karo. Aux cable desktop ke headphone jack se card ke PINK port mein. INPUT TEST: -30 se -10 dB theek hai.")
                            "silent" -> setInputWarning("silent",
                                "⚠ 30+ sec se desktop ki koi awaaz nahi aa rahi (input %.0f dB).\nAux cable: desktop headphone jack → sound card PINK port. Desktop volume / output check karo.".format(rmsDb))
                            else -> setInputWarning("ok", "")
                        }
                    }
                    if (now - sumAt >= 5000) {
                        val r = try { inp.record.routedDevice } catch (_: Exception) { null }
                        DiagLog.log("LEVEL", "raw min/avg/max=%.0f/%.0f/%.0f dB speech=%d%% clip=%d gain=%.1fx floor=%.0f lag=%dms zero=%d src=%s dev=%s%s ttsQ=%d muted=%dms%s".format(
                            sumMin, sumDb / max(1, sumN), sumMax, sumSpeech * 100 / max(1, sumN), sumClip, agc.gain, agc.floorDb,
                            lagMs.toLong(), zeroBlocks, inp.name, r?.productName ?: "?", if (isUsb(r)) "(USB)" else "(NOT USB)", ttsPending.size,
                            mutedMs, if (listenMode == ListenGate.Mode.PAUSED_NO_USB) " PAUSED-NO-USB" else ""))
                        mutedMs = 0
                        sumAt = now; sumMin = 0.0; sumMax = -90.0; sumDb = 0.0; sumN = 0; sumSpeech = 0; sumClip = 0
                    }

                    // v0.21 (session #164): the recognizer must not hear the room or the phone's own voice
                    val mode = ListenGate.decide(onUsb, requireUsb, if (offUsbSince == 0L) 0L else now - offUsbSince,
                        ttsTalking, now - ttsEndedAt, echoGuard)
                    // the echo guard switches every sentence: only the USB pause is logged (muted time is in LEVEL)
                    if (mode == ListenGate.Mode.PAUSED_NO_USB && listenMode != mode)
                        DiagLog.warn("PAUSED: capture is on the phone's own mic (${try { inp.record.routedDevice?.productName } catch (_: Exception) { null } ?: "?"}), not the USB card — nothing is recognised (server REQUIRE_USB=1)")
                    else if (listenMode == ListenGate.Mode.PAUSED_NO_USB && mode != listenMode)
                        DiagLog.log("AUDIO", "listening again — capture is on the USB card")
                    listenMode = mode
                    val asrIn = if (mode == ListenGate.Mode.LISTEN) boosted else { java.util.Arrays.fill(asrBuf, 0, n, 0.toShort()); mutedMs += n * 1000L / SAMPLE_RATE; asrBuf }
                    // v0.22 (session #169): the longer the sentence already is, the shorter the pause that ends it
                    cutter.pauseMs = SegmentPolicy.pauseFor(sentSpeech * 1000L / SAMPLE_RATE, pauseCutMs)
                    val pauseNow = cutter.feed(asrIn, n)
                    if (recognizer.acceptWaveForm(asrIn, n)) {
                        val asrAt = System.currentTimeMillis()
                        val res = JSONObject(recognizer.result)
                        val speechMs = sentSpeech * 1000 / SAMPLE_RATE
                        val timing = quality(timingOf(res, asrAt, wallOffset, voiceStart, lastVoice))
                        voiceStart = 0L
                        partialActive = false
                        if (res.optString("text").isNotBlank()) lastWordsAt = now
                        cutter.sentenceEnded()
                        // v0.14: words Vosk "hears" in noise ("the", "huh" …) are not translated / spoken
                        onFinal(res, asrAt, timing, speechMs)
                    } else if (pauseNow) {
                        // v0.17: the speaker paused. Give Vosk up to 1.1 s of the same quiet audio at once: it then
                        // ends the sentence NOW by its own rule instead of waiting for 0.5–1 s of real silence that,
                        // in a question read with its options, never comes. Word times were measured before the
                        // extra audio, so they use the clock from before it (wallOffset).
                        var extra = 0
                        var ended = false
                        while (extra < INJECT_MS && !ended) {
                            ended = recognizer.acceptWaveForm(cutter.quietBlock, cutter.quietBlock.size)
                            fedSamples += cutter.quietBlock.size
                            extra += 100
                        }
                        if (ended) {
                            val asrAt = System.currentTimeMillis()
                            val res = JSONObject(recognizer.result)
                            val speechMs = sentSpeech * 1000 / SAMPLE_RATE
                            val timing = quality(timingOf(res, asrAt, wallOffset, voiceStart, lastVoice))
                            voiceStart = 0L
                            partialActive = false
                            if (res.optString("text").isNotBlank()) lastWordsAt = now
                            onFinal(res, asrAt, timing, speechMs)
                        }
                    } else if (now - lastPartialAt > 300) {
                        lastPartialAt = now
                        val p = JSONObject(recognizer.partialResult).optString("partial")
                        partialActive = p.isNotBlank()
                        if (partialActive) { lastWordsAt = now; runOnUiThread { txtEnglish.text = "$p…" } }
                    }
                    send(pipeline.poll(now, partialActive || cutter.inSpeech))
                }
            } catch (e: Exception) {
                DiagLog.err("capture thread: $e")
                runOnUiThread { debug("Capture error: ${e.message}") }
            } finally {
                input?.record?.let { r -> try { r.stop() } catch (_: Exception) { }; r.release() }
                // last sentence still in Vosk's buffer
                try {
                    val asrAt = System.currentTimeMillis()
                    val res = JSONObject(recognizer.finalResult)
                    val speechMs = sentSpeech * 1000 / SAMPLE_RATE
                    val timing = quality(timingOf(res, asrAt, offsets.min(), voiceStart, lastVoice))
                    // saved for the admin (text), but not spoken: the session has stopped (gen is old now)
                    onFinal(res, asrAt, timing, speechMs)
                    send(pipeline.flush())
                } catch (_: Exception) { }
                recognizer.close()
                recorder.finish()          // close the last audio part -> upload
                TranslatedTrack.end(sessionId)   // v0.20: translated audio track is made now (phone idle)
                DiagLog.log("SESS", "capture thread ended")
                DiagLog.kick()
            }
        }.also { it.name = "capture-$sessionId"; it.start() }
        return true
    }

    /** Words + confidence of a final Vosk result (setWords(true)); without word details every word counts as sure. */
    private fun asrWords(res: JSONObject): List<AsrFilter.Word> {
        val arr = res.optJSONArray("result")
        if (arr == null || arr.length() == 0)
            return res.optString("text").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { AsrFilter.Word(it, 1.0) }
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { AsrFilter.Word(it.optString("word").trim(), it.optDouble("conf", 1.0), it.optDouble("start", -1.0), it.optDouble("end", -1.0)) }
        }
    }

    /**
     * T1/T2 of one Vosk sentence. Word times are seconds of fed audio -> wall clock via [wallOffset].
     * Sanity check (end not in the future, not older than 15 s): otherwise use the energy VAD.
     */
    private fun timingOf(res: JSONObject, asrAt: Long, wallOffset: Long, vadStart: Long, vadEnd: Long): Timing {
        val words = res.optJSONArray("result")
        if (words != null && words.length() > 0 && wallOffset != Long.MAX_VALUE) {
            val s = words.optJSONObject(0)?.optDouble("start", -1.0) ?: -1.0
            val e = words.optJSONObject(words.length() - 1)?.optDouble("end", -1.0) ?: -1.0
            if (s >= 0 && e >= s) {
                val start = wallOffset + (s * 1000).toLong()
                val end = wallOffset + (e * 1000).toLong()
                if (end <= asrAt + 300 && asrAt - end < 15_000 && end - start < 120_000) return Timing(start, end, asrAt, "words")
            }
        }
        if (vadStart in 1..vadEnd && asrAt - vadEnd < 15_000) return Timing(vadStart, vadEnd, asrAt, "vad")
        return Timing(null, null, asrAt, "none")
    }

    private fun stopTranslating(status: String = "Stopped") {
        running = false
        // v0.14: the device kept speaking after STOP — the sentence still inside Vosk and translations that were
        // on their way were spoken after tts.stop(). They now see an old speechGen: text saved, nothing spoken.
        speechGen++
        inputWarning = ""; inputState = ""
        // v0.21: the microphone service stays on (standby) so the NEXT START can open the mic even if the phone
        // screen is off then; it ends with the app (onDestroy)
        DiagLog.log("SESS", "stop: $status (voice queue ${ttsPending.size})")
        DiagLog.end()
        tts?.stop()                 // stops the current word and empties the TTS queue
        ttsPending.clear(); ttsTalking = false
        SessionUploader.releaseAll()   // lines waiting for "voice started" are uploaded now (without T3)
        levelBar.progress = 0
        btnInputTest.isEnabled = true
        setStatus(status)
    }

    // ================= Admin control: follow the server =================
    //
    // Every 5 s: GET /api/device/{id}/status -> { candidate, session }
    //   candidate      -> shown on dashboard, its language model is pre-loaded
    //   session ACTIVE -> auto START in that language (admin pressed Start)
    //   session null   -> STOP (admin pressed Stop / Stop all)

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            val self = this
            if (testing) { handler.postDelayed(self, POLL_MS); return }
            api.status(if (running) inputState else "", inputDb, if (running) "" else waitCode,
                ModelReport.encode(phoneModels), if (running && onFallback) "fallback" else "") { r ->
                if (isFinishing || isDestroyed) return@status
                when (r) {
                    is ApiClient.Result.Ok -> {
                        if (!serverReachable) { serverReachable = true; DiagLog.note("NET", "server reachable again") }
                        lastStatusOkAt = System.currentTimeMillis()
                        val pend = SessionUploader.pendingCount()
                        txtConn.text = "● Connected • ${timeFmt.format(Date())}" + if (pend > 0) " • ⬆ $pend upload pending" else ""
                        onStatus(r.json)
                    }
                    is ApiClient.Result.Err -> {
                        if (r.code == "DEVICE_NOT_REGISTERED") reRegister()
                        else txtConn.text = "⚠ ${r.message}"
                        if (serverReachable) { serverReachable = false; DiagLog.note("WARN", "server not reachable: ${r.code} ${r.message} • network ${DiagLog.network()}") }
                        // keep current state (don't stop translation because of a network hiccup) — unless the
                        // admin set a limit on the server (OFFLINE_STOP_SEC): then stop after that long offline.
                        // The session starts again by itself when the server is back and it is still ACTIVE.
                        val offSec = (System.currentTimeMillis() - lastStatusOkAt) / 1000
                        if (running && offlineStopSec > 0 && offSec >= offlineStopSec) {
                            stopTranslating("Server se connection ${offSec}s se nahi hai — translation roka gaya")
                            currentSessionId = -1
                        }
                    }
                }
                handler.removeCallbacks(self)
                // v0.14: 2 s while translating (was 5 s) -> admin STOP reaches the phone sooner
                handler.postDelayed(self, if (running) POLL_RUN_MS else POLL_MS)
            }
        }
    }

    private fun startPolling() { handler.removeCallbacks(pollRunnable); handler.post(pollRunnable) }

    /** Admin removed this device from the panel -> register again automatically. */
    private fun reRegister() {
        if (reRegistering) return
        reRegistering = true
        txtConn.text = "Device register ho raha hai…"
        api.register(store.deviceName) { r ->
            reRegistering = false
            if (r is ApiClient.Result.Ok) txtConn.text = "● Registered again"
        }
    }

    private fun onStatus(json: JSONObject) {
        json.optJSONObject("device")?.optString("device_name")?.takeIf { it.isNotBlank() }?.let {
            if (it != store.deviceName) { store.deviceName = it; showDevice() }   // admin renamed it
        }
        syncGlossary(json.optString("glossary_rev"))
        // v0.14: languages the server translates online (absent on older servers = none)
        val tr = json.optJSONObject("translate")
        val online = HashSet<String>()
        tr?.optJSONArray("languages")?.let { a -> for (i in 0 until a.length()) online += a.optString(i) }
        cloudProvider = tr?.optString("provider").orEmpty()
        if (online != cloudLangs) { cloudLangs = online; if (!running) refreshReadyStatus() }
        // v0.21: languages the server translates while the phone model is still downloading (absent on old servers)
        val fb = HashSet<String>()
        tr?.optJSONArray("fallback_languages")?.let { a -> for (i in 0 until a.length()) fb += a.optString(i) }
        if (fb != fallbackLangs) { fallbackLangs = fb; if (running) setStatus(translatingStatus()) else refreshReadyStatus() }
        modelTick()
        predownloadAll()
        // v0.17: sentence cutting + option letters can be tuned on the server (PAUSE_CUT_MS, OPTION_LABELS)
        json.optJSONObject("asr")?.let { a ->
            val cut = a.optInt("pause_cut_ms", 280).coerceIn(0, 1500)
            val lab = a.optBoolean("option_labels", true)
            val join = a.optBoolean("option_join", false)
            // v0.22: TTS_MAX_LAG_SEC (old servers: 15 s)
            val lag = a.optLong("tts_max_lag_sec", 15L) * 1000L
            if (lag != ttsMaxLagMs) { ttsMaxLagMs = lag; prefs.edit().putLong("ttsMaxLagMs", lag).apply() }
            // v0.21: REQUIRE_USB / ECHO_GUARD (old servers send nothing -> phone defaults: require USB, guard auto)
            val reqUsb = a.optBoolean("require_usb", true)
            val guard = a.optString("echo_guard", "auto").ifEmpty { "auto" }
            if (reqUsb != requireUsb || guard != echoGuard) {
                requireUsb = reqUsb; echoGuard = guard
                prefs.edit().putBoolean("requireUsb", reqUsb).putString("echoGuard", guard).apply()
            }
            if (cut != pauseCutMs || lab != optionLabels || join != optionJoin) {
                pauseCutMs = cut; optionLabels = lab; optionJoin = join
                prefs.edit().putInt("pauseCutMs", cut).putBoolean("optionLabels", lab).putBoolean("optionJoin", join).apply()
            }
        }
        val stopSec = json.optInt("offline_stop_sec", 0)
        if (stopSec != offlineStopSec) { offlineStopSec = stopSec; prefs.edit().putInt("offlineStopSec", stopSec).apply() }
        val cand = json.optJSONObject("candidate")
        val s = json.optJSONObject("session")
        showCandidate(cand)

        // Pre-load the candidate's language so START is instant
        val code = s?.optString("language") ?: cand?.optString("language")
        if (!running && code != null) languages.firstOrNull { it.code == code }?.let { selectLanguage(it) }

        syncSession(s)
    }

    private fun syncSession(s: JSONObject?) {
        val serverId = s?.optLong("id") ?: -1L
        if (running) {
            if (s == null) {
                stopTranslating("Stopped by admin")
                currentSessionId = -1
                showSession(null)
                toast("Admin ne session STOP kiya")
                return
            }
            if (serverId == currentSessionId) return          // keep translating
            // Admin restarted with another language: stop now, next poll (5 s) starts the new one
            stopTranslating("Admin ne language badli — restart ho raha hai…")
            currentSessionId = -1
            return
        }
        showSession(s)
        if (s == null) {
            if (waitId > 0) {
                // the admin stopped (or the session ended) before this phone ever translated a word
                DiagLog.log("WAIT", "session #$waitId was STOPPED before translation started — after ${(System.currentTimeMillis() - waitSince) / 1000}s " +
                    "it was still waiting for: ${waitText(waitCode)} • ${readiness()}")
                DiagLog.end()
                waitId = -1; waitCode = ""
            }
            currentSessionId = -1
            refreshReadyStatus()
            return
        }
        autoStart(s)
    }

    private fun autoStart(s: JSONObject) {
        val id = s.optLong("id")
        // v0.19: the log of a session starts when the phone first sees it — not when translation starts. A phone
        // that never gets to "Translating" now explains itself in the admin panel (Debug log + device row).
        if (!DiagLog.isOpen(id)) {
            DiagLog.begin(id)
            DiagLog.log("SESS", "admin START seen: session #$id language ${s.optString("language")} (${s.optString("language_name")}) " +
                "started_at ${s.optString("started_at")} • ${readiness()}")
        }
        val lang = languages.firstOrNull { it.code == s.optString("language") }
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val langSwitching = lang != null && currentLang != lang
        if (langSwitching) selectLanguage(lang!!)
        // v0.21: one pure decision (StartGate, tested with 100 simulated phones). A missing phone model no longer
        // blocks START when the server can translate meanwhile; a microphone that does not open no longer blocks it
        // either (the capture keeps re-trying).
        val code = StartGate.decide(StartGate.State(
            langKnown = lang != null, inputTestRunning = testing, langSwitching = langSwitching && !canTranslate,
            micPermission = micOk, speechModelReady = voskModel != null, speechModelFailed = voskError != null,
            hasPhoneModel = lang?.mlkit != null, phoneModelReady = mlkitReady, phoneModelFailed = mlkitError != null,
            onlineAvailable = lang != null && (lang.code in cloudLangs || lang.code in fallbackLangs),
            recognizerRetryAt = recognizerRetryAt, now = System.currentTimeMillis()))
        if (code != null) {
            waiting(id, code)
            setStatus(when (code) {
                "lang_unknown" -> "${s.optString("language_name")} is app version mein nahi hai — naya APK install karein"
                "lang_loading" -> "Loading ${lang?.label} model…"
                "mic_permission" -> { if (!micAsked) { micAsked = true; hasMicPermission() }; "Mic permission allow karo — tabhi translation start hoga" }
                "tr_online" -> "Admin ne START kiya — ${lang?.label} ke liye online translation chahiye (internet / server TRANSLATE_PROVIDER check karo)"
                "recognizer_failed" -> "Speech recognizer start nahi hua — app khud dobara try kar raha hai (RAM kam? doosre apps band karo)"
                else -> "Admin ne START kiya — models ready ho rahe hain…"
            })
            return
        }
        if (startTranslating(id)) {
            currentSessionId = id
            setStatus(translatingStatus())
        } else {
            waiting(id, "recognizer_failed")
            setStatus("Speech recognizer start nahi hua — app khud dobara try kar raha hai")
        }
    }

    // ---- v0.19: why is the session not translating? ----

    private fun waitText(code: String) = when (code) {
        "lang_unknown" -> "this APK does not know the session's language — install the newest APK"
        "input_test" -> "INPUT TEST is running on the phone"
        "lang_loading" -> "switching to the session's language"
        "mic_permission" -> "MICROPHONE PERMISSION not allowed on the phone — tap Allow (or Settings > Apps > Exam Translator > Permissions)"
        "speech_model" -> "English speech model still unpacking / loading"
        "speech_model_failed" -> "English speech model FAILED to load ($voskError) — free storage, reinstall the APK"
        "tr_model" -> "${currentLang.label} translation model still downloading (first time on this phone: ~30 MB, needs internet + Google Play services)"
        "tr_model_failed" -> "${currentLang.label} translation model download FAILED ($mlkitError) — check internet / Google Play services / storage, then reopen the app"
        "tr_online" -> "${currentLang.label} needs ONLINE translation and the server does not offer it (server TRANSLATE_PROVIDER) or is not reachable"
        "audio_failed" -> "audio input could not be opened — run INPUT TEST, then admin Stop + Start"
        "recognizer_failed" -> "the speech recognizer could not start (low memory?) — the phone tries again every 10 s"
        else -> code.ifEmpty { "nothing" }
    }

    /** Everything a session needs, in one line: the missing part is the reason. */
    private fun readiness(): String {
        val now = System.currentTimeMillis()
        val mic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val speech = when {
            voskModel != null -> "loaded"
            voskError != null -> "FAILED ($voskError)"
            else -> "NOT loaded yet (${(now - voskStartedAt) / 1000}s)"
        }
        val tr = when {
            mlkitReady -> "phone model ready"
            currentLang.code in cloudLangs -> "online ($cloudProvider)"
            onFallback -> "ONLINE FALLBACK ($cloudProvider) — phone model " + (if (mlkitError != null) "download FAILED ($mlkitError)" else "downloading for ${(now - mlkitStartedAt) / 1000}s")
            currentLang.mlkit == null -> "NOT available (online only, server offers ${cloudLangs.ifEmpty { setOf("none") }.joinToString(",")})"
            mlkitError != null -> "download FAILED ($mlkitError)"
            else -> "NOT ready — downloading for ${(now - mlkitStartedAt) / 1000}s"
        }
        val usb = try { usbInputDevice()?.let { "USB card ${it.productName}" } ?: "NO USB sound card" } catch (_: Exception) { "?" }
        return "[speech model: $speech | ${currentLang.code} translation: $tr | mic permission: ${if (mic) "ok" else "NOT GRANTED"} | " +
            "voice: ${if (!ttsReady) "engine NOT ready" else if (ttsVoiceOk) "ok" else "MISSING"} | $usb | network: ${DiagLog.network()} | " +
            "storage ${filesDir.usableSpace / 1048576} MB free]"
    }

    /** Called on every poll while session [id] cannot start. Logs when the reason changes, and every 30 s. */
    private fun waiting(id: Long, code: String) {
        val now = System.currentTimeMillis()
        if (id != waitId) { waitId = id; waitSince = now; waitCode = "" }
        if (code != waitCode) {
            waitCode = code; waitLoggedAt = now
            DiagLog.log("WAIT", "NOT TRANSLATING — waiting for: ${waitText(code)} • ${readiness()}")
            DiagLog.kick()      // send it now: the admin is looking at a phone that does nothing
        } else if (now - waitLoggedAt >= 30_000L) {
            waitLoggedAt = now
            DiagLog.log("WAIT", "still NOT translating after ${(now - waitSince) / 1000}s — waiting for: ${waitText(code)} • ${readiness()}")
        }
    }

    // ================= Dashboard UI =================

    private fun showDevice() {
        txtDeviceName.text = "📱 ${store.deviceName}"
        txtDeviceId.text = "Device ID: ${store.deviceUid}\nSpeech model: ${asrModelName.removePrefix("vosk-model-")}"
    }

    private fun showCandidate(c: JSONObject?) {
        hasCandidate = c != null
        if (c == null) {
            txtCandidateName.text = "Not assigned yet"
            txtCandidateMobile.text = "Admin panel se is device pe candidate assign karein"
            txtExamDate.text = ""
            txtLanguage.text = ""
            return
        }
        txtCandidateName.text = c.optString("name")
        txtCandidateMobile.text = "Mobile: +91 ${c.optString("mobile")}"
        txtExamDate.text = "Exam date: ${formatDate(c.optString("exam_date"))}"
        val lang = languages.firstOrNull { it.code == c.optString("language") }
        txtLanguage.text = "Language: ${lang?.label ?: c.optString("language_name")}"
    }

    private fun showSession(s: JSONObject?) {
        if (s != null) {
            txtSession.text = "● EXAM SESSION RUNNING\n${s.optString("language_name")} • Session #${s.optLong("id")}"
            txtSession.setBackgroundColor(0xFFE6F2EE.toInt())
            txtSession.setTextColor(0xFF1B6E5A.toInt())
        } else {
            txtSession.text = if (hasCandidate) "Waiting for admin to START" else "Waiting for candidate assignment"
            txtSession.setBackgroundColor(0xFFFFF4D6.toInt())
            txtSession.setTextColor(0xFF6B4E00.toInt())
        }
    }

    /** 2026-10-10 -> 10-10-2026 */
    private fun formatDate(d: String): String {
        val p = d.split("-")
        return if (p.size == 3) "${p[2]}-${p[1]}-${p[0]}" else d
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQ_MIC) {
            val ok = results.firstOrNull() == PackageManager.PERMISSION_GRANTED
            DiagLog.note(if (ok) "PERM" else "ERR", "microphone permission " + if (ok) "ALLOWED by the user" else "DENIED by the user — the app cannot hear anything")
            if (!ok) toast("Mic permission ke bina app nahi sun sakta") else CaptureService.start(this)
        }
    }

    override fun onStop() {
        super.onStop()
        if (running || waitId > 0) DiagLog.note("WARN", "app LEFT the screen (home / other app / screen off)" + if (waitId > 0) " while a session was waiting to start" else "")
    }

    override fun onStart() {
        super.onStart()
        if (running || waitId > 0) DiagLog.note("APP", "app is on the screen again")
        // v0.21: start the microphone service while the app IS on the screen (Android 11+ allows it only then), so a
        // START that arrives later with the screen off / app in the background can still open the mic (session #164)
        if (::store.isInitialized && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            CaptureService.start(this)
        askBatteryExemptionOnce()
    }

    /**
     * v0.22: Xiaomi (session #168) went OFFLINE mid-day; MIUI / ColorOS / One UI stop apps in the background when
     * battery optimisation is on. Ask Android once to leave this app running (one system dialog, the user taps Allow).
     */
    private fun askBatteryExemptionOnce() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName) || prefs.getBoolean("batteryAsked", false)) return
            prefs.edit().putBoolean("batteryAsked", true).apply()
            DiagLog.note("APP", "asking to switch battery optimisation OFF for this app (Android may otherwise stop it in the background)")
            startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
        } catch (e: Exception) { DiagLog.note("APP", "battery optimisation dialog not available: ${e.javaClass.simpleName}") }
    }

    private fun setStatus(s: String) { txtStatus.text = s }
    private fun debug(s: String) { txtDebug.text = "${timeFmt.format(Date())}  $s" }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        if (::store.isInitialized && store.isRegistered) DiagLog.note("APP", "app closed" + if (running) " WHILE TRANSLATING" else "")
        running = false
        try { CaptureService.stop(this) } catch (_: Exception) { }
        handler.removeCallbacksAndMessages(null)
        tts?.shutdown()
        translator?.close()
        if (::audioManager.isInitialized) audioManager.unregisterAudioDeviceCallback(deviceCallback)
        super.onDestroy()
    }

    companion object {
        private const val REQ_MIC = 101
        private const val SAMPLE_RATE = 16000
        private const val POLL_MS = 5_000L           // idle
        private const val POLL_RUN_MS = 2_000L       // while translating
        private const val CAPTURE_BUFFER_SEC = 3
        private const val SILENT_DB = -55.0          // below this the card delivers only its own noise
        private const val CLIP_WARN_PER_SEC = 160    // 1 % of 16,000 samples
        private const val INJECT_MS = 1100           // quiet audio given to Vosk at a pause (its longest rule is 1.0 s)
        private const val LABEL_WAIT_MS = 2500L      // a letter waits this long for its option text
        private const val PROBE_MS = 12_000L         // no signal for this long on a source -> try the next one
        private const val STUCK_MS = 8_000L          // a translation that has not come back by then is skipped
        private const val GOOGLE_TTS = "com.google.android.tts"
    }
}
