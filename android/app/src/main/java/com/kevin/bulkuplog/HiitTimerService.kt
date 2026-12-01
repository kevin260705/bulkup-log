package com.kevin.bulkuplog

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale

/** Keeps every HIIT phase and its cues running while the WebView is hidden or the screen is locked. */
class HiitTimerService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var session: Session? = null
    private var tone: ToneGenerator? = null
    private var speech: TextToSpeech? = null
    private var speechReady = false
    private var pendingSpeech: String? = null
    private var pendingSpeechPhase: String? = null
    private var destroyed = false
    private var shownSecond = Long.MIN_VALUE
    private var countdownKey = ""

    private val ticker = object : Runnable {
        override fun run() {
            val current = session ?: return
            val now = System.currentTimeMillis()
            if (!current.paused) advance(now)
            val active = session ?: return
            if (!active.paused) {
                val left = (active.endAt - now).coerceAtLeast(0L)
                val second = (left + 999L) / 1000L
                val key = "${active.phase}:${active.round}:$second"
                if (second in 1L..3L && key != countdownKey) {
                    countdownKey = key
                    if (active.sound) beep(ToneGenerator.TONE_DTMF_1, 130)
                }
                if (second != shownSecond) {
                    shownSecond = second
                    notificationManager().notify(ONGOING_ID, ongoing(active))
                }
            }
            handler.postDelayed(this, if (active.paused) 1000L else 200L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
        session = readSession(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val now = System.currentTimeMillis()
        when (intent?.action) {
            ACTION_START -> {
                val config = runCatching { JSONObject(intent.getStringExtra(EXTRA_CONFIG) ?: "{}") }.getOrDefault(JSONObject())
                session = Session.fromConfig(config, now)
                saveSession()
                notificationManager().cancel(DONE_ID)
            }
            ACTION_PAUSE -> {
                advance(now)
                session?.takeIf { !it.paused }?.let {
                    it.remainingMs = (it.endAt - now).coerceAtLeast(0L)
                    it.pausedAt = now
                    it.paused = true
                    saveSession()
                }
            }
            ACTION_RESUME -> session?.takeIf { it.paused }?.let {
                it.totalPauseMs += (now - it.pausedAt).coerceAtLeast(0L)
                it.endAt = now + it.remainingMs
                it.pausedAt = 0L
                it.paused = false
                saveSession()
            }
            ACTION_SKIP -> {
                session?.let {
                    if (it.paused) {
                        it.totalPauseMs += (now - it.pausedAt).coerceAtLeast(0L)
                        it.pausedAt = 0L
                        it.paused = false
                    } else advance(now)
                }
                session?.let { moveNext(it, now, skipped = true) }
            }
            ACTION_STOP -> {
                session = null
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().remove(KEY_STATE).apply()
                finishService()
                return START_NOT_STICKY
            }
            null -> session = readSession(this)
        }

        val active = session ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, ONGOING_ID, ongoing(active),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
        if (intent?.action == ACTION_START && active.warmup > 0) cue(active, "warmup")
        handler.removeCallbacks(ticker)
        shownSecond = Long.MIN_VALUE
        handler.post(ticker)
        return START_STICKY
    }

    private fun advance(now: Long) {
        var guard = 0
        while (session?.let { !it.paused && now >= it.endAt } == true && guard++ < 50) {
            val current = session ?: break
            moveNext(current, current.endAt, skipped = false)
        }
    }

    private fun moveNext(current: Session, boundary: Long, skipped: Boolean) {
        if (current.phase == "work" && !skipped) current.doneRounds = maxOf(current.doneRounds, current.round)
        val next = when (current.phase) {
            "warmup" -> "work"
            "work" -> "recovery"
            "recovery" -> if (current.round < current.rounds) "work" else "cooldown"
            else -> "done"
        }
        if (next == "done") {
            complete(current, boundary)
            return
        }
        if (next == "work" && current.phase == "recovery") current.round++
        current.phase = next
        current.endAt = boundary + current.durationMs(next)
        current.remainingMs = current.durationMs(next)
        countdownKey = ""
        shownSecond = Long.MIN_VALUE
        saveSession()
        if (System.currentTimeMillis() - boundary < 1500L) cue(current, next)
    }

    private fun complete(current: Session, completedAt: Long) {
        val done = JSONObject()
            .put("id", current.id)
            .put("completedAt", completedAt)
            .put("startedAt", current.startedAt)
            .put("actualSec", ((completedAt - current.startedAt - current.totalPauseMs).coerceAtLeast(0L) / 1000L))
            .put("rounds", current.rounds)
            .put("doneRounds", current.doneRounds)
            .put("mode", current.mode)
            .put("config", current.configJson())
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .remove(KEY_STATE).putString(KEY_DONE, done.toString()).apply()
        session = null
        if (System.currentTimeMillis() - completedAt < 1500L) cue(current, "done")
        notificationManager().notify(
            DONE_ID, NotificationCompat.Builder(this, CHANNEL_DONE)
                .setSmallIcon(R.drawable.ic_stat_rest)
                .setContentTitle("HIIT 완료")
                .setContentText("${current.doneRounds}회 반복을 마쳤어요. 천천히 호흡을 고르세요.")
                .setAutoCancel(true)
                .setSilent(true)
                .setContentIntent(openApp())
                .build()
        )
        finishService()
    }

    private fun ongoing(current: Session): Notification {
        val label = when (current.phase) {
            "warmup" -> "준비 운동"
            "work" -> "빠르게"
            "recovery" -> "천천히 회복"
            else -> "마무리"
        }
        val left = if (current.paused) current.remainingMs else (current.endAt - System.currentTimeMillis()).coerceAtLeast(0L)
        val min = (left + 999L) / 60_000L
        val sec = ((left + 999L) / 1000L) % 60L
        val text = "$label · ${current.round}/${current.rounds}회 · $min:${sec.toString().padStart(2, '0')} 남음"
        return NotificationCompat.Builder(this, CHANNEL_TIMER)
            .setSmallIcon(R.drawable.ic_stat_rest)
            .setContentTitle(if (current.paused) "HIIT 일시정지" else "HIIT 진행 중")
            .setContentText(text)
            .setWhen(current.endAt)
            .setShowWhen(!current.paused)
            .setUsesChronometer(!current.paused)
            .setChronometerCountDown(!current.paused)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setContentIntent(openApp())
            .addAction(0, if (current.paused) "계속" else "일시정지", controlIntent(if (current.paused) ACTION_RESUME else ACTION_PAUSE, 1))
            .addAction(0, "다음 단계", controlIntent(ACTION_SKIP, 2))
            .addAction(0, "종료", controlIntent(ACTION_STOP, 3))
            .build()
    }

    private fun cue(current: Session, phase: String) {
        if (current.sound) {
            if (current.voice) {
                val words = phaseText(phase, current.round)
                if (phase == "done") speakOnce(this, words)
                else speakOrBeep(words, phase)
            } else beepPhase(phase)
        }
        if (current.vibrate) vibrate(this, phase == "work" || phase == "done")
    }

    private fun beepPhase(phase: String) {
        if (phase == "work") {
            beep(ToneGenerator.TONE_DTMF_3, 550)
            handler.postDelayed({ beep(ToneGenerator.TONE_DTMF_3, 550) }, 700L)
        } else if (phase == "done") playCompletionCue()
        else beep(ToneGenerator.TONE_DTMF_0, 900)
    }

    private fun speakOrBeep(words: String, phase: String) {
        if (speechReady) {
            val result = speech?.speak(words, TextToSpeech.QUEUE_FLUSH, null, "hiit-${System.nanoTime()}")
            if (result == TextToSpeech.SUCCESS) return
            beepPhase(phase)
            return
        }
        pendingSpeech = words
        pendingSpeechPhase = phase
        if (speech == null) initSpeech()
    }

    private fun initSpeech() {
        speech = runCatching {
            TextToSpeech(applicationContext) { status ->
                handler.post {
                    if (destroyed) return@post
                    val engine = speech ?: return@post
                    val language = if (status == TextToSpeech.SUCCESS) engine.setLanguage(Locale.KOREAN) else TextToSpeech.LANG_NOT_SUPPORTED
                    speechReady = language != TextToSpeech.LANG_MISSING_DATA && language != TextToSpeech.LANG_NOT_SUPPORTED
                    if (speechReady) {
                        engine.setAudioAttributes(speechAudioAttributes())
                        engine.setSpeechRate(1.05f)
                        pendingSpeech?.let {
                            if (engine.speak(it, TextToSpeech.QUEUE_FLUSH, null, "hiit-${System.nanoTime()}") != TextToSpeech.SUCCESS)
                                pendingSpeechPhase?.let { fallback -> beepPhase(fallback) }
                        }
                    } else pendingSpeechPhase?.let { beepPhase(it) }
                    pendingSpeech = null
                    pendingSpeechPhase = null
                }
            }
        }.getOrNull()
        if (speech == null) {
            pendingSpeechPhase?.let { beepPhase(it) }
            pendingSpeech = null
            pendingSpeechPhase = null
        }
    }

    private fun beep(type: Int, lengthMs: Int) {
        runCatching {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
            tone?.startTone(type, lengthMs)
        }
    }

    private fun saveSession() {
        session?.let { getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_STATE, it.toJson().toString()).apply() }
    }

    private fun finishService() {
        handler.removeCallbacks(ticker)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        handler.removeCallbacksAndMessages(null)
        speech?.shutdown()
        speech = null
        tone?.release()
        tone = null
        super.onDestroy()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 4200, Intent(this, MainActivity::class.java).putExtra("openHiit", true),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun controlIntent(action: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this, 4200 + requestCode, Intent(this, HiitTimerService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun ensureChannels() {
        notificationManager().createNotificationChannel(
            NotificationChannel(CHANNEL_TIMER, "HIIT 진행 타이머", NotificationManager.IMPORTANCE_LOW)
        )
        notificationManager().createNotificationChannel(
            NotificationChannel(CHANNEL_DONE, "HIIT 완료", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun notificationManager() = getSystemService(NotificationManager::class.java)

    private data class Session(
        val id: String,
        val mode: String,
        val warmup: Int,
        val work: Int,
        val recovery: Int,
        val rounds: Int,
        val cooldown: Int,
        val sound: Boolean,
        val voice: Boolean,
        val vibrate: Boolean,
        val startedAt: Long,
        var phase: String,
        var round: Int,
        var endAt: Long,
        var paused: Boolean = false,
        var pausedAt: Long = 0L,
        var remainingMs: Long = 0L,
        var totalPauseMs: Long = 0L,
        var doneRounds: Int = 0
    ) {
        fun durationMs(name: String): Long = (when (name) {
            "warmup" -> warmup
            "work" -> work
            "recovery" -> recovery
            else -> cooldown
        }) * 1000L

        fun configJson(): JSONObject = JSONObject()
            .put("warmup", warmup).put("work", work).put("recovery", recovery)
            .put("rounds", rounds).put("cooldown", cooldown)
            .put("mode", mode).put("sound", sound).put("voice", voice).put("vibrate", vibrate)

        fun toJson(): JSONObject = configJson()
            .put("id", id).put("startedAt", startedAt).put("phase", phase)
            .put("round", round).put("endAt", endAt).put("paused", paused)
            .put("pausedAt", pausedAt).put("remainingMs", remainingMs)
            .put("totalPauseMs", totalPauseMs).put("doneRounds", doneRounds)

        companion object {
            fun fromConfig(json: JSONObject, now: Long): Session {
                val warmup = json.optInt("warmup", 480).coerceIn(0, 1800)
                val work = json.optInt("work", 30).coerceIn(5, 180)
                val recovery = json.optInt("recovery", 90).coerceIn(10, 600)
                val rounds = json.optInt("rounds", 6).coerceIn(1, 20)
                val cooldown = json.optInt("cooldown", 300).coerceIn(0, 1800)
                val mode = if (json.optString("mode") == "run") "run" else "bike"
                val id = json.optString("id").takeIf { it.isNotBlank() } ?: now.toString()
                return Session(id, mode, warmup, work, recovery, rounds, cooldown,
                    json.optBoolean("sound", true), json.optBoolean("voice", true), json.optBoolean("vibrate", true), now,
                    "warmup", 1, now + warmup * 1000L, remainingMs = warmup * 1000L)
            }

            fun fromJson(json: JSONObject): Session = Session(
                json.getString("id"), json.optString("mode", "bike"),
                json.getInt("warmup"), json.getInt("work"), json.getInt("recovery"),
                json.getInt("rounds"), json.getInt("cooldown"),
                json.optBoolean("sound", true), json.optBoolean("voice", true), json.optBoolean("vibrate", true),
                json.getLong("startedAt"), json.getString("phase"), json.getInt("round"),
                json.getLong("endAt"), json.optBoolean("paused"), json.optLong("pausedAt"),
                json.optLong("remainingMs"), json.optLong("totalPauseMs"), json.optInt("doneRounds")
            )
        }
    }

    companion object {
        private const val PREFS = "hiit_timer"
        private const val KEY_STATE = "state"
        private const val KEY_DONE = "completion"
        private const val EXTRA_CONFIG = "config"
        private const val ACTION_START = "com.kevin.bulkuplog.HIIT_START"
        private const val ACTION_PAUSE = "com.kevin.bulkuplog.HIIT_PAUSE"
        private const val ACTION_RESUME = "com.kevin.bulkuplog.HIIT_RESUME"
        private const val ACTION_SKIP = "com.kevin.bulkuplog.HIIT_SKIP"
        private const val ACTION_STOP = "com.kevin.bulkuplog.HIIT_STOP"
        private const val CHANNEL_TIMER = "hiit_timer_v1"
        private const val CHANNEL_DONE = "hiit_done_v1"
        private const val ONGOING_ID = 4200
        private const val DONE_ID = 4201

        private fun readSession(context: Context): Session? = runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_STATE, null)
                ?.let { Session.fromJson(JSONObject(it)) }
        }.getOrNull()

        fun state(context: Context): String {
            val result = JSONObject()
            val current = readSession(context)
            result.put("active", current != null)
            if (current != null) {
                val data = current.toJson()
                data.put("remainingMs", if (current.paused) current.remainingMs
                    else (current.endAt - System.currentTimeMillis()).coerceAtLeast(0L))
                result.put("session", data)
            }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_DONE, null)
                ?.let { runCatching { result.put("completion", JSONObject(it)) } }
            return result.toString()
        }

        fun start(context: Context, configJson: String) {
            ContextCompat.startForegroundService(
                context, Intent(context, HiitTimerService::class.java)
                    .setAction(ACTION_START).putExtra(EXTRA_CONFIG, configJson)
            )
        }

        fun control(context: Context, action: String) {
            val mapped = when (action) {
                "pause" -> ACTION_PAUSE
                "resume" -> ACTION_RESUME
                "skip" -> ACTION_SKIP
                "stop" -> ACTION_STOP
                else -> return
            }
            context.startService(Intent(context, HiitTimerService::class.java).setAction(mapped))
        }

        fun testCue(context: Context, sound: Boolean, vibration: Boolean, voice: Boolean = false) {
            if (sound && voice) speakOnce(context, phaseText("work", 1))
            else if (sound) runCatching {
                val generator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
                generator.startTone(ToneGenerator.TONE_DTMF_3, 550)
                val callbacks = Handler(Looper.getMainLooper())
                callbacks.postDelayed({ generator.startTone(ToneGenerator.TONE_DTMF_3, 550) }, 700L)
                callbacks.postDelayed({ generator.release() }, 1450L)
            }
            if (vibration) vibrate(context, true)
        }

        private fun phaseText(phase: String, round: Int): String = when (phase) {
            "warmup" -> "준비 운동을 시작합니다. 편한 속도로 움직이며 몸을 천천히 풀어주세요."
            "work" -> "${round}회차 빠르게. 강도는 10점 중 7에서 8. 짧은 말만 할 수 있을 만큼 속도를 올려주세요."
            "recovery" -> "${round}회차 회복. 강도는 10점 중 2에서 3. 편하게 대화할 수 있을 만큼 속도를 낮춰주세요."
            "cooldown" -> "마무리 운동을 시작합니다. 강도를 낮추고 편하게 움직여주세요."
            else -> "운동을 완료했습니다. 수고하셨어요. 천천히 호흡을 고르세요."
        }

        private fun speechAudioAttributes(): AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        private fun speakOnce(context: Context, words: String) {
            var engine: TextToSpeech? = null
            val callbacks = Handler(Looper.getMainLooper())
            engine = runCatching {
                TextToSpeech(context.applicationContext) { status ->
                    callbacks.post {
                        val ready = engine
                        val language = if (status == TextToSpeech.SUCCESS) ready?.setLanguage(Locale.KOREAN) else TextToSpeech.LANG_NOT_SUPPORTED
                        if (ready != null && language != TextToSpeech.LANG_MISSING_DATA && language != TextToSpeech.LANG_NOT_SUPPORTED) {
                            ready.setAudioAttributes(speechAudioAttributes())
                            ready.setSpeechRate(1.05f)
                            if (ready.speak(words, TextToSpeech.QUEUE_FLUSH, null, "hiit-once-${System.nanoTime()}") != TextToSpeech.SUCCESS)
                                playCompletionCue()
                        } else playCompletionCue()
                        callbacks.postDelayed({ ready?.shutdown() }, 6000L)
                    }
                }
            }.getOrNull()
            if (engine == null) playCompletionCue()
        }

        fun clearCompletion(context: Context, id: String) {
            val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val savedId = runCatching { JSONObject(preferences.getString(KEY_DONE, null) ?: "{}").optString("id") }.getOrNull()
            if (savedId == id) preferences.edit().remove(KEY_DONE).apply()
        }

        private fun playCompletionCue() {
            runCatching {
                val generator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
                generator.startTone(ToneGenerator.TONE_DTMF_3, 1400)
                Handler(Looper.getMainLooper()).postDelayed({ generator.release() }, 1600L)
            }
        }

        private fun vibrate(context: Context, strong: Boolean) {
            val vibrator = context.getSystemService(Vibrator::class.java)
            if (!vibrator.hasVibrator()) return
            val pattern = if (strong) longArrayOf(0, 300, 120, 300) else longArrayOf(0, 550)
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        }
    }
}
