package io.github.kjh8078.voiceoverlay

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Foreground service that displays an edge floating button using
 * [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY].
 *
 * Primary UX flow:
 * 1) Tap floating button -> starts Korean [SpeechRecognizer] ("ko-KR") AND fans out up to 7
 *    configured target AI app icons in an arc around the button, showing "듣고 있어요" and the
 *    status card.
 * 2) User selects a target app icon either BEFORE or AFTER speech recognition completes.
 *    If recognition finishes before selection, the fan remains open waiting for selection.
 * 3) On confirmation -> copies final text to clipboard -> opens target app via ACTION_SEND (text/plain)
 *    if resolvable, else falls back to getLaunchIntentForPackage (FLAG_ACTIVITY_NEW_TASK).
 *
 * Safety principle:
 * "전송은 AI 앱에서 직접 누르세요. 이 앱은 대신 누르지 않습니다."
 * This service NEVER uses AccessibilityService, auto-click, or auto-send automation.
 */
class OverlayService : Service() {

    private enum class OverlayState {
        IDLE,
        LISTENING,
        AWAITING_TARGET
    }

    private lateinit var windowManager: WindowManager
    private var fabButton: TextView? = null
    private var fabParams: WindowManager.LayoutParams? = null
    private var edgeTab: TextView? = null
    private var edgeTabParams: WindowManager.LayoutParams? = null
    private var fabHidden: Boolean = false
    private var opacityReceiver: BroadcastReceiver? = null
    // v0.5.10: bottom "× 종료" drop target shown while the 말로 button is
    // being dragged; dropping the button on it stops the service.
    private var dismissTarget: TextView? = null
    private var dismissTargetParams: WindowManager.LayoutParams? = null
    private var dismissTargetHighlighted: Boolean = false

    // v0.5.2: NO full-screen overlay window. The old MATCH_PARENT root
    // swallowed every touch on screen (even where transparent), so when
    // recognition hung the whole phone looked frozen and other apps could
    // not be operated. Now two small NOT_TOUCH_MODAL windows: status card
    // (top) and fan bounding box only; touches outside pass through.
    private var fanCardWindow: View? = null
    private var fanOverlayRoot: FrameLayout? = null
    private var cachedInstalledApps: List<InstalledLauncherApp>? = null
    // v0.5.3: SpeechRecognizer MUST be used only from the main thread
    // (Android API contract). v0.5.2 moved create/start/cancel/destroy to
    // a background thread; createSpeechRecognizer off-main throws, the
    // uncaught exception killed the process, and the 말로 button never
    // appeared. Anti-freeze now relies on the small NOT_TOUCH_MODAL
    // windows (v0.5.2) + watchdog, with every recognizer call try/caught
    // so a recognizer failure can never take the button down.
    private var recognizerGeneration: Int = 0
    // v0.5.4 (N11): guards the deferred recognizer reset in
    // collapseAndCancel so it never runs after onDestroy.
    private var serviceDestroyed: Boolean = false
    private var pendingRecognizerReset: Runnable? = null
    // v0.5.4 (N8): last known display size; configuration changes that do
    // not actually resize the screen must not collapse an open fan.
    private var lastScreenW: Int = 0
    private var lastScreenH: Int = 0
    private var fanStatusTitle: TextView? = null
    private var fanTranscriptText: TextView? = null
    private var fanTargetHintText: TextView? = null
    private val fanIconBadges = LinkedHashMap<String, View>()
    private val fanAppLookup = LinkedHashMap<String, TargetApp>()

    private var speechRecognizer: SpeechRecognizer? = null
    // poc6: callbacks from a destroyed recognizer must not restart/collapse
    // the session that replaced it (restart button / mic handoff races).
    private var activeRecognizerToken: Any? = null
    // Experimental wake word ("하이 말로"): opt-in mic segmenter, IDLE only.
    private var wakeSegmenter: WakeWordSegmenter? = null
    private var wakeTemplates: List<WakeWordEngine.Template> = emptyList()
    private var wakeThreshold: Float = WakeWordEngine.DEFAULT_THRESHOLD
    private var wakePausedForEnroll: Boolean = false
    private var wakeCooldownUntilMs: Long = 0L
    // poc3 anti-rewake: a wake-opened session that ends with no speech
    // backs off (30s, 60s, 120s, ... cap 5min) instead of re-arming in
    // 600ms and matching the same room noise again and again.
    private var wakeOpenedSession: Boolean = false
    private var wakeEmptyStreak: Int = 0
    private var wakeSuppressUntilMs: Long = 0L
    private var currentState: OverlayState = OverlayState.IDLE
    private var selectedTargetApp: TargetApp? = null
    private var pendingTranscript: String? = null
    private var isCollapsing: Boolean = false
    // v5: speech segments accumulate across short pauses so a mid-sentence
    // breath does not finalize the utterance immediately.
    private val accumulatedSegments = mutableListOf<String>()
    private var lastPartial: String = ""
    private var inContinuation: Boolean = false
    private var graceDeadlineMs: Long = 0L
    // v0.5.5: first-speech window is separate from the post-segment
    // continuation grace. It used to share the 5s grace, so "듣고 있어요"
    // closed before the user even started speaking.
    private var initialListenArmed: Boolean = false
    // v0.5.6: speech activity tracking. Beginning/partial used to disarm
    // the 30s window AND the countdown, then a fast engine endpoint
    // (empty result / silence error) closed listening in 2-3s.
    private var speechStarted: Boolean = false
    private var lastSpeechActivityMs: Long = 0L
    // v0.5.7: actual voice activity from onRmsChanged. v0.5.6 anchored
    // the silence deadline only to beginning/partial-CHANGE, and ignored
    // RMS entirely, so speaking continuously while partials stopped
    // changing (or an engine endpoint at a slight pause followed by a
    // restart with no new partial) let the deadline expire mid-sentence.
    private var lastVoiceActivityMs: Long = 0L
    private var lastWatchdogArmMs: Long = 0L
    // v0.5.10: RMS (microphone level) is only an "audio is still arriving"
    // hint for the inactivity watchdog. It must NOT move lastVoiceActivityMs
    // (the silence deadline): in a car / cafe / TV the ambient level stays
    // above the threshold forever, so the v0.5.7 RMS stamp kept the 8s
    // auto-complete from firing and dragged every noisy session to the
    // 120s cap. The deadline now follows real speech events only.
    private var lastRmsActivityMs: Long = 0L
    // v0.5.10: consecutive non-pause recognition failures of the same error
    // code in one session (see onErrorMain).
    private var consecutiveTransientErrors: Int = 0
    private var lastTransientErrorCode: Int = -1
    private var emptyContinuationRestarts: Int = 0
    // v0.5.1 anti-freeze: recognizer session bookkeeping. A hung engine
    // (no onResults/onError) or a partial->error->restart loop used to keep
    // the full-screen overlay up indefinitely (watchdog was 180s and kept
    // being re-armed), so the phone looked frozen and nothing responded.
    private var recognizerActive: Boolean = false
    private var totalRestartsThisSession: Int = 0
    private var sessionStartedAtMs: Long = 0L
    // v0.5.7: firing does NOT finalize blindly. If voice activity (RMS /
    // partial) happened after this was armed, push the deadline out to a
    // full silence window from the last voice and re-check then. Only a
    // truly silent window finalizes.
    private val silenceGraceRunnable: Runnable = Runnable {
        if (currentState == OverlayState.LISTENING && !isCollapsing &&
            System.currentTimeMillis() - sessionStartedAtMs < SESSION_CAP_MS
        ) {
            val silentForMs = System.currentTimeMillis() - lastVoiceActivityMs
            val window = silenceEndMs()
            if (lastVoiceActivityMs > 0L && silentForMs < window) {
                graceDeadlineMs = lastVoiceActivityMs + window
                mainHandler.postDelayed(
                    silenceGraceRunnable,
                    (graceDeadlineMs - System.currentTimeMillis()).coerceAtLeast(250L)
                )
                ensureCountdownTick()
                refreshListeningTitle()
            } else {
                finalizeAfterSilenceGrace()
            }
        } else {
            finalizeAfterSilenceGrace()
        }
    }
    private val initialListenTimeoutRunnable: Runnable = Runnable {
        if (currentState == OverlayState.LISTENING && initialListenArmed &&
            lastVoiceActivityMs > 0L &&
            System.currentTimeMillis() - lastVoiceActivityMs < MIN_SILENCE_END_MS &&
            System.currentTimeMillis() - sessionStartedAtMs < SESSION_CAP_MS
        ) {
            // Voice is arriving but no words yet: do not close at 30s.
            graceDeadlineMs = System.currentTimeMillis() + MIN_SILENCE_END_MS
            mainHandler.postDelayed(initialListenTimeoutRunnable, MIN_SILENCE_END_MS)
            ensureCountdownTick()
            refreshListeningTitle()
        } else if (currentState == OverlayState.LISTENING && initialListenArmed) {
            initialListenArmed = false
            if (accumulatedSegments.isEmpty() && lastPartial.isNotBlank()) {
                mergeSegment(lastPartial)
                finalizeAfterSilenceGrace()
            } else if (accumulatedSegments.isEmpty()) {
                collapseAndCancel(showToastMessage = noSpeechCloseMessage())
            }
        }
    }
    /** v0.5.10: tell the real reason when listening ends with no words:
     *  the 30s first-speech window expired, or the 120s session cap was hit
     *  (the old text always said "30초" even after a 120s session). */
    private fun noSpeechCloseMessage(): String =
        if (System.currentTimeMillis() - sessionStartedAtMs >= SESSION_CAP_MS) SESSION_CAP_TOAST
        else "30초 동안 음성이 없어 닫았어요. 다시 눌러 주세요."

    private val graceTickRunnable = object : Runnable {
        override fun run() {
            // v0.5.7: never let the tick chain die mid-session (it used to
            // return without reposting on any non-LISTENING moment, which
            // froze/killed the countdown). Only IDLE stops it.
            if (currentState == OverlayState.IDLE) return
            if (currentState == OverlayState.LISTENING && graceDeadlineMs <= 0L && !isCollapsing) {
                // Self-heal: a listening session must always have a
                // deadline so the countdown number never disappears.
                if (accumulatedSegments.isEmpty() && lastPartial.isBlank()) {
                    armInitialListenWindow()
                } else {
                    armSilenceGrace()
                }
            }
            refreshListeningTitle()
            mainHandler.postDelayed(this, 250L)
        }
    }

    /** Countdown is part of the title for the whole listening session;
     *  callbacks must call this instead of overwriting the title, which
     *  is what made the countdown disappear (v0.5.6). */
    private fun refreshListeningTitle() {
        if (currentState != OverlayState.LISTENING) return
        // v0.5.7: effective deadline also reflects recent voice activity,
        // and the number is ALWAYS shown while listening. The old
        // remainMs<=0 branch dropped the number ("듣고 있어요" only),
        // which is exactly the disappearing countdown the user saw.
        val effectiveDeadlineMs = effectiveDeadlineMs()
        val remainSec = ((effectiveDeadlineMs - System.currentTimeMillis() + 999) / 1000)
            .toInt().coerceAtLeast(1)
        fanStatusTitle?.text =
            if (accumulatedSegments.isEmpty() && lastPartial.isBlank()) {
                "듣고 있어요 (${remainSec}초)"
            } else {
                "계속 말씀하시면 이어서 들어요 (${remainSec}초)"
            }
    }

    /** Deadline including recent voice activity (v0.5.7). Error/empty
     *  restart checks must use this, not the raw armed deadline, or an
     *  engine error arriving just after the armed deadline while the
     *  user was still speaking finalizes mid-sentence. */
    private fun effectiveDeadlineMs(): Long {
        val voiceDeadlineMs = if (lastVoiceActivityMs > 0L) {
            lastVoiceActivityMs + silenceEndMs()
        } else 0L
        return maxOf(graceDeadlineMs, voiceDeadlineMs)
    }

    private fun ensureCountdownTick() {
        mainHandler.removeCallbacks(graceTickRunnable)
        mainHandler.post(graceTickRunnable)
    }

    /** Silence after speech must last at least 2-3s before ending;
     *  the user setting (default 8s) wins when it is longer. */
    private fun silenceEndMs(): Long =
        if (continuationEnabled()) maxOf(continuationGraceMs(), MIN_SILENCE_END_MS)
        else MIN_SILENCE_END_MS

    /**
     * Speech activity (beginning / changed partial / end-of-speech with
     * text): move the deadline out to a full silence window from NOW
     * instead of disarming the countdown. Engine endpoints/errors before
     * this deadline only restart listening; they never finalize/close.
     */
    private fun noteSpeechActivity(firstWordsWindow: Boolean = false) {
        speechStarted = true
        lastSpeechActivityMs = System.currentTimeMillis()
        lastVoiceActivityMs = lastSpeechActivityMs
        initialListenArmed = false
        mainHandler.removeCallbacks(initialListenTimeoutRunnable)
        val window = if (firstWordsWindow) maxOf(silenceEndMs(), 8_000L) else silenceEndMs()
        graceDeadlineMs = lastSpeechActivityMs + window
        mainHandler.removeCallbacks(silenceGraceRunnable)
        mainHandler.postDelayed(silenceGraceRunnable, window)
        ensureCountdownTick()
        refreshListeningTitle()
    }

    private val listeningWatchdog: Runnable = Runnable {
        val now = System.currentTimeMillis()
        val voiceRecent = lastVoiceActivityMs > 0L && now - lastVoiceActivityMs < silenceEndMs()
        val rmsRecent = lastRmsActivityMs > 0L && now - lastRmsActivityMs < silenceEndMs()
        if (currentState == OverlayState.LISTENING &&
            (voiceRecent || rmsRecent) &&
            now - sessionStartedAtMs < SESSION_CAP_MS
        ) {
            // v0.5.10: real speech OR a recent microphone level (RMS) means
            // the engine is still receiving audio, not hung. RMS only keeps
            // this watchdog from firing; it no longer moves the silence
            // deadline (see lastRmsActivityMs).
            armInactivityWatchdog()
        } else if (currentState == OverlayState.LISTENING && initialListenArmed &&
            now < graceDeadlineMs
        ) {
            // Still inside the 30s start window: the initial timeout
            // runnable is the bound here, not the inactivity watchdog.
            mainHandler.postDelayed(
                listeningWatchdog,
                (graceDeadlineMs - now + 500L).coerceAtLeast(500L)
            )
        } else if (currentState == OverlayState.LISTENING) {
            // No recognizer callback for INACTIVITY_TIMEOUT_MS, or the
            // absolute session cap was hit: never leave the full-screen
            // overlay blocking the phone. Finalize what we have, else close.
            if (accumulatedSegments.isNotEmpty() || lastPartial.isNotBlank()) {
                if (accumulatedSegments.isEmpty()) mergeSegment(lastPartial)
                finalizeAfterSilenceGrace()
            } else {
                collapseAndCancel(
                    showToastMessage = if (now - sessionStartedAtMs >= SESSION_CAP_MS)
                        SESSION_CAP_TOAST
                    else "음성 입력이 멈춰서 닫았어요. 다시 눌러 주세요."
                )
            }
        } else if (currentState == OverlayState.AWAITING_TARGET) {
            // v0.5.4 (N5): never drop a dictated sentence on timeout.
            // Copy it to the clipboard first so the user can still paste.
            val text = stripVoiceSendCommand(
                pendingTranscript?.trim()
                    ?.ifBlank { null }
                    ?: accumulatedSegments.joinToString(" ").trim()
            )
            if (text.isNotBlank()) copyToClipboard(text)
            collapseAndCancel(
                showToastMessage = if (text.isNotBlank())
                    "문장을 클립보드에 복사했어요. 붙여넣어 사용하세요."
                else "음성 입력 시간이 초과되어 닫았어요."
            )
        }
    }

    /** Arms the no-callback watchdog, bounded by the absolute session cap. */
    private fun armInactivityWatchdog() {
        lastWatchdogArmMs = System.currentTimeMillis()
        mainHandler.removeCallbacks(listeningWatchdog)
        val elapsed = System.currentTimeMillis() - sessionStartedAtMs
        val remainingCap = (SESSION_CAP_MS - elapsed).coerceAtLeast(1_000L)
        mainHandler.postDelayed(
            listeningWatchdog,
            minOf(INACTIVITY_TIMEOUT_MS, remainingCap)
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // v0.5.4 (N4): every WindowManager call goes through these helpers.
    // Permission revocation, detach races, or display transitions can
    // throw BadToken/IllegalArgument here and used to crash the service.
    // v0.5.11: only the 말로 button itself is critical. An auxiliary
    // window (edge tab, dismiss target, status card, fan) failing to
    // attach must not stop the whole service; its caller already
    // degrades (collapse / no tab / no drop target).
    private fun safeAddView(
        view: View,
        params: WindowManager.LayoutParams,
        critical: Boolean = false
    ): Boolean =
        try {
            windowManager.addView(view, params)
            true
        } catch (_: Exception) {
            showToast("화면에 표시하지 못했어요. '다른 앱 위에 표시' 권한을 확인해 주세요.")
            if (critical) stopSelf()
            false
        }

    private fun safeUpdateView(view: View, params: WindowManager.LayoutParams): Boolean =
        try {
            windowManager.updateViewLayout(view, params)
            true
        } catch (_: Exception) {
            false // detached/revoked: next ensureFabAttached() self-heals
        }

    private fun safeRemoveView(view: View?): Boolean {
        if (view == null || !view.isAttachedToWindow) return false
        return try {
            windowManager.removeView(view)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val (initialW, initialH) = getScreenSizePx()
        lastScreenW = initialW
        lastScreenH = initialH
        createNotificationChannel()
        fabHidden = prefs().getBoolean(VoiceOverlayPrefs.KEY_FAB_HIDDEN, false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED) {
                    wakePausedForEnroll =
                        intent.getBooleanExtra("pause_for_enroll", false)
                    syncWakeWordListener()
                    refreshNotification()
                } else {
                    applyOpacity()
                }
            }
        }
        opacityReceiver = receiver
        val filter = IntentFilter(VoiceOverlayPrefs.ACTION_UPDATE_OPACITY).apply {
            addAction(VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
    }

    private fun prefs() =
        getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)

    private fun opacityPercent(): Int = prefs()
        .getInt(VoiceOverlayPrefs.KEY_OVERLAY_OPACITY, VoiceOverlayPrefs.DEFAULT_OPACITY)
        .coerceIn(VoiceOverlayPrefs.MIN_OPACITY, 100)

    private fun opacityAlpha(): Float = opacityPercent() / 100f

    private fun continuationEnabled(): Boolean =
        prefs().getBoolean(VoiceOverlayPrefs.KEY_CONTINUATION_ENABLED, true)

    private fun continuationGraceMs(): Long = prefs()
        .getInt(
            VoiceOverlayPrefs.KEY_CONTINUATION_GRACE_MS,
            VoiceOverlayPrefs.DEFAULT_CONTINUATION_GRACE_MS
        )
        .coerceIn(
            VoiceOverlayPrefs.MIN_CONTINUATION_GRACE_MS,
            VoiceOverlayPrefs.MAX_CONTINUATION_GRACE_MS
        ).toLong()

    /** (Re)starts the post-segment silence-grace countdown. */
    private fun armSilenceGrace() {
        initialListenArmed = false
        mainHandler.removeCallbacks(initialListenTimeoutRunnable)
        val grace = silenceEndMs()
        graceDeadlineMs = System.currentTimeMillis() + grace
        mainHandler.removeCallbacks(silenceGraceRunnable)
        mainHandler.postDelayed(silenceGraceRunnable, grace)
        ensureCountdownTick()
        refreshListeningTitle()
    }

    /**
     * v0.5.5: give the user a full 30s to START speaking after tapping.
     * Silence errors during this window restart the recognizer without
     * shortening it (the old code armed the 5s continuation grace at tap
     * time, so listening ended in under 5s). Speech beginning or a
     * partial result disarms this window; the inactivity watchdog and
     * 완료/닫기/취소 still bound a hung engine.
     */
    private fun armInitialListenWindow() {
        initialListenArmed = true
        graceDeadlineMs = System.currentTimeMillis() + INITIAL_LISTEN_WINDOW_MS
        mainHandler.removeCallbacks(silenceGraceRunnable)
        mainHandler.removeCallbacks(initialListenTimeoutRunnable)
        mainHandler.postDelayed(initialListenTimeoutRunnable, INITIAL_LISTEN_WINDOW_MS)
        ensureCountdownTick()
        refreshListeningTitle()
    }

    private fun disarmInitialListenWindow() {
        if (!initialListenArmed) return
        initialListenArmed = false
        graceDeadlineMs = 0L
        mainHandler.removeCallbacks(initialListenTimeoutRunnable)
        // v0.5.6: do not remove the countdown tick here.
    }

    private fun disarmSilenceGrace() {
        initialListenArmed = false
        graceDeadlineMs = 0L
        mainHandler.removeCallbacks(silenceGraceRunnable)
        mainHandler.removeCallbacks(initialListenTimeoutRunnable)
        mainHandler.removeCallbacks(graceTickRunnable)
    }

    /**
     * Merges a new segment, dropping a repeated overlap tail/head some engines
     * emit when listening restarts (e.g. prev "...내일 회의" + next "회의 자료").
     */
    private fun mergeSegment(segment: String) {
        val seg = segment.trim()
        if (seg.isBlank()) return
        val prev = accumulatedSegments.lastOrNull()
        if (prev == null) { accumulatedSegments.add(seg); return }
        if (seg == prev || prev.endsWith(seg)) return
        val prevWords = prev.split(Regex("\\s+"))
        val segWords = seg.split(Regex("\\s+"))
        var overlap = 0
        val maxOverlap = minOf(prevWords.size, segWords.size, 6)
        for (k in maxOverlap downTo 1) {
            if (prevWords.takeLast(k) == segWords.take(k)) { overlap = k; break }
        }
        val rest = segWords.drop(overlap).joinToString(" ")
        if (rest.isNotBlank()) accumulatedSegments.add(rest)
    }

    /** Applies the user transparency setting to the floating button / edge tab / fan dim. */
    private fun applyOpacity() {
        fabButton?.alpha = opacityAlpha()
        edgeTab?.alpha = opacityAlpha()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ background restart can deliver a null intent; never
        // try to (re)start a microphone FGS from that state.
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this) || !hasAudioPermission()) {
            // Never fail silently: that looked like "버튼이 아예 없어요".
            showToast(
                if (!Settings.canDrawOverlays(this))
                    "말로 버튼을 띄우려면 '다른 앱 위에 표시' 권한이 필요해요. 앱 설정에서 허용해 주세요."
                else
                    "말로 버튼을 띄우려면 마이크 권한이 필요해요. 앱 설정에서 허용해 주세요."
            )
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundWithType()) return START_NOT_STICKY

        // Button first, recognizer second: even if recognizer init fails,
        // the 말로 button must be on screen.
        ensureFabAttached()
        initSpeechRecognizer()
        when (intent?.action) {
            ACTION_HIDE_FAB -> setFabHidden(true, announce = true)
            ACTION_SHOW_FAB -> setFabHidden(false, announce = true)
            ACTION_TOGGLE_FAB -> setFabHidden(!fabHidden, announce = true)
            // poc6: external trigger = same as tapping the 말로 button
            // (notification action / settings button). Never cancels an
            // open session; a second trigger while listening is ignored.
            ACTION_TRIGGER_FAB -> {
                if (currentState == OverlayState.IDLE) {
                    onFloatingButtonTapped()
                } else {
                    showToast("이미 말하기 창이 열려 있어요.")
                }
            }
            else -> if (fabHidden) setFabHidden(true, announce = false)
        }
        applyOpacity()
        syncWakeWordListener()

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Foldable fold/unfold and rotation change the display size under
        // already-attached overlay windows. v0.5.4 (N8): only collapse the
        // fan when the size ACTUALLY changed; font-scale/locale changes
        // also deliver onConfigurationChanged and must not kill a session.
        val (screenW, screenH) = getScreenSizePx()
        val sizeChanged = screenW != lastScreenW || screenH != lastScreenH
        lastScreenW = screenW
        lastScreenH = screenH
        // v0.5.10: a screen resize (fold/unfold/rotation) invalidates the
        // bottom drop target position; drop it (the next drag shows it again).
        if (sizeChanged) hideDismissTarget()
        if (sizeChanged && (currentState != OverlayState.IDLE || fanOverlayRoot != null)) {
            // v0.5.11: fold/unfold/rotation must not drop dictated text.
            collapsePreservingTranscript()
        }
        val fabSizePx = dp(FAB_SIZE_DP)
        val edgeMarginPx = dp(EDGE_MARGIN_DP)
        fabParams?.let { params ->
            params.x = params.x.coerceIn(0, (screenW - fabSizePx).coerceAtLeast(0))
            params.y = params.y.coerceIn(dp(40), (screenH - fabSizePx - dp(40)).coerceAtLeast(dp(40)))
            fabButton?.let { button ->
                if (safeUpdateView(button, params)) {
                    snapButtonToNearestEdge(button, params, fabSizePx, edgeMarginPx)
                }
            }
        }
        if (fabHidden) {
            safeRemoveView(edgeTab)
            edgeTab = null
            edgeTabParams = null
            showEdgeTab()
        }
        applyOpacity()
    }

    override fun onDestroy() {
        serviceDestroyed = true
        stopWakeSegmenter()
        pendingRecognizerReset?.let { mainHandler.removeCallbacks(it) }
        pendingRecognizerReset = null
        mainHandler.removeCallbacks(listeningWatchdog)
        disarmSilenceGrace()
        currentState = OverlayState.IDLE
        recognizerGeneration++
        val rec = speechRecognizer
        speechRecognizer = null
        try { rec?.cancel() } catch (_: Exception) { }
        try { rec?.destroy() } catch (_: Exception) { }

        opacityReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) { }
        }
        opacityReceiver = null
        hideDismissTarget()
        removeFanOverlay()
        safeRemoveView(edgeTab)
        edgeTab = null
        safeRemoveView(fabButton)
        fabButton = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("말로 AI 실행 중")
            .setContentText(
                if (wakeSegmenter?.isRunning == true)
                    "'하이 말로' 호출 대기 중 (실험) · 1시간 뒤 자동 꺼짐"
                else
                    "가장자리 플로팅 버튼을 눌러 말하고 AI 앱을 선택하세요."
            )
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(
                android.R.drawable.ic_btn_speak_now,
                "말로 시작",
                PendingIntent.getService(
                    this, 2,
                    Intent(this, OverlayService::class.java).setAction(ACTION_TRIGGER_FAB),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                if (fabHidden) "버튼 보이기" else "버튼 숨기기",
                PendingIntent.getService(
                    this, 1,
                    Intent(this, OverlayService::class.java).setAction(ACTION_TOGGLE_FAB),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
        return notification
    }

    /**
     * v0.5.11: refreshing the hide/show action label only needs
     * NotificationManager.notify(). Re-calling startForeground() for a
     * microphone FGS from a background-ish state (notification action,
     * long-press) can throw on Android 14+ and used to stop the service.
     */
    private fun refreshNotification() {
        try {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
            // Label refresh is cosmetic; never take the button down for it.
        }
    }

    private fun startForegroundWithType(): Boolean {
        val notification = buildNotification()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (_: SecurityException) {
            stopSelf()
            false
        } catch (_: IllegalStateException) {
            stopSelf()
            false
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "말로 AI 서비스",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "플로팅 음성 입력 오버레이 유지용 알림"
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun attachFloatingEdgeButton() {
        val (screenW, screenH) = getScreenSizePx()
        val buttonSizePx = dp(FAB_SIZE_DP)
        val edgeMarginPx = dp(EDGE_MARGIN_DP)

        val button = TextView(this).apply {
            text = "말로"
            contentDescription = "음성 입력 및 AI 앱 부채꼴 열기"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            width = buttonSizePx
            height = buttonSizePx
            elevation = dp(6).toFloat()
            alpha = opacityAlpha()
            background = circleDrawable(COLOR_IDLE, strokeColorHex = "#FDE047", strokeDp = 3)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Default to the right edge of the screen.
            x = (screenW - buttonSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
            y = ((screenH - buttonSizePx) / 2).coerceAtLeast(dp(80))
        }

        var longPressFired = false
        val longPressRunnable = Runnable {
            longPressFired = true
            // v0.5.11: hiding mid-gesture must not leave the drop target up.
            hideDismissTarget()
            setFabHidden(true, announce = true)
        }
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var touchDownX = 0f
        var touchDownY = 0f
        var isDragging = false

        button.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchDownX = event.rawX
                    touchDownY = event.rawY
                    isDragging = false
                    longPressFired = false
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    // v0.5.11: after a long-press hide, ignore the rest of
                    // this gesture so it cannot start a drag (and re-show
                    // the "× 종료" target) on the hidden button.
                    if (longPressFired) return@setOnTouchListener true
                    val dx = (event.rawX - touchDownX).toInt()
                    val dy = (event.rawY - touchDownY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (isDragging) {
                        // v0.5.10: while dragging, show the bottom "× 종료"
                        // drop target and highlight it when the button is
                        // over it.
                        showDismissTarget()
                        val (curW, curH) = getScreenSizePx()
                        params.x = (initialX + dx).coerceIn(0, (curW - buttonSizePx).coerceAtLeast(0))
                        params.y = (initialY + dy).coerceIn(dp(40), (curH - buttonSizePx - dp(40)).coerceAtLeast(dp(40)))
                        safeUpdateView(button, params)
                        updateDismissTargetHighlight(
                            isOverDismissTarget(
                                params.x + buttonSizePx / 2f,
                                params.y + buttonSizePx / 2f
                            )
                        )
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (longPressFired) {
                        // Already hidden by long-press; swallow the release.
                        hideDismissTarget()
                    } else if (isDragging) {
                        val dropOnTarget = dismissTarget != null &&
                            isOverDismissTarget(
                                params.x + buttonSizePx / 2f,
                                params.y + buttonSizePx / 2f
                            )
                        hideDismissTarget()
                        if (dropOnTarget) {
                            // v0.5.10: dropped on the bottom "× 종료" target ->
                            // stop the overlay service and remove the 말로 button.
                            showToast("말로 AI를 종료했어요")
                            stopSelf()
                        } else {
                            snapButtonToNearestEdge(button, params, buttonSizePx, edgeMarginPx)
                        }
                    } else {
                        onFloatingButtonTapped()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    hideDismissTarget()
                    true
                }
                else -> false
            }
        }

        // e.g. overlay permission revoked between check and addView.
        // Keep fabButton null so the next start retries instead of
        // crashing the service (button gone for good).
        if (!safeAddView(button, params, critical = true)) {
            fabButton = null
            fabParams = null
            return
        }
        fabButton = button
        fabParams = params
    }

    /**
     * Self-heal on every (re)start: after an app update the service is
     * killed and restarted, and a stale/detached/GONE button must not
     * leave the user with no 말로 button at all.
     */
    private fun ensureFabAttached() {
        val existing = fabButton
        if (existing == null || !existing.isAttachedToWindow) {
            fabButton = null
            fabParams = null
            attachFloatingEdgeButton()
            return
        }
        // Clamp a position saved on a different display size (fold/rotate).
        fabParams?.let { params ->
            val (screenW, screenH) = getScreenSizePx()
            val fabSizePx = dp(FAB_SIZE_DP)
            params.x = params.x.coerceIn(0, (screenW - fabSizePx).coerceAtLeast(0))
            params.y = params.y.coerceIn(dp(40), (screenH - fabSizePx - dp(40)).coerceAtLeast(dp(40)))
            safeUpdateView(existing, params)
        }
        if (!fabHidden && currentState == OverlayState.IDLE) {
            existing.visibility = View.VISIBLE
        }
        existing.alpha = opacityAlpha()
    }

    /**
     * Hides the floating button (long-press, notification, or settings) leaving only a
     * slim edge tab; tapping the tab (or notification/settings "보이기") recalls it.
     */
    private fun setFabHidden(hidden: Boolean, announce: Boolean) {
        fabHidden = hidden
        prefs().edit().putBoolean(VoiceOverlayPrefs.KEY_FAB_HIDDEN, hidden).apply()
        if (hidden) {
            if (currentState != OverlayState.IDLE) collapsePreservingTranscript()
            fabButton?.visibility = View.GONE
            showEdgeTab()
            if (announce) showToast("버튼을 숨겼어요. 가장자리 탭을 누르면 다시 불러옵니다.")
        } else {
            safeRemoveView(edgeTab)
            edgeTab = null
            edgeTabParams = null
            if (currentState == OverlayState.IDLE) fabButton?.visibility = View.VISIBLE
            applyOpacity()
            if (announce) showToast("버튼을 불러왔어요.")
        }
        refreshNotification() // refresh notification hide/show action label
    }

    private fun showEdgeTab() {
        if (edgeTab != null) return
        val params = fabParams ?: return
        val (screenW, _) = getScreenSizePx()
        val fabSizePx = dp(FAB_SIZE_DP)
        val onRight = params.x + fabSizePx / 2f >= screenW / 2f
        val tabW = dp(28)
        val tabH = dp(76)
        val tab = TextView(this).apply {
            text = if (onRight) "‹" else "›"
            contentDescription = "플로팅 버튼 불러오기"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            alpha = opacityAlpha()
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = if (onRight) {
                    floatArrayOf(dp(12).toFloat(), dp(12).toFloat(), 0f, 0f, 0f, 0f, dp(12).toFloat(), dp(12).toFloat())
                } else {
                    floatArrayOf(0f, 0f, dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), 0f, 0f)
                }
                setColor(safeParseColor(COLOR_IDLE))
                setStroke(dp(1), Color.WHITE)
            }
            setOnClickListener { setFabHidden(false, announce = false) }
            // Keep the tab tappable instead of triggering the system edge
            // back gesture (API 29+).
            post {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && width > 0 && height > 0) {
                    systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
                }
            }
        }
        val tabParams = WindowManager.LayoutParams(
            tabW, tabH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (onRight) (screenW - tabW).coerceAtLeast(0) else 0
            y = (params.y + fabSizePx / 2 - tabH / 2).coerceAtLeast(dp(40))
        }
        if (!safeAddView(tab, tabParams)) {
            edgeTab = null
            edgeTabParams = null
            return
        }
        edgeTab = tab
        edgeTabParams = tabParams
    }

    private fun snapButtonToNearestEdge(
        button: View,
        params: WindowManager.LayoutParams,
        buttonSizePx: Int,
        edgeMarginPx: Int
    ) {
        val (screenW, _) = getScreenSizePx()
        val centerX = params.x + buttonSizePx / 2f
        val side = FanLayoutCalculator.determineEdgeSide(centerX, screenW.toFloat())
        params.x = if (side == EdgeSide.RIGHT) {
            (screenW - buttonSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        } else {
            edgeMarginPx
        }
        safeUpdateView(button, params)
    }

    /** v0.5.10: bottom "× 종료" drop target, shown while the 말로 button is
     *  being dragged (messenger-bubble style). It is a small NOT_FOCUSABLE |
     *  NOT_TOUCHABLE overlay window, so it never steals touches from the app
     *  underneath. Dropping the button on it stops the service. */
    private fun showDismissTarget() {
        if (dismissTarget != null) return
        val (screenW, screenH) = getScreenSizePx()
        val targetW = dp(DISMISS_TARGET_W_DP)
        val targetH = dp(DISMISS_TARGET_H_DP)
        val bottomMargin = dp(DISMISS_TARGET_BOTTOM_MARGIN_DP)
        val view = TextView(this).apply {
            text = DISMISS_TARGET_LABEL
            contentDescription = "여기에 놓으면 말로 AI를 종료합니다"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, Typeface.BOLD)
            elevation = dp(12).toFloat()
            background = dismissTargetDrawable(highlighted = false)
        }
        val params = WindowManager.LayoutParams(
            targetW,
            targetH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Centered horizontally; leave room for the navigation bar /
            // gesture area at the bottom.
            x = ((screenW - targetW) / 2).coerceAtLeast(0)
            y = (screenH - targetH - bottomMargin).coerceAtLeast(dp(40))
        }
        if (!safeAddView(view, params)) return
        dismissTarget = view
        dismissTargetParams = params
        dismissTargetHighlighted = false
    }

    private fun hideDismissTarget() {
        safeRemoveView(dismissTarget)
        dismissTarget = null
        dismissTargetParams = null
        dismissTargetHighlighted = false
    }

    private fun updateDismissTargetHighlight(highlighted: Boolean) {
        if (dismissTargetHighlighted == highlighted) return
        dismissTargetHighlighted = highlighted
        val view = dismissTarget ?: return
        view.text = if (highlighted) DISMISS_TARGET_LABEL_ACTIVE else DISMISS_TARGET_LABEL
        view.background = dismissTargetDrawable(highlighted)
        view.scaleX = if (highlighted) 1.08f else 1f
        view.scaleY = if (highlighted) 1.08f else 1f
    }

    private fun dismissTargetDrawable(highlighted: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(DISMISS_TARGET_H_DP / 2).toFloat()
            setColor(safeParseColor(if (highlighted) "#FFC81E1E" else "#E60B0D10"))
            setStroke(
                dp(if (highlighted) 3 else 2),
                safeParseColor(if (highlighted) "#FDE047" else "#FFFFFF")
            )
        }

    /** True when the FAB center is on (or within a finger-friendly margin of)
     *  the bottom drop target. */
    private fun isOverDismissTarget(centerX: Float, centerY: Float): Boolean {
        val p = dismissTargetParams ?: return false
        val marginPx = dp(24)
        return centerX >= p.x - marginPx &&
            centerX <= p.x + p.width + marginPx &&
            centerY >= p.y - marginPx &&
            centerY <= p.y + p.height + marginPx
    }

    /** Creates the recognizer on the MAIN thread (API requirement).
     *  Failure is swallowed: the 말로 button stays up and tapping it
     *  retries init instead of the whole service dying. */
    private fun initSpeechRecognizer() {
        if (speechRecognizer != null) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showToast("이 기기에서 음성 인식 서비스를 사용할 수 없습니다.")
            return
        }
        try {
            val token = Any()
            activeRecognizerToken = token
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                private fun stale() = token !== activeRecognizerToken
                override fun onReadyForSpeech(params: Bundle?) { mainHandler.post { onReadyForSpeechMain(params) } }
                private fun onReadyForSpeechMain(params: Bundle?) {
                    if (stale()) return
                    if (currentState == OverlayState.LISTENING) {
                        armInactivityWatchdog()
                        ensureCountdownTick()
                        refreshListeningTitle()
                    }
                }

                override fun onBeginningOfSpeech() { mainHandler.post { onBeginningOfSpeechMain() } }
                private fun onBeginningOfSpeechMain() {
                    if (stale()) return
                    if (currentState == OverlayState.LISTENING) {
                        // v0.5.6: speech started -> silence deadline from
                        // now, countdown stays. Do NOT disarm everything:
                        // a fast endpoint then closed listening in 2-3s.
                        noteSpeechActivity(
                            firstWordsWindow = accumulatedSegments.isEmpty() && lastPartial.isBlank()
                        )
                        armInactivityWatchdog()
                    }
                }

                override fun onRmsChanged(rmsdB: Float) { mainHandler.post { onRmsChangedMain(rmsdB) } }
                private fun onRmsChangedMain(rmsdB: Float) {
                    if (stale()) return
                    if (currentState != OverlayState.LISTENING) return
                    // v0.5.10: RMS is only an "audio is still arriving" hint
                    // for the inactivity watchdog. It does NOT touch
                    // lastVoiceActivityMs / the silence deadline: ambient
                    // noise (car, cafe, TV) stays above the threshold forever
                    // and used to hold the 8s auto-complete at "8초" until
                    // the 120s cap. The deadline now follows real speech
                    // events (beginning / partial / results) only.
                    if (rmsdB >= VOICE_RMS_THRESHOLD_DB) {
                        lastRmsActivityMs = System.currentTimeMillis()
                        if (System.currentTimeMillis() - lastWatchdogArmMs > 5_000L) {
                            armInactivityWatchdog()
                        }
                    }
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() { mainHandler.post { onEndOfSpeechMain() } }
                private fun onEndOfSpeechMain() {
                    if (stale()) return
                    if (currentState == OverlayState.LISTENING) {
                        // Full silence window starts when speech ends.
                        if (accumulatedSegments.isNotEmpty() || lastPartial.isNotBlank()) {
                            noteSpeechActivity()
                        } else {
                            refreshListeningTitle()
                        }
                    }
                }

                override fun onError(error: Int) { mainHandler.post { onErrorMain(error) } }
                private fun onErrorMain(error: Int) {
                    if (stale()) return
                    recognizerActive = false
                    if (currentState != OverlayState.LISTENING) return
                    armInactivityWatchdog()
                    val fatal = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                        error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                    if (fatal) {
                        collapseAndCancel(showToastMessage = mapSpeechError(error))
                        return
                    }
                    // v0.5.10: a repeated real failure (network / audio /
                    // client / server / rate limit...) used to be retried
                    // silently until the deadline and ended with "인식된
                    // 문장이 없습니다", hiding the cause. After 3 consecutive
                    // failures of the same error code, stop and tell the
                    // user what failed. Normal pause outcomes (NO_MATCH /
                    // SPEECH_TIMEOUT / BUSY) while waiting for speech are
                    // not failures and do not count.
                    // poc5: ERROR_AUDIO usually means the mic was still
                    // being handed over (wake listener / previous session),
                    // not a real failure; retry it like BUSY instead of
                    // counting toward the 3-strike stop.
                    val pauseOutcome = error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_AUDIO
                    if (!pauseOutcome) {
                        if (error == lastTransientErrorCode) {
                            consecutiveTransientErrors++
                        } else {
                            lastTransientErrorCode = error
                            consecutiveTransientErrors = 1
                        }
                        if (consecutiveTransientErrors >= MAX_CONSECUTIVE_ERRORS) {
                            showToast(mapSpeechError(error))
                            if (accumulatedSegments.isNotEmpty() || lastPartial.isNotBlank()) {
                                // Keep the sentence already recognized.
                                finalizeAfterSilenceGrace()
                            } else {
                                collapseAndCancel(showToastMessage = null)
                            }
                            return
                        }
                    }
                    // v0.5.6: any transient error (silence timeout, no
                    // match, busy, client, network...) BEFORE the current
                    // deadline only restarts listening. The old restart
                    // caps (20 empty / 40 total) could be exhausted well
                    // before the advertised 30s window, cutting speech
                    // off early; the deadline + 120s session cap are the
                    // bounds now, with a restart delay against busy loops.
                    val now = System.currentTimeMillis()
                    if (graceDeadlineMs <= 0L) armInitialListenWindow()
                    if (now < effectiveDeadlineMs() &&
                        now - sessionStartedAtMs < SESSION_CAP_MS
                    ) {
                        emptyContinuationRestarts++
                        refreshListeningTitle()
                        val delay = when (error) {
                            SpeechRecognizer.ERROR_AUDIO -> 900L
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 700L
                            else -> RESTART_DELAY_MS
                        }
                        mainHandler.postDelayed({
                            if (currentState == OverlayState.LISTENING && !isCollapsing &&
                                System.currentTimeMillis() < effectiveDeadlineMs()
                            ) {
                                startListeningInternal()
                            }
                        }, delay)
                        return
                    }
                    // Deadline really passed: keep any text, else close.
                    if (accumulatedSegments.isNotEmpty() || lastPartial.isNotBlank()) {
                        finalizeAfterSilenceGrace()
                    } else if (initialListenArmed) {
                        collapseAndCancel(showToastMessage = noSpeechCloseMessage())
                    } else {
                        finalizeAfterSilenceGrace()
                    }
                }

                override fun onResults(results: Bundle?) { mainHandler.post { onResultsMain(results) } }
                private fun onResultsMain(results: Bundle?) {
                    if (stale()) return
                    recognizerActive = false
                    if (currentState != OverlayState.LISTENING) return
                    // v0.5.10: a result arrived -> the recognizer is working;
                    // reset the consecutive-failure counter.
                    consecutiveTransientErrors = 0
                    lastTransientErrorCode = -1
                    armInactivityWatchdog()
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val segment = matches?.firstOrNull()?.trim().orEmpty()
                    if (segment.isBlank()) {
                        // v0.5.6: empty endpoint is just a pause. Restart
                        // until the deadline instead of closing at once.
                        if (System.currentTimeMillis() < effectiveDeadlineMs() &&
                            System.currentTimeMillis() - sessionStartedAtMs < SESSION_CAP_MS
                        ) {
                            refreshListeningTitle()
                            mainHandler.postDelayed({
                                if (currentState == OverlayState.LISTENING && !isCollapsing &&
                                    System.currentTimeMillis() < effectiveDeadlineMs()
                                ) {
                                    startListeningInternal()
                                }
                            }, RESTART_DELAY_MS)
                        } else {
                            finalizeAfterSilenceGrace()
                        }
                        return
                    }
                    // Experimental voice send command: "뮤즈에게 전송" at the end of
                    // a segment sends the accumulated dictation to that app
                    // without an icon tap. Checked before merging so the
                    // command itself never lands in the sent text.
                    if (handleVoiceSendCommand(segment)) return
                    mergeSegment(segment)
                    emptyContinuationRestarts = 0
                    lastPartial = ""
                    speechStarted = true
                    lastVoiceActivityMs = System.currentTimeMillis()
                    // v5 silence grace: do NOT finalize right away. Keep the
                    // fan open, restart listening for a continuation segment,
                    // and only finalize after SILENCE_GRACE_MS of no new speech.
                    if (!continuationEnabled()) {
                        pendingTranscript = accumulatedSegments.joinToString(" ")
                        finalizeAfterSilenceGrace()
                        return
                    }
                    inContinuation = true
                    val joined = accumulatedSegments.joinToString(" ")
                    pendingTranscript = joined
                    fanTranscriptText?.text = "\u201C$joined\u201D"
                    fanTargetHintText?.text =
                        if (prefs().getBoolean(VoiceOverlayPrefs.KEY_VOICE_SEND_COMMAND_ENABLED, true)) {
                            "다 말했으면 \"뮤즈에게 전송\"이라고 말하거나 '완료'를 누르세요. 더 말하려면 그냥 이어서 말씀하세요."
                        } else {
                            "다 말했으면 '완료', 더 말하려면 그냥 이어서 말씀하세요. '이어 말하기'를 누르면 대기 시간이 늘어납니다."
                        }
                    armSilenceGrace()
                    armInactivityWatchdog()
                    // Restart recognizer shortly to catch a continuation.
                    mainHandler.postDelayed({
                        if (currentState == OverlayState.LISTENING && inContinuation && !isCollapsing) {
                            startListeningInternal()
                        }
                    }, RESTART_DELAY_MS)
                }

                override fun onPartialResults(partialResults: Bundle?) { mainHandler.post { onPartialResultsMain(partialResults) } }
                private fun onPartialResultsMain(partialResults: Bundle?) {
                    if (stale()) return
                    if (currentState != OverlayState.LISTENING) return
                    armInactivityWatchdog()
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotBlank() && currentState == OverlayState.LISTENING) {
                        // v0.5.10: real speech/partial arrived -> reset the
                        // consecutive-failure counter.
                        consecutiveTransientErrors = 0
                        lastTransientErrorCode = -1
                        lastVoiceActivityMs = System.currentTimeMillis()
                        if (partial != lastPartial) {
                            lastPartial = partial
                            emptyContinuationRestarts = 0
                            // Changed partial = still speaking: full
                            // silence window from now, countdown stays.
                            noteSpeechActivity()
                        } else {
                            refreshListeningTitle()
                        }
                        val prefix = accumulatedSegments.joinToString(" ")
                        fanTranscriptText?.text =
                            if (prefix.isBlank()) partial else "$prefix $partial"
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            }
        } catch (_: Exception) {
            speechRecognizer = null
        }
    }

    private fun onFloatingButtonTapped() {
        if (currentState != OverlayState.IDLE) {
            collapseAndCancel(showToastMessage = "음성 입력을 취소했습니다.")
            return
        }
        if (!hasAudioPermission()) {
            showToast("마이크(RECORD_AUDIO) 권한이 필요합니다.")
            return
        }

        val selectedApps = TargetAppRepository.loadSelectedApps(this)
        if (selectedApps.isEmpty()) {
            showToast("설정 화면에서 보낼 AI 앱을 1개 이상 추가해 주세요.")
            return
        }

        // Free the mic for SpeechRecognizer; wake listening resumes
        // when the session collapses back to IDLE.
        // poc5: if the wake listener held the mic, give the audio HAL a
        // beat to hand it over before starting the recognizer.
        val wakeHeldMic = stopWakeSegmenter()
        selectedTargetApp = null
        pendingTranscript = null
        accumulatedSegments.clear()
        lastPartial = ""
        inContinuation = false
        speechStarted = false
        lastSpeechActivityMs = 0L
        lastVoiceActivityMs = 0L
        lastRmsActivityMs = 0L
        consecutiveTransientErrors = 0
        lastTransientErrorCode = -1
        emptyContinuationRestarts = 0
        totalRestartsThisSession = 0
        recognizerActive = false
        sessionStartedAtMs = System.currentTimeMillis()
        disarmSilenceGrace()
        currentState = OverlayState.LISTENING
        // v0.5.7: build the fan/title FIRST, then arm the countdown, so
        // the title never sits at the hardcoded numberless text.
        showExpandedFan(selectedApps)
        // v0.5.5: 30s to start speaking (was: 5s continuation grace armed
        // at tap time, which finalized/closed before speech began).
        armInitialListenWindow()
        if (wakeHeldMic) {
            mainHandler.postDelayed({
                if (currentState == OverlayState.LISTENING && !isCollapsing) {
                    startListeningInternal()
                }
            }, MIC_HANDOFF_DELAY_MS)
        } else {
            startListening()
        }
    }

    private fun showExpandedFan(apps: List<TargetApp>) {
        removeFanOverlay()

        val params = fabParams ?: return
        val (screenW, screenH) = getScreenSizePx()
        val fabSizePx = dp(FAB_SIZE_DP)
        val iconCirclePx = dp(FAN_ICON_DP)
        // v0.5.9: the name label sits BESIDE the icon (toward screen
        // center), not under it. With 7 items the arc centers are only
        // ~57dp apart, so a label under a 46dp icon was covered by the
        // next icon (Gemini/Antigravity names unreadable). Item width
        // covers icon + gap + longest label; height is just the icon.
        val itemWidthPx = dp(160)
        val itemHeightPx = dp(56)
        val radiusPx = dp(if (apps.size >= 7) 140 else 126).toFloat()

        val rawAnchorX = (params.x + fabSizePx / 2f)
            .coerceIn(dp(40).toFloat(), (screenW - dp(40)).coerceAtLeast(dp(40)).toFloat())
        val rawAnchorY = (params.y + fabSizePx / 2f)
            .coerceIn(dp(40).toFloat(), (screenH - dp(40)).coerceAtLeast(dp(40)).toFloat())
        val edgeSide = FanLayoutCalculator.determineEdgeSide(rawAnchorX, screenW.toFloat())
        // Measure the actual status card so fan icons never slide under it
        // (card height varies with font scale / transcript / locale).
        val statusCard = buildStatusCard()
        val cardWidthPx = (screenW - dp(32)).coerceAtLeast(dp(200))
        statusCard.measure(
            View.MeasureSpec.makeMeasureSpec(cardWidthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val topSafePx = dp(44) + statusCard.measuredHeight + dp(12)
        val anchorY = FanLayoutCalculator.clampAnchorY(
            anchorCenterY = rawAnchorY,
            screenHeight = screenH.toFloat(),
            radiusPx = radiusPx,
            itemHalfSizePx = itemHeightPx / 2f,
            topSafePx = topSafePx.toFloat(),
            bottomSafePx = dp(72).toFloat()
        )
        val fanPoints = FanLayoutCalculator.calculateFanPoints(
            count = apps.size,
            radiusPx = radiusPx,
            edgeSide = edgeSide
        )

        // Cache: querying all launcher apps + labels on the main thread on
        // every open janked the first frames (tap looked dead).
        val installedApps = cachedInstalledApps
            ?: TargetAppRepository.queryInstalledLauncherApps(packageManager)
                .also { cachedInstalledApps = it }
        fanIconBadges.clear()
        fanAppLookup.clear()

        // Fan window = bounding box of cancel anchor + items only.
        // The arc point is the ICON center; the item box extends from
        // the icon toward screen center to hold the side label.
        val iconLeftInItemPx = if (edgeSide == EdgeSide.RIGHT) {
            itemWidthPx - iconCirclePx
        } else {
            0
        }
        val itemPositions = apps.mapIndexed { index, _ ->
            val point = fanPoints[index]
            val iconCenterX = rawAnchorX + point.offsetX
            val leftPx = (iconCenterX - iconLeftInItemPx - iconCirclePx / 2f).roundToInt()
                .coerceIn(dp(6), (screenW - itemWidthPx - dp(6)).coerceAtLeast(dp(6)))
            val topPx = (anchorY + point.offsetY - itemHeightPx / 2f).roundToInt()
                .coerceIn(topSafePx, (screenH - itemHeightPx - dp(12)).coerceAtLeast(topSafePx))
            leftPx to topPx
        }
        val anchorLeft = (rawAnchorX - fabSizePx / 2f).roundToInt()
            .coerceIn(dp(8), (screenW - fabSizePx - dp(8)).coerceAtLeast(dp(8)))
        val anchorTop = (anchorY - fabSizePx / 2f).roundToInt()
        val fanLeft = minOf(anchorLeft, itemPositions.minOfOrNull { it.first } ?: anchorLeft)
        val fanTop = minOf(anchorTop, itemPositions.minOfOrNull { it.second } ?: anchorTop)
        val fanRight = maxOf(anchorLeft + fabSizePx,
            itemPositions.maxOfOrNull { it.first + itemWidthPx } ?: (anchorLeft + fabSizePx))
        val fanBottom = maxOf(anchorTop + fabSizePx,
            itemPositions.maxOfOrNull { it.second + itemHeightPx } ?: (anchorTop + fabSizePx))

        val root = FrameLayout(this)

        // Mirrored anchor button (tap again to collapse & cancel recognition)
        val closeAnchorBtn = TextView(this).apply {
            text = "취소"
            contentDescription = "부채꼴 접기 및 음성 인식 취소"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            elevation = dp(8).toFloat()
            isFocusable = false
            background = circleDrawable(COLOR_LISTENING, strokeColorHex = "#FFFFFF", strokeDp = 3)
            setOnClickListener {
                collapseAndCancel(showToastMessage = "음성 입력을 취소했습니다.")
            }
        }
        root.addView(closeAnchorBtn, FrameLayout.LayoutParams(fabSizePx, fabSizePx).apply {
            leftMargin = anchorLeft - fanLeft
            topMargin = anchorTop - fanTop
        })

        // Fan-out AI app icon items. Icons go in first; name labels are
        // added afterwards as direct children of root so a label always
        // draws ABOVE every neighboring icon (v0.5.9: labels inside the
        // item were covered by the next item added after them).
        val pendingLabels = mutableListOf<Triple<TextView, Int, Int>>()
        apps.forEachIndexed { index, app ->
            val resolved = TargetAppRepository.resolveEffectiveTarget(
                packageManager,
                app,
                installedApps
            )
            fanAppLookup[app.id] = app
            val itemView = buildFanAppItem(resolved, iconCirclePx, iconLeftInItemPx, itemHeightPx)
            val (leftPx, topPx) = itemPositions[index]
            root.addView(itemView, FrameLayout.LayoutParams(itemWidthPx, itemHeightPx).apply {
                leftMargin = leftPx - fanLeft
                topMargin = topPx - fanTop
            })

            val labelView = buildFanLabel(resolved)
            labelView.setOnClickListener { onTargetAppTapped(app) }
            labelView.measure(
                View.MeasureSpec.makeMeasureSpec(dp(110), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val labelWidthPx = labelView.measuredWidth
            val labelHeightPx = labelView.measuredHeight
            val iconLeftPx = leftPx + iconLeftInItemPx
            val labelLeftPx = if (edgeSide == EdgeSide.RIGHT) {
                iconLeftPx - dp(4) - labelWidthPx
            } else {
                iconLeftPx + iconCirclePx + dp(4)
            }.coerceIn(dp(6), (screenW - labelWidthPx - dp(6)).coerceAtLeast(dp(6)))
            // Nudge the end labels outward so they clear the next icon.
            val labelNudgePx = when {
                apps.size < 5 -> 0
                index == 0 -> -dp(8)
                index == apps.lastIndex -> dp(8)
                else -> 0
            }
            val labelTopPx = topPx + (itemHeightPx - labelHeightPx) / 2 + labelNudgePx
            pendingLabels.add(Triple(labelView, labelLeftPx, labelTopPx))
        }
        for ((labelView, labelLeftPx, labelTopPx) in pendingLabels) {
            root.addView(
                labelView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = labelLeftPx - fanLeft
                    topMargin = labelTopPx - fanTop
                }
            )
        }
        // Keep the cancel anchor tappable above any label.
        closeAnchorBtn.bringToFront()

        val notTouchModal = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL

        // Window 1: status card only (완료/닫기 live here).
        val cardParams = WindowManager.LayoutParams(
            cardWidthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            notTouchModal,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(44)
        }
        if (!safeAddView(statusCard, cardParams)) {
            collapseAndCancel(showToastMessage = null)
            return
        }
        fanCardWindow = statusCard

        // Window 2: fan bounding box only; everything outside both windows
        // remains touchable in the app underneath.
        val overlayParams = WindowManager.LayoutParams(
            (fanRight - fanLeft).coerceAtLeast(fabSizePx),
            (fanBottom - fanTop).coerceAtLeast(fabSizePx),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            notTouchModal,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = fanLeft
            y = fanTop
        }
        if (!safeAddView(root, overlayParams)) {
            // Status card is already up; collapse removes it and restores
            // the 말로 button instead of leaving a half-open fan.
            collapseAndCancel(showToastMessage = null)
            return
        }
        fanOverlayRoot = root

        fabButton?.visibility = View.GONE
    }

    private fun buildStatusCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                // v0.5.8: card stays near-opaque even if the button
                // transparency is low; translucent card + light text was
                // unreadable over bright apps (low-vision complaint).
                setColor(Color.argb(246, 0x0B, 0x0D, 0x10))
                setStroke(dp(2), Color.parseColor("#FDE047"))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = TextView(this).apply {
            text = "듣고 있어요"
            setTextColor(Color.parseColor("#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
        }
        fanStatusTitle = titleView
        headerRow.addView(titleView)

        val cancelBtn = Button(this).apply {
            text = "닫기"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(44)
            minimumHeight = dp(44)
            isFocusable = false
            isFocusableInTouchMode = false
            elevation = dp(4).toFloat()
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#475569"))
                setStroke(dp(1), Color.WHITE)
            }
            setOnClickListener {
                collapseAndCancel(showToastMessage = null)
            }
        }
        val doneBtn = Button(this).apply {
            text = "완료"
            isAllCaps = false
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            minWidth = dp(52)
            minimumWidth = dp(52)
            minHeight = dp(44)
            minimumHeight = dp(44)
            isFocusable = false
            isFocusableInTouchMode = false
            elevation = dp(4).toFloat()
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#FDE047"))
                setStroke(dp(1), Color.BLACK)
            }
            setOnClickListener {
                // Escape hatch: 완료 must always do something visible.
                // Use the latest partial if no final segment arrived yet;
                // with nothing at all, close instead of trapping the user
                // behind the full-screen overlay with only a toast.
                if (accumulatedSegments.isEmpty() && lastPartial.isNotBlank()) {
                    mergeSegment(lastPartial)
                }
                if (accumulatedSegments.isNotEmpty() || !pendingTranscript.isNullOrBlank()) {
                    finalizeAfterSilenceGrace()
                } else {
                    collapseAndCancel(showToastMessage = "인식된 문장이 없어 닫았어요.")
                }
            }
        }
        headerRow.addView(doneBtn)
        headerRow.addView(cancelBtn)
        card.addView(headerRow)

        val transcriptView = TextView(this).apply {
            text = "한국어로 말씀해 주세요 (ko-KR)..."
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(6), 0, dp(4))
        }
        fanTranscriptText = transcriptView
        card.addView(transcriptView)

        val hintView = TextView(this).apply {
            text = "말한 뒤 AI 아이콘을 누르면 완료 없이 바로 보내요."
            setTextColor(Color.parseColor("#67E8F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        }
        fanTargetHintText = hintView
        card.addView(hintView)

        val continueBtn = Button(this).apply {
            text = "이어 말하기"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(48)
            minimumHeight = dp(44)
            isFocusable = false
            isFocusableInTouchMode = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#0F766E"))
                setStroke(dp(1), Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { rightMargin = dp(6) }
            setOnClickListener { extendContinuation() }
        }
        // poc6: manual recognizer restart when it goes deaf mid-session.
        val restartBtn = Button(this).apply {
            text = "음성인식 다시 켜기"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(48)
            minimumHeight = dp(44)
            isFocusable = false
            isFocusableInTouchMode = false
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#B45309"))
                setStroke(dp(1), Color.WHITE)
            }
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            setOnClickListener { restartRecognition() }
        }
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        actionRow.addView(continueBtn)
        actionRow.addView(restartBtn)
        card.addView(actionRow)


        card.addView(TextView(this).apply {
            text = MainActivity.PRINCIPLE_NOTICE
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(4), 0, 0)
        })

        return card
    }

    private fun buildFanAppItem(
        resolved: ResolvedTargetApp,
        iconCirclePx: Int,
        iconLeftInItemPx: Int,
        itemHeightPx: Int
    ): FrameLayout {
        val app = resolved.app
        // v0.5.10: the item box is 160dp wide (icon + side label gap) and
        // neighboring items overlap on the 7-icon arc, so the box itself
        // must NOT be clickable: an empty-space tap used to land on a
        // neighbor's box and send to the wrong app at once. Only the 46dp
        // icon circle (iconHolder) and the name label (set in
        // showExpandedFan) are tap targets now.
        val item = FrameLayout(this)

        // Designated app icon first: installed app's real icon rendered via
        // AppIconRenderer — the SAME launcher scale + rounded mask as the
        // settings list and installed-app picker (v9; before: CENTER_CROP
        // raw drawable inside a white circle, so it looked different).
        // Initials are only a fallback when the app is unresolved/uninstalled.
        val appIconBitmap = AppIconRenderer.loadIconBitmapOrNull(
            packageManager,
            resolved.resolvedPackageName,
            iconCirclePx
        )
        val iconHolder = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(iconCirclePx, iconCirclePx).apply {
                leftMargin = iconLeftInItemPx
                topMargin = (itemHeightPx - iconCirclePx) / 2
            }
            elevation = dp(4).toFloat()
            background = iconFrameDrawable(
                fillColorHex = if (appIconBitmap != null) "#00000000" else app.accentColorHex,
                strokeColorHex = if (resolved.isInstalled) "#FFFFFF" else "#FBBF24",
                strokeDp = 2,
                sizePx = iconCirclePx
            )
            if (appIconBitmap == null) setPadding(dp(4), dp(4), dp(4), dp(4))
            setOnClickListener { onTargetAppTapped(app) }
            contentDescription = app.displayName
        }

        if (appIconBitmap != null) {
            iconHolder.addView(ImageView(this).apply {
                setImageBitmap(appIconBitmap)
                scaleType = ImageView.ScaleType.FIT_XY
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                contentDescription = app.displayName
            })
        } else {
            iconHolder.addView(TextView(this).apply {
                text = app.initials
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setTypeface(typeface, Typeface.BOLD)
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
                contentDescription = app.displayName
            })
        }
        fanIconBadges[app.id] = iconHolder
        item.addView(iconHolder)

        return item
    }

    /**
     * Name pill drawn beside the icon on the top layer (see
     * showExpandedFan). Black pill + yellow bold text + white stroke
     * (v0.5.8 visibility), max width leaves room for "Antigravity".
     */
    private fun buildFanLabel(resolved: ResolvedTargetApp): TextView {
        val app = resolved.app
        return TextView(this).apply {
            text = if (resolved.isInstalled) app.displayName else "${app.displayName}*"
            setTextColor(Color.parseColor("#FDE047"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            maxWidth = dp(110)
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            elevation = dp(10).toFloat()
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(Color.parseColor("#F2000000"))
                setStroke(dp(1), Color.WHITE)
            }
        }
    }

    private fun onTargetAppTapped(app: TargetApp) {
        selectedTargetApp = app
        updateFanSelectionHighlight(app.id)

        val readyTranscript = pendingTranscript
        if (currentState == OverlayState.AWAITING_TARGET && !readyTranscript.isNullOrBlank()) {
            finalizeAndLaunch(readyTranscript, app)
            return
        }
        // v0.5.8: AI icon tap outranks the 완료 button. While listening,
        // tapping an icon finalizes immediately with whatever has been
        // recognized so far (final segments + latest partial) and sends
        // it to that app; the user no longer has to tap 완료 first and
        // then the icon. Only with nothing recognized yet does the tap
        // stay a pre-selection (sending empty text would lose the turn).
        if (currentState == OverlayState.LISTENING) {
            if (lastPartial.isNotBlank()) {
                mergeSegment(lastPartial)
                lastPartial = ""
            }
            if (accumulatedSegments.isNotEmpty()) {
                finalizeAfterSilenceGrace()
                return
            }
        }
        fanTargetHintText?.text = "선택된 앱: ${app.displayName} (말한 뒤 아이콘을 다시 누르면 바로 보내요)"
    }

    private fun updateFanSelectionHighlight(selectedId: String) {
        for ((appId, badgeView) in fanIconBadges) {
            val app = fanAppLookup[appId] ?: continue
            val isSelected = appId == selectedId
            val isFallback = (badgeView as? FrameLayout)?.getChildAt(0) is TextView
            badgeView.background = iconFrameDrawable(
                fillColorHex = if (isFallback) app.accentColorHex else "#00000000",
                strokeColorHex = if (isSelected) "#2DD4BF" else "#FFFFFF",
                strokeDp = if (isSelected) 3 else 2,
                sizePx = dp(FAN_ICON_DP)
            )
            badgeView.scaleX = if (isSelected) 1.1f else 1.0f
            badgeView.scaleY = if (isSelected) 1.1f else 1.0f
        }
    }

    private fun startListening() = startListeningInternal()

    private fun startListeningInternal() {
        if (currentState != OverlayState.LISTENING || isCollapsing) return
        if (recognizerActive) return // double-start -> BUSY error loops
        if (System.currentTimeMillis() - sessionStartedAtMs > SESSION_CAP_MS) {
            listeningWatchdog.run()
            return
        }
        if (++totalRestartsThisSession > MAX_TOTAL_RESTARTS) {
            listeningWatchdog.run()
            return
        }
        initSpeechRecognizer()

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // v5: ask recognizer to tolerate longer pauses before ending.
            // (Honored by some engines, ignored by others — the segment
            // accumulation + silence grace above is the real safeguard.)
            val graceMs = if (continuationEnabled()) maxOf(continuationGraceMs(), 8_000L) else 8_000L
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, graceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, graceMs)
            // v0.5.1: do NOT force a 60s minimum session; some engines then
            // never endpoint and deliver no results/error, hanging the overlay.
        }

        // Main thread only (API requirement). The fan windows are small
        // and NOT_TOUCH_MODAL, so even if the engine stalls, touches
        // outside them reach the app underneath and the watchdog closes
        // the session; 완료/닫기/취소 stay reachable.
        recognizerActive = true
        armInactivityWatchdog()
        val recognizer = speechRecognizer
        if (recognizer == null) {
            recognizerActive = false
            collapseAndCancel(showToastMessage = "음성 인식기를 초기화할 수 없습니다.")
            return
        }
        try {
            recognizer.startListening(intent)
        } catch (_: Exception) {
            recognizerActive = false
            if (currentState != OverlayState.LISTENING) return
            if (accumulatedSegments.isNotEmpty()) {
                finalizeAfterSilenceGrace()
            } else {
                collapseAndCancel(showToastMessage = "음성 인식을 시작할 수 없습니다. 다시 눌러 주세요.")
            }
        }
    }

    /** "이어 말하기" button: reset the grace countdown and reopen listening. */
    private fun extendContinuation() {
        if (currentState == OverlayState.IDLE || isCollapsing) return
        if (currentState == OverlayState.AWAITING_TARGET) {
            currentState = OverlayState.LISTENING
        }
        emptyContinuationRestarts = 0
        consecutiveTransientErrors = 0
        lastTransientErrorCode = -1
        if (accumulatedSegments.isEmpty() && lastPartial.isBlank()) {
            inContinuation = false
            armInitialListenWindow()
        } else {
            inContinuation = true
            armSilenceGrace()
        }
        armInactivityWatchdog()
        refreshListeningTitle()
        fanTargetHintText?.text = "이어서 말씀하세요. 다 말했으면 '완료'를 누르세요."
        // v0.5.1: do not stopListening() here; that fired async results/error
        // callbacks that raced the restart and could loop. Only start a new
        // session if the recognizer is actually idle.
        if (!recognizerActive) {
            mainHandler.postDelayed({
                if (currentState == OverlayState.LISTENING && !isCollapsing) startListeningInternal()
            }, RESTART_DELAY_MS)
        }
    }

    /**
     * poc6: "음성인식 다시 켜기" in the fan. When recognition goes deaf
     * mid-session (mic handoff race, engine stall), rebuild the
     * recognizer in place instead of closing the fan and losing the
     * sentence. Accumulated text is kept; stale callbacks from the old
     * recognizer are ignored via activeRecognizerToken.
     */
    private fun restartRecognition() {
        if (currentState == OverlayState.IDLE || isCollapsing) return
        if (currentState == OverlayState.AWAITING_TARGET) {
            currentState = OverlayState.LISTENING
        }
        // Keep any partial as a segment so nothing heard is lost.
        if (lastPartial.isNotBlank()) {
            mergeSegment(lastPartial)
            lastPartial = ""
        }
        val old = speechRecognizer
        speechRecognizer = null
        activeRecognizerToken = null
        recognizerActive = false
        recognizerGeneration++
        try { old?.cancel() } catch (_: Exception) { }
        try { old?.destroy() } catch (_: Exception) { }
        consecutiveTransientErrors = 0
        lastTransientErrorCode = -1
        emptyContinuationRestarts = 0
        sessionStartedAtMs = System.currentTimeMillis()
        if (accumulatedSegments.isEmpty()) {
            inContinuation = false
            speechStarted = false
            armInitialListenWindow()
        } else {
            inContinuation = true
            pendingTranscript = accumulatedSegments.joinToString(" ")
            armSilenceGrace()
        }
        armInactivityWatchdog()
        refreshListeningTitle()
        fanTargetHintText?.text = "음성인식을 다시 켰어요. 이어서 말씀하세요."
        showToast("음성인식을 다시 켰어요.")
        mainHandler.postDelayed({
            if (currentState == OverlayState.LISTENING && !isCollapsing) {
                startListeningInternal()
            }
        }, MIC_HANDOFF_DELAY_MS)
    }

    /**
     * Experimental voice send command. If [segment] ends with "<앱>에게 전송"
     * (or is a bare "전송해줘"), send the accumulated dictation to that
     * app via the same copy + ACTION_SEND path as an icon tap and return
     * true. The in-app send button is still pressed by the user; this
     * only replaces the 완료/icon taps. Returns false for normal dictation.
     */
    private fun voiceCommandCandidates(apps: List<TargetApp>): List<VoiceCommandCandidate> =
        apps.map { app ->
            VoiceCommandCandidate(
                app.id,
                VoiceCommandParser.aliasesFor(app.id, app.displayName, app.packageName)
            )
        }

    /**
     * poc4: strip a trailing "뮤즈에게 보내줘" command from text that is
     * about to be copied/sent, whichever path produced it (partial merged
     * by 완료/icon tap, command split across segments, clipboard preserve).
     */
    private fun stripVoiceSendCommand(text: String): String {
        if (!prefs().getBoolean(VoiceOverlayPrefs.KEY_VOICE_SEND_COMMAND_ENABLED, true)) {
            return text.trim()
        }
        val apps = TargetAppRepository.loadSelectedApps(this)
        if (apps.isEmpty()) return text.trim()
        return VoiceCommandParser.stripTrailingCommand(text, voiceCommandCandidates(apps))
    }

    private fun handleVoiceSendCommand(segment: String): Boolean {
        if (!prefs().getBoolean(VoiceOverlayPrefs.KEY_VOICE_SEND_COMMAND_ENABLED, true)) {
            return false
        }
        val apps = TargetAppRepository.loadSelectedApps(this)
        if (apps.isEmpty()) return false
        val candidates = voiceCommandCandidates(apps)
        val command = VoiceCommandParser.parse(segment, candidates) ?: return false

        if (command.contentBefore.isNotBlank()) mergeSegment(command.contentBefore)
        lastPartial = ""
        speechStarted = true
        lastVoiceActivityMs = System.currentTimeMillis()
        // poc4: a command split across segments can leave "뮤즈에게" (or
        // even the whole command) at the end of the accumulated text.
        val joined = VoiceCommandParser.stripTrailingAppAddress(
            stripVoiceSendCommand(accumulatedSegments.joinToString(" ").trim()),
            candidates
        )
        val target = command.targetAppId?.let { id -> apps.firstOrNull { it.id == id } }
            ?: selectedTargetApp
            ?: apps.firstOrNull()

        if (joined.isBlank() || target == null) {
            // Command heard but nothing to send yet: stay listening.
            fanTargetHintText?.text =
                "보낼 문장이 없어요. 먼저 내용을 말씀한 뒤 \"뮤즈에게 전송\"이라고 해 주세요."
            showToast("보낼 문장이 없어요. 내용을 먼저 말씀해 주세요.")
            inContinuation = true
            armSilenceGrace()
            armInactivityWatchdog()
            mainHandler.postDelayed({
                if (currentState == OverlayState.LISTENING && !isCollapsing) {
                    startListeningInternal()
                }
            }, RESTART_DELAY_MS)
            return true
        }

        disarmSilenceGrace()
        recognizerGeneration++
        try { speechRecognizer?.stopListening() } catch (_: Exception) { }
        showToast("'${target.displayName}에게 전송' 음성 명령으로 보낼게요.")
        finalizeAndLaunch(joined, target)
        return true
    }

    /** Silence grace expired (or user tapped 완료): finalize accumulated text. */
    private fun finalizeAfterSilenceGrace() {
        if (currentState == OverlayState.IDLE || isCollapsing) return
        if (accumulatedSegments.isEmpty() && lastPartial.isNotBlank()) {
            mergeSegment(lastPartial)
            lastPartial = ""
        }
        val joined = accumulatedSegments.joinToString(" ").trim()
            .ifBlank { pendingTranscript?.trim().orEmpty() }
        // poc4: the command can reach here inside the transcript (partial
        // merged by 완료/icon tap, or split across segments). Treat a
        // trailing "뮤즈에게 보내줘" as the command it is: send only the
        // dictation before it, to that app, never the command itself.
        if (joined.isNotBlank() &&
            prefs().getBoolean(VoiceOverlayPrefs.KEY_VOICE_SEND_COMMAND_ENABLED, true)
        ) {
            val apps = TargetAppRepository.loadSelectedApps(this)
            val candidates = voiceCommandCandidates(apps)
            val command = VoiceCommandParser.parse(joined, candidates)
            if (command != null) {
                val content = VoiceCommandParser.stripTrailingCommand(joined, candidates)
                val target = command.targetAppId?.let { id -> apps.firstOrNull { it.id == id } }
                    ?: selectedTargetApp
                    ?: apps.firstOrNull()
                if (content.isBlank() || target == null) {
                    collapseAndCancel(
                        showToastMessage = "보낼 문장이 없어요. 내용을 먼저 말씀해 주세요."
                    )
                    return
                }
                finalizeAndLaunch(content, target)
                return
            }
        }
        if (joined.isBlank()) {
            // Speech/noise began but no words arrived: go back to a
            // fresh 30s first-words window (countdown visible) rather
            // than closing; the 120s session cap still bounds this.
            if (currentState == OverlayState.LISTENING &&
                System.currentTimeMillis() - sessionStartedAtMs < SESSION_CAP_MS
            ) {
                speechStarted = false
                inContinuation = false
                armInitialListenWindow()
                if (!recognizerActive) {
                    mainHandler.postDelayed({
                        if (currentState == OverlayState.LISTENING && !isCollapsing) {
                            startListeningInternal()
                        }
                    }, RESTART_DELAY_MS)
                }
                return
            }
            disarmSilenceGrace()
            // v0.5.10: this blank path is only reached when the 120s session
            // cap has passed (the 30s window is re-armed above otherwise).
            collapseAndCancel(showToastMessage = SESSION_CAP_TOAST)
            return
        }
        disarmSilenceGrace()
        pendingTranscript = joined
        inContinuation = false
        recognizerActive = false
        // Stop recognizer quietly; state moves on below.
        recognizerGeneration++
        try { speechRecognizer?.stopListening() } catch (_: Exception) { }
        val chosen = selectedTargetApp
        if (chosen != null) {
            finalizeAndLaunch(joined, chosen)
        } else {
            currentState = OverlayState.AWAITING_TARGET
            mainHandler.removeCallbacks(listeningWatchdog)
            mainHandler.postDelayed(listeningWatchdog, AWAITING_TIMEOUT_MS)
            fanStatusTitle?.text = "보낼 AI 앱을 선택하세요"
            fanTranscriptText?.text = "\u201C$joined\u201D"
            fanTargetHintText?.text = "AI 아이콘을 누르면 복사 후 바로 실행합니다."
        }
    }

    /**
     * Finalizes the voice utterance for [targetApp]:
     * 1) Copies the recognized text to the system clipboard
     * 2) Opens target app via ACTION_SEND (text/plain) if resolvable, else getLaunchIntentForPackage
     * 4) NEVER auto-clicks or auto-sends; reminds the user to press send manually.
     */
    private fun finalizeAndLaunch(transcript: String, targetApp: TargetApp) {
        mainHandler.removeCallbacks(listeningWatchdog)
        disarmSilenceGrace()
        accumulatedSegments.clear()
        lastPartial = ""
        inContinuation = false
        removeFanOverlay()
        currentState = OverlayState.IDLE
        selectedTargetApp = null
        pendingTranscript = null
        wakeOpenedSession = false
        wakeEmptyStreak = 0
        wakeCooldownUntilMs = System.currentTimeMillis() + WAKE_REFRACTORY_MS
        wakeSuppressUntilMs = wakeCooldownUntilMs
        syncWakeWordListener(delayMs = WAKE_REFRACTORY_MS)

        // Android 10+ blocks clipboard reads from a non-focused overlay,
        // so the old "include clipboard" option was removed (v0.5): only
        // the recognized transcript is copied.
        // poc4: last line of defence — a trailing voice command must
        // never be copied or sent as part of the dictation.
        val finalText = stripVoiceSendCommand(transcript)

        val resolved = TargetAppRepository.resolveEffectiveTarget(packageManager, targetApp)
        val isSamsungNotes = targetApp.id == "samsung_notes" ||
            resolved.resolvedPackageName == "com.samsung.android.app.notes"
        val appendMode = prefs().getBoolean(VoiceOverlayPrefs.KEY_APPEND_MODE, true)
        if (isSamsungNotes && appendMode) {
            deliverAppendToSamsungNotes(finalText, resolved)
            return
        }

        copyToClipboard(finalText)

        val targetPackage = resolved.resolvedPackageName
        if (targetPackage == null || !resolved.isInstalled) {
            showToast(
                "${targetApp.displayName} 앱이 미설치 또는 미연결 상태입니다. 클립보드에만 복사했어요."
            )
            return
        }

        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, finalText)
            setPackage(targetPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        val canHandleSend = try {
            sendIntent.resolveActivity(packageManager) != null
        } catch (_: Exception) {
            false
        }

        if (canHandleSend) {
            try {
                startActivity(sendIntent)
                showToast("복사하고 ${targetApp.displayName}을(를) 열었어요. 전송은 앱에서 직접 눌러주세요.")
                return
            } catch (_: ActivityNotFoundException) {
                // Fall through to launcher intent fallback.
            } catch (_: SecurityException) {
                // Fall through to launcher intent fallback.
            }
        }

        val launchIntent = packageManager.getLaunchIntentForPackage(targetPackage)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (launchIntent != null) {
            try {
                startActivity(launchIntent)
                showToast("복사했어요. ${targetApp.displayName}에서 붙여넣고 전송은 직접 눌러주세요.")
                return
            } catch (_: ActivityNotFoundException) {
                // Fall through to clipboard-only notice.
            } catch (_: SecurityException) {
                // Fall through to clipboard-only notice.
            }
        }

        showToast("${targetApp.displayName}을(를) 실행하지 못했습니다. 클립보드 복사는 유지됩니다.")
    }

    /**
     * Samsung Notes append delivery (v8).
     * ACTION_SEND to Samsung Notes always opens a NEW note, and Notes has no
     * public append-to-existing-note intent. So:
     * 1) If the device resolves the standard NoteIntents APPEND_NOTE action
     *    to Samsung Notes, use it (note app must confirm with the user).
     * 2) Otherwise accumulate into an internal buffer, copy ONLY the new
     *    segment (paste-at-cursor appends without duplicating earlier
     *    text), and reopen Notes via its launch intent so the existing
     *    note stays in front instead of a new-note editor.
     * The full accumulated text stays available in settings
     * ("누적 텍스트 전체 복사" / "누적 텍스트 비우기").
     */
    private fun deliverAppendToSamsungNotes(segment: String, resolved: ResolvedTargetApp) {
        val prevBuffer = prefs().getString(VoiceOverlayPrefs.KEY_APPEND_BUFFER, "").orEmpty()
        val newBuffer = when {
            prevBuffer.isBlank() -> segment
            prevBuffer.endsWith(segment) -> prevBuffer
            else -> prevBuffer + "\n" + segment
        }
        prefs().edit().putString(VoiceOverlayPrefs.KEY_APPEND_BUFFER, newBuffer).apply()

        val targetPackage = resolved.resolvedPackageName
        if (targetPackage == null || !resolved.isInstalled) {
            copyToClipboard(segment)
            showToast("삼성 노트 미설치/미연결이라 복사만 했어요. 누적 ${newBuffer.length}자는 설정에서 전체 복사할 수 있어요.")
            return
        }

        // 1) Standard append-note intent, only if Samsung Notes handles it.
        val appendIntent = Intent("com.google.android.gms.actions.APPEND_NOTE").apply {
            type = "text/plain"
            putExtra("com.google.android.gms.actions.extra.TEXT", segment)
            putExtra(Intent.EXTRA_TEXT, segment)
            setPackage(targetPackage)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val appendResolves = try {
            appendIntent.resolveActivity(packageManager) != null
        } catch (_: Exception) { false }
        if (appendResolves) {
            try {
                copyToClipboard(segment)
                startActivity(appendIntent)
                showToast("삼성 노트에 이어쓰기로 보냈어요. 누적 ${newBuffer.length}자.")
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }

        // 2) Clipboard segment + reopen existing Notes (no new note).
        copyToClipboard(segment)
        val launchIntent = packageManager.getLaunchIntentForPackage(targetPackage)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (launchIntent != null) {
            try {
                startActivity(launchIntent)
                showToast("새 문장만 복사했어요. 기존 노트에서 붙여넣으면 이어집니다. 누적 ${newBuffer.length}자.")
                return
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        showToast("복사했어요. 삼성 노트 기존 노트에 붙여넣으면 이어집니다. 누적 ${newBuffer.length}자.")
    }


    // ---- Experimental wake word ("하이 말로") -------------------------------------
    // Opt-in only (default off), IDLE only, auto-off after 1 hour.
    // Audio is compared on-device against enrolled MFCC templates and
    // never stored or sent. Detection opens the same fan+listening flow
    // as a button tap; sending still requires the user's own tap.

    private fun syncWakeWordListener(delayMs: Long = 0L) {
        if (delayMs > 0L) {
            mainHandler.postDelayed({ updateWakeWordListener() }, delayMs)
        } else {
            updateWakeWordListener()
        }
    }

    /** Returns true when a wake listener was actually holding the mic. */
    private fun stopWakeSegmenter(): Boolean {
        val segmenter = wakeSegmenter ?: return false
        wakeSegmenter = null
        val wasRunning = segmenter.isRunning
        segmenter.stop() // poc5: synchronous mic release (bounded join)
        return wasRunning
    }

    private fun updateWakeWordListener() {
        if (serviceDestroyed) return
        val enabled = prefs().getBoolean(VoiceOverlayPrefs.KEY_WAKEWORD_ENABLED, false)
        if (!enabled || wakePausedForEnroll || currentState != OverlayState.IDLE ||
            !hasAudioPermission()
        ) {
            stopWakeSegmenter()
            return
        }
        val enabledAt = prefs().getLong(VoiceOverlayPrefs.KEY_WAKEWORD_ENABLED_AT_MS, 0L)
        if (enabledAt > 0L && System.currentTimeMillis() - enabledAt > WAKEWORD_AUTO_OFF_MS) {
            prefs().edit()
                .putBoolean(VoiceOverlayPrefs.KEY_WAKEWORD_ENABLED, false)
                .apply()
            stopWakeSegmenter()
            refreshNotification()
            showToast("'하이 말로' 대기가 1시간 지나 자동으로 꺼졌어요.")
            return
        }
        wakeTemplates = WakeWordStore.load(this)
        if (wakeTemplates.size < 2) {
            stopWakeSegmenter()
            return
        }
        val suppressLeft = wakeSuppressUntilMs - System.currentTimeMillis()
        if (suppressLeft > 0L) {
            stopWakeSegmenter()
            mainHandler.postDelayed({ updateWakeWordListener() }, suppressLeft + 100L)
            return
        }
        // poc3: clamp legacy 1.80 pref; that threshold matched plain speech.
        val sensitivity = (prefs().getInt(
            VoiceOverlayPrefs.KEY_WAKEWORD_SENSITIVITY,
            VoiceOverlayPrefs.DEFAULT_WAKEWORD_SENSITIVITY_X100
        ) / 100f).coerceIn(1.05f, 1.60f)
        wakeThreshold = WakeWordEngine.calibrateThreshold(wakeTemplates, sensitivity)
        if (wakeSegmenter?.isRunning == true) return
        var segmenterRef: WakeWordSegmenter? = null
        val segmenter = WakeWordSegmenter(
            oneShot = false,
            onSegment = { pcm ->
                if (wakeSegmenter === segmenterRef) handleWakeSegment(pcm)
            },
            onError = {
                mainHandler.post {
                    if (wakeSegmenter !== segmenterRef) return@post
                    stopWakeSegmenter()
                    refreshNotification()
                    showToast("'하이 말로' 대기를 멈췄어요. 마이크가 다른 앱에 쓰이고 있을 수 있어요.")
                }
            }
        )
        segmenterRef = segmenter
        wakeSegmenter = segmenter
        if (!segmenter.start()) {
            wakeSegmenter = null
            showToast("'하이 말로' 대기를 시작할 수 없어요. 마이크 상태를 확인해 주세요.")
            return
        }
        refreshNotification()
        // Re-check the 1-hour auto-off even if nothing is ever said.
        mainHandler.postDelayed({ updateWakeWordListener() }, 60_000L)
    }

    /** Runs on the segmenter thread. */
    private fun handleWakeSegment(pcm: FloatArray) {
        if (System.currentTimeMillis() < wakeCooldownUntilMs) return
        val candidate = WakeWordEngine.extract(pcm) ?: return
        val templates = wakeTemplates
        if (templates.isEmpty()) return
        val distance = WakeWordEngine.bestDistance(candidate, templates)
        val threshold = wakeThreshold
        // Keep the last score visible in settings for tuning.
        prefs().edit()
            .putInt(
                VoiceOverlayPrefs.KEY_WAKEWORD_LAST_DISTANCE,
                (distance.coerceAtMost(99f) * 1000).toInt()
            )
            .putInt(
                VoiceOverlayPrefs.KEY_WAKEWORD_LAST_THRESHOLD,
                (threshold * 1000).toInt()
            )
            .apply()
        if (distance >= threshold) return
        // poc3: one lucky template is not enough; at least two enrolled
        // samples must agree, which kills most TV/room-speech matches.
        if (templates.size >= 2 &&
            WakeWordEngine.closeTemplateCount(candidate, templates, threshold * 1.15f) < 2
        ) return
        wakeCooldownUntilMs = System.currentTimeMillis() + WAKE_REFRACTORY_MS
        mainHandler.post {
            if (serviceDestroyed || currentState != OverlayState.IDLE) return@post
            val count = prefs().getInt(VoiceOverlayPrefs.KEY_WAKEWORD_DETECT_COUNT, 0)
            prefs().edit()
                .putInt(VoiceOverlayPrefs.KEY_WAKEWORD_DETECT_COUNT, count + 1)
                .apply()
            vibrateShort()
            wakeOpenedSession = true
            // poc5: do not stop here; onFloatingButtonTapped stops the
            // segmenter synchronously and delays recognizer start for
            // the mic handoff.
            refreshNotification()
            onFloatingButtonTapped()
        }
    }

    private fun vibrateShort() {
        try {
            val vibrator: Vibrator? =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                        ?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }
            vibrator?.vibrate(
                VibrationEffect.createOneShot(120L, VibrationEffect.DEFAULT_AMPLITUDE)
            )
        } catch (_: Exception) {
            // Vibration is only a cue; never block the flow on it.
        }
    }

    private fun copyToClipboard(text: String) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("말로 AI", text))
        } catch (_: Exception) {
            // Clipboard write errors are rare, avoid crashing the overlay service.
        }
    }

    /**
     * v0.5.11: collapse for reasons the user did not choose as "cancel"
     * (screen resize, hiding the button). Any dictated text is copied to
     * the clipboard first, mirroring the AWAITING_TARGET timeout path,
     * so a fold/unfold or long-press hide never loses the sentence.
     */
    private fun collapsePreservingTranscript() {
        val pending = pendingTranscript?.trim().orEmpty()
        val text = stripVoiceSendCommand(
            if (pending.isNotBlank()) {
                pending
            } else {
                if (lastPartial.isNotBlank()) mergeSegment(lastPartial)
                accumulatedSegments.joinToString(" ").trim()
            }
        )
        if (text.isNotBlank()) copyToClipboard(text)
        collapseAndCancel(
            showToastMessage = if (text.isNotBlank())
                "문장을 클립보드에 복사했어요. 붙여넣어 사용하세요."
            else null
        )
    }

    /**
     * Cancel path (v4 fix for "취소 도중 멈춰 아무것도 안 눌림"):
     * The fan overlay is MATCH_PARENT, so while it stays attached it swallows
     * every touch on screen. Previously cancel() ran BEFORE the state reset
     * and overlay removal; on some devices cancel() delivers onError
     * synchronously/re-entrantly, onError saw LISTENING and called
     * collapseAndCancel again -> re-entrant cancel loop / ANR with the
     * full-screen overlay still attached, freezing all touches.
     * Fix order: (1) re-entrancy guard, (2) state=IDLE first so any
     * synchronous callback is ignored, (3) remove overlay immediately to
     * unblock touches, (4) cancel+destroy+recreate recognizer afterwards
     * on the next main-loop pass (a cancelled recognizer can stay BUSY).
     */
    private fun collapseAndCancel(showToastMessage: String?) {
        if (isCollapsing) return
        isCollapsing = true
        // poc3: decide wake re-arm delay before state is cleared below.
        val hadSpeech = speechStarted || accumulatedSegments.isNotEmpty() ||
            lastPartial.isNotBlank() || !pendingTranscript.isNullOrBlank()
        val wakeRearmDelayMs: Long = when {
            wakeOpenedSession && !hadSpeech -> {
                wakeEmptyStreak++
                minOf(30_000L shl (wakeEmptyStreak - 1).coerceAtMost(4), 300_000L)
            }
            wakeOpenedSession -> { wakeEmptyStreak = 0; WAKE_REFRACTORY_MS }
            else -> WAKE_REFRACTORY_MS
        }
        wakeOpenedSession = false
        wakeSuppressUntilMs = System.currentTimeMillis() + wakeRearmDelayMs
        wakeCooldownUntilMs = wakeSuppressUntilMs
        mainHandler.removeCallbacks(listeningWatchdog)
        disarmSilenceGrace()
        accumulatedSegments.clear()
        lastPartial = ""
        inContinuation = false
        disarmSilenceGrace()
        currentState = OverlayState.IDLE
        selectedTargetApp = null
        pendingTranscript = null
        recognizerActive = false
        removeFanOverlay()

        recognizerGeneration++
        val generationAtCollapse = recognizerGeneration
        val recognizer = speechRecognizer
        speechRecognizer = null
        // Overlay windows are already removed above and state is IDLE, so
        // a synchronous onError from cancel() is ignored; run cancel +
        // destroy + recreate on the next main pass (main thread only).
        // v0.5.4 (N11): cancelled in onDestroy and generation-guarded, so
        // initSpeechRecognizer() can never run on a destroyed service.
        val reset = Runnable {
            pendingRecognizerReset = null
            try { recognizer?.cancel() } catch (_: Exception) { }
            try { recognizer?.destroy() } catch (_: Exception) { }
            if (!serviceDestroyed && recognizerGeneration == generationAtCollapse) {
                initSpeechRecognizer()
            }
            isCollapsing = false
            syncWakeWordListener(delayMs = wakeRearmDelayMs)
        }
        pendingRecognizerReset = reset
        mainHandler.post(reset)

        if (!showToastMessage.isNullOrBlank()) {
            showToast(showToastMessage)
        }
    }

    private fun removeFanOverlay() {
        safeRemoveView(fanCardWindow)
        fanCardWindow = null
        safeRemoveView(fanOverlayRoot)
        fanOverlayRoot = null
        fanStatusTitle = null
        fanTranscriptText = null
        fanTargetHintText = null
        fanIconBadges.clear()
        fanAppLookup.clear()
        fabButton?.visibility = if (fabHidden) View.GONE else View.VISIBLE
        applyOpacity()
    }

    private fun getScreenSizePx(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } else {
            val metrics = resources.displayMetrics
            Pair(metrics.widthPixels, metrics.heightPixels)
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun mapSpeechError(errorCode: Int): String = when (errorCode) {
        SpeechRecognizer.ERROR_AUDIO -> "오디오 녹음 오류가 발생했습니다."
        SpeechRecognizer.ERROR_CLIENT -> "음성 인식 클라이언트 오류가 발생했습니다."
        SpeechRecognizer.ERROR_SERVER -> "음성 인식 서버 오류가 발생했습니다."
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "음성 인식 서버와 연결이 끊어졌습니다."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한이 부족합니다."
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 오류로 음성 인식에 실패했습니다."
        SpeechRecognizer.ERROR_NO_MATCH -> "음성을 인식하지 못했습니다. 다시 시도해 주세요."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "음성 인식기가 사용 중입니다."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "입력 시간이 초과되었습니다."
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "이 기기에서 한국어 음성 인식을 지원하지 않습니다."
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "한국어 음성 인식 언어를 사용할 수 없습니다."
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "요청이 너무 많습니다. 잠시 후 다시 시도해 주세요."
        else -> "음성 인식 오류 (코드 $errorCode)"
    }

    private fun hasAudioPermission(): Boolean {
return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun circleDrawable(
        fillColorHex: String,
        strokeColorHex: String? = null,
        strokeDp: Int = 0
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(safeParseColor(fillColorHex))
        if (strokeColorHex != null && strokeDp > 0) {
            setStroke(dp(strokeDp), safeParseColor(strokeColorHex))
        }
    }

    /** Rounded-rect frame matching AppIconRenderer's icon mask (v9). */
    private fun iconFrameDrawable(
        fillColorHex: String,
        strokeColorHex: String? = null,
        strokeDp: Int = 0,
        sizePx: Int
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = sizePx * AppIconRenderer.CORNER_RADIUS_RATIO
        setColor(safeParseColor(fillColorHex))
        if (strokeColorHex != null && strokeDp > 0) {
            setStroke(dp(strokeDp), safeParseColor(strokeColorHex))
        }
    }

    private fun safeParseColor(hex: String): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: IllegalArgumentException) {
            Color.parseColor(COLOR_IDLE)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    companion object {
        private const val CHANNEL_ID = "voice_overlay_channel"
        private const val NOTIFICATION_ID = 1001

        private const val FAB_SIZE_DP = 56
        private const val FAN_ICON_DP = 46
        private const val EDGE_MARGIN_DP = 10

        private const val COLOR_IDLE = "#0F766E"
        private const val COLOR_LISTENING = "#C81E1E"
        private const val LONG_PRESS_MS = 550L
        // v0.5.1 anti-freeze bounds (was a single re-armable 180s watchdog).
        private const val INACTIVITY_TIMEOUT_MS = 25_000L
        private const val INITIAL_LISTEN_WINDOW_MS = 30_000L
        private const val SESSION_CAP_MS = 120_000L
        private const val MAX_TOTAL_RESTARTS = 200
        private const val MAX_EMPTY_RESTARTS = 20
        private const val RESTART_DELAY_MS = 400L
        private const val MIN_SILENCE_END_MS = 3_000L
        private const val VOICE_RMS_THRESHOLD_DB = 2.0f
        private const val AWAITING_TIMEOUT_MS = 30_000L
        // v0.5.10: same non-pause error 3 times in a row -> stop and say why.
        private const val MAX_CONSECUTIVE_ERRORS = 3
        private const val SESSION_CAP_TOAST = "최대 120초 동안 듣기를 마쳤어요. 다시 눌러 주세요."
        // v0.5.10: bottom "× 종료" drag-off target.
        private const val DISMISS_TARGET_W_DP = 132
        private const val DISMISS_TARGET_H_DP = 64
        private const val DISMISS_TARGET_BOTTOM_MARGIN_DP = 64
        private const val DISMISS_TARGET_LABEL = "× 종료"
        private const val DISMISS_TARGET_LABEL_ACTIVE = "놓으면 종료"

        const val ACTION_HIDE_FAB = "io.github.kjh8078.voiceoverlay.HIDE_FAB"
        const val ACTION_SHOW_FAB = "io.github.kjh8078.voiceoverlay.SHOW_FAB"
        const val ACTION_TOGGLE_FAB = "io.github.kjh8078.voiceoverlay.TOGGLE_FAB"
        const val ACTION_TRIGGER_FAB = "io.github.kjh8078.voiceoverlay.TRIGGER_FAB"
        private const val WAKEWORD_AUTO_OFF_MS = 60L * 60L * 1000L
        // poc3: after any session, wake listening stays off this long so
        // the tail of the same conversation cannot re-open the fan.
        private const val WAKE_REFRACTORY_MS = 10_000L
        // poc5: mic handoff pause between wake AudioRecord release and
        // SpeechRecognizer start.
        private const val MIC_HANDOFF_DELAY_MS = 400L
    }
}
