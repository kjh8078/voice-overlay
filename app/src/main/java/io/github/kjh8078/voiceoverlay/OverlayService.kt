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

    private var fanOverlayRoot: FrameLayout? = null
    private var fanStatusTitle: TextView? = null
    private var fanTranscriptText: TextView? = null
    private var fanTargetHintText: TextView? = null
    private val fanIconBadges = LinkedHashMap<String, View>()
    private val fanAppLookup = LinkedHashMap<String, TargetApp>()

    private var speechRecognizer: SpeechRecognizer? = null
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
    private var emptyContinuationRestarts: Int = 0
    // v0.5.1 anti-freeze: recognizer session bookkeeping. A hung engine
    // (no onResults/onError) or a partial->error->restart loop used to keep
    // the full-screen overlay up indefinitely (watchdog was 180s and kept
    // being re-armed), so the phone looked frozen and nothing responded.
    private var recognizerActive: Boolean = false
    private var totalRestartsThisSession: Int = 0
    private var sessionStartedAtMs: Long = 0L
    private val silenceGraceRunnable = Runnable { finalizeAfterSilenceGrace() }
    private val graceTickRunnable = object : Runnable {
        override fun run() {
            if (currentState != OverlayState.LISTENING || !inContinuation || accumulatedSegments.isEmpty()) return
            val remainMs = graceDeadlineMs - System.currentTimeMillis()
            if (remainMs <= 0) return
            val remainSec = ((remainMs + 999) / 1000).toInt()
            fanStatusTitle?.text = "계속 말씀하시면 이어서 들어요 (${remainSec}초)"
            mainHandler.postDelayed(this, 500L)
        }
    }
    private val listeningWatchdog = Runnable {
        if (currentState == OverlayState.LISTENING) {
            // No recognizer callback for INACTIVITY_TIMEOUT_MS, or the
            // absolute session cap was hit: never leave the full-screen
            // overlay blocking the phone. Finalize what we have, else close.
            if (accumulatedSegments.isNotEmpty() || lastPartial.isNotBlank()) {
                if (accumulatedSegments.isEmpty()) mergeSegment(lastPartial)
                finalizeAfterSilenceGrace()
            } else {
                collapseAndCancel(showToastMessage = "음성 입력이 멈춰서 닫았어요. 다시 눌러 주세요.")
            }
        } else if (currentState == OverlayState.AWAITING_TARGET) {
            collapseAndCancel(showToastMessage = "음성 입력 시간이 초과되어 닫았어요.")
        }
    }

    /** Arms the no-callback watchdog, bounded by the absolute session cap. */
    private fun armInactivityWatchdog() {
        mainHandler.removeCallbacks(listeningWatchdog)
        val elapsed = System.currentTimeMillis() - sessionStartedAtMs
        val remainingCap = (SESSION_CAP_MS - elapsed).coerceAtLeast(1_000L)
        mainHandler.postDelayed(
            listeningWatchdog,
            minOf(INACTIVITY_TIMEOUT_MS, remainingCap)
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        fabHidden = prefs().getBoolean(VoiceOverlayPrefs.KEY_FAB_HIDDEN, false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                applyOpacity()
            }
        }
        opacityReceiver = receiver
        val filter = IntentFilter(VoiceOverlayPrefs.ACTION_UPDATE_OPACITY)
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

    /** (Re)starts the silence-grace countdown + on-card countdown display. */
    private fun armSilenceGrace() {
        val grace = continuationGraceMs()
        graceDeadlineMs = System.currentTimeMillis() + grace
        mainHandler.removeCallbacks(silenceGraceRunnable)
        mainHandler.postDelayed(silenceGraceRunnable, grace)
        mainHandler.removeCallbacks(graceTickRunnable)
        mainHandler.post(graceTickRunnable)
    }

    private fun disarmSilenceGrace() {
        graceDeadlineMs = 0L
        mainHandler.removeCallbacks(silenceGraceRunnable)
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
        fanOverlayRoot?.setBackgroundColor(dimColor())
    }

    private fun dimColor(): Int {
        val alpha = (0x66 * opacityAlpha()).roundToInt().coerceIn(0, 255)
        return Color.argb(alpha, 0, 0, 0)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ background restart can deliver a null intent; never
        // try to (re)start a microphone FGS from that state.
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this) || !hasAudioPermission()) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!startForegroundWithType()) return START_NOT_STICKY

        if (fabButton == null) {
            attachFloatingEdgeButton()
            initSpeechRecognizer()
            if (fabHidden) setFabHidden(true, announce = false)
        }
        when (intent?.action) {
            ACTION_HIDE_FAB -> setFabHidden(true, announce = true)
            ACTION_SHOW_FAB -> setFabHidden(false, announce = true)
            ACTION_TOGGLE_FAB -> setFabHidden(!fabHidden, announce = true)
        }
        applyOpacity()

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Foldable fold/unfold and rotation change the display size under
        // already-attached overlay windows.
        if (currentState != OverlayState.IDLE || fanOverlayRoot != null) {
            collapseAndCancel(showToastMessage = null)
        }
        val (screenW, screenH) = getScreenSizePx()
        val fabSizePx = dp(FAB_SIZE_DP)
        val edgeMarginPx = dp(EDGE_MARGIN_DP)
        fabParams?.let { params ->
            params.x = params.x.coerceIn(0, (screenW - fabSizePx).coerceAtLeast(0))
            params.y = params.y.coerceIn(dp(40), (screenH - fabSizePx - dp(40)).coerceAtLeast(dp(40)))
            fabButton?.let { button ->
                try {
                    windowManager.updateViewLayout(button, params)
                    snapButtonToNearestEdge(button, params, fabSizePx, edgeMarginPx)
                } catch (_: Exception) { }
            }
        }
        if (fabHidden) {
            edgeTab?.let { if (it.isAttachedToWindow) try { windowManager.removeView(it) } catch (_: Exception) { } }
            edgeTab = null
            edgeTabParams = null
            showEdgeTab()
        }
        applyOpacity()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(listeningWatchdog)
        disarmSilenceGrace()
        currentState = OverlayState.IDLE
        try {
            speechRecognizer?.apply {
                cancel()
                destroy()
            }
        } catch (_: Exception) { }
        speechRecognizer = null

        opacityReceiver?.let {
            try { unregisterReceiver(it) } catch (_: Exception) { }
        }
        opacityReceiver = null
        removeFanOverlay()
        edgeTab?.let { view ->
            if (view.isAttachedToWindow) windowManager.removeView(view)
        }
        edgeTab = null

        fabButton?.let { view ->
            if (view.isAttachedToWindow) {
                windowManager.removeView(view)
            }
        }
        fabButton = null
        super.onDestroy()
    }

    private fun startForegroundWithType(): Boolean {
        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Voice Overlay 실행 중")
            .setContentText("가장자리 플로팅 버튼을 눌러 말하고 AI 앱을 선택하세요.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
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
            "Voice Overlay Service",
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
            text = "말하기"
            contentDescription = "음성 입력 및 AI 앱 부채꼴 열기"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            width = buttonSizePx
            height = buttonSizePx
            elevation = dp(6).toFloat()
            alpha = opacityAlpha()
            background = circleDrawable(COLOR_IDLE, strokeColorHex = "#FFFFFF", strokeDp = 2)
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
                    val dx = (event.rawX - touchDownX).toInt()
                    val dy = (event.rawY - touchDownY).toInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (isDragging) {
                        val (curW, curH) = getScreenSizePx()
                        params.x = (initialX + dx).coerceIn(0, (curW - buttonSizePx).coerceAtLeast(0))
                        params.y = (initialY + dy).coerceIn(dp(40), (curH - buttonSizePx - dp(40)).coerceAtLeast(dp(40)))
                        windowManager.updateViewLayout(button, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (longPressFired) {
                        // Already hidden by long-press; swallow the release.
                    } else if (isDragging) {
                        snapButtonToNearestEdge(button, params, buttonSizePx, edgeMarginPx)
                    } else {
                        onFloatingButtonTapped()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }

        windowManager.addView(button, params)
        fabButton = button
        fabParams = params
    }

    /**
     * Hides the floating button (long-press, notification, or settings) leaving only a
     * slim edge tab; tapping the tab (or notification/settings "보이기") recalls it.
     */
    private fun setFabHidden(hidden: Boolean, announce: Boolean) {
        fabHidden = hidden
        prefs().edit().putBoolean(VoiceOverlayPrefs.KEY_FAB_HIDDEN, hidden).apply()
        if (hidden) {
            if (currentState != OverlayState.IDLE) collapseAndCancel(showToastMessage = null)
            fabButton?.visibility = View.GONE
            showEdgeTab()
            if (announce) showToast("버튼을 숨겼어요. 가장자리 탭을 누르면 다시 불러옵니다.")
        } else {
            edgeTab?.let { if (it.isAttachedToWindow) windowManager.removeView(it) }
            edgeTab = null
            edgeTabParams = null
            if (currentState == OverlayState.IDLE) fabButton?.visibility = View.VISIBLE
            applyOpacity()
            if (announce) showToast("버튼을 불러왔어요.")
        }
        startForegroundWithType() // refresh notification hide/show action label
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
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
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
        windowManager.addView(tab, tabParams)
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
        windowManager.updateViewLayout(button, params)
    }

    private fun initSpeechRecognizer() {
        if (speechRecognizer != null) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showToast("이 기기에서 음성 인식 서비스를 사용할 수 없습니다.")
            return
        }

        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (currentState == OverlayState.LISTENING) {
                        armInactivityWatchdog()
                        fanStatusTitle?.text = "듣고 있어요"
                    }
                }

                override fun onBeginningOfSpeech() {
                    if (currentState == OverlayState.LISTENING) {
                        fanStatusTitle?.text = "듣고 있어요"
                    }
                }

                override fun onRmsChanged(rmsdB: Float) = Unit

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    if (currentState == OverlayState.LISTENING) {
                        fanStatusTitle?.text = "계속 말씀하셔도 돼요…"
                    }
                }

                override fun onError(error: Int) {
                    recognizerActive = false
                    if (currentState != OverlayState.LISTENING) return
                    armInactivityWatchdog()
                    // Silence before the FIRST segment also gets the grace
                    // window: restart listening until the deadline instead
                    // of cancelling on the first timeout.
                    if (accumulatedSegments.isEmpty() && continuationEnabled() &&
                        (error == SpeechRecognizer.ERROR_NO_MATCH ||
                         error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    ) {
                        emptyContinuationRestarts++
                        if (emptyContinuationRestarts <= MAX_EMPTY_RESTARTS &&
                            System.currentTimeMillis() < graceDeadlineMs
                        ) {
                            inContinuation = true
                            mainHandler.postDelayed({
                                if (currentState == OverlayState.LISTENING && inContinuation && !isCollapsing) {
                                    startListeningInternal()
                                }
                            }, RESTART_DELAY_MS)
                            return
                        }
                    }
                    // Silence after a continuation segment = user finished.
                    // Finalize what we have instead of erroring out.
                    if (accumulatedSegments.isNotEmpty() &&
                        (error == SpeechRecognizer.ERROR_NO_MATCH ||
                         error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                         error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
                    ) {
                        // v8: an empty continuation window is just a pause,
                        // not the end. Keep waiting until the grace deadline;
                        // only finalize early if restarts keep failing.
                        if (!continuationEnabled()) { finalizeAfterSilenceGrace(); return }
                        emptyContinuationRestarts++
                        if (emptyContinuationRestarts > MAX_EMPTY_RESTARTS ||
                            System.currentTimeMillis() >= graceDeadlineMs
                        ) {
                            finalizeAfterSilenceGrace()
                            return
                        }
                        inContinuation = true
                        fanStatusTitle?.text = "계속 말씀하시면 이어서 들어요"
                        mainHandler.postDelayed({
                            if (currentState == OverlayState.LISTENING && inContinuation && !isCollapsing) {
                                startListeningInternal()
                            }
                        }, RESTART_DELAY_MS)
                        return
                    }
                    collapseAndCancel(showToastMessage = mapSpeechError(error))
                }

                override fun onResults(results: Bundle?) {
                    recognizerActive = false
                    if (currentState != OverlayState.LISTENING) return
                    armInactivityWatchdog()
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val segment = matches?.firstOrNull()?.trim().orEmpty()
                    mergeSegment(segment)
                    emptyContinuationRestarts = 0
                    lastPartial = ""
                    if (accumulatedSegments.isEmpty()) {
                        collapseAndCancel(showToastMessage = "인식된 문장이 없습니다.")
                        return
                    }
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
                    fanStatusTitle?.text = "계속 말씀하시면 이어서 들어요"
                    fanTranscriptText?.text = "\u201C$joined\u201D"
                    fanTargetHintText?.text = "다 말했으면 '완료', 더 말하려면 그냥 이어서 말씀하세요. '이어 말하기'를 누르면 대기 시간이 늘어납니다."
                    armSilenceGrace()
                    armInactivityWatchdog()
                    // Restart recognizer shortly to catch a continuation.
                    mainHandler.postDelayed({
                        if (currentState == OverlayState.LISTENING && inContinuation && !isCollapsing) {
                            startListeningInternal()
                        }
                    }, RESTART_DELAY_MS)
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (currentState != OverlayState.LISTENING) return
                    armInactivityWatchdog()
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotBlank() && currentState == OverlayState.LISTENING) {
                        if (partial != lastPartial) {
                            lastPartial = partial
                            emptyContinuationRestarts = 0
                            // User resumed speaking: push the finalize
                            // deadline out instead of cancelling it, so a
                            // hung recognizer still finalizes eventually.
                            if (inContinuation) armSilenceGrace()
                            fanStatusTitle?.text = "듣고 있어요"
                        }
                        val prefix = accumulatedSegments.joinToString(" ")
                        fanTranscriptText?.text =
                            if (prefix.isBlank()) partial else "$prefix $partial"
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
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

        selectedTargetApp = null
        pendingTranscript = null
        accumulatedSegments.clear()
        lastPartial = ""
        inContinuation = false
        emptyContinuationRestarts = 0
        totalRestartsThisSession = 0
        recognizerActive = false
        sessionStartedAtMs = System.currentTimeMillis()
        disarmSilenceGrace()
        currentState = OverlayState.LISTENING
        if (continuationEnabled()) {
            inContinuation = true
            armSilenceGrace()
        }

        showExpandedFan(selectedApps)
        startListening()
    }

    private fun showExpandedFan(apps: List<TargetApp>) {
        removeFanOverlay()

        val params = fabParams ?: return
        val (screenW, screenH) = getScreenSizePx()
        val fabSizePx = dp(FAB_SIZE_DP)
        val iconCirclePx = dp(FAN_ICON_DP)
        val itemWidthPx = dp(72)
        val itemHeightPx = dp(70)
        val radiusPx = dp(if (apps.size >= 7) 132 else 120).toFloat()

        val rawAnchorX = (params.x + fabSizePx / 2f)
            .coerceIn(itemWidthPx / 2f, (screenW - itemWidthPx / 2f).coerceAtLeast(itemWidthPx / 2f))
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

        val installedApps = TargetAppRepository.queryInstalledLauncherApps(packageManager)
        fanIconBadges.clear()
        fanAppLookup.clear()

        val root = FrameLayout(this).apply {
            setBackgroundColor(dimColor())
            setOnClickListener {
                collapseAndCancel(showToastMessage = null)
            }
        }

        // Top status card (consumes touches so tapping card does not dismiss fan)
        val cardParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = dp(44)
            marginStart = dp(16)
            marginEnd = dp(16)
        }
        root.addView(statusCard, cardParams)

        // Mirrored anchor button (tap again to collapse & cancel recognition)
        val closeAnchorBtn = TextView(this).apply {
            text = "취소"
            contentDescription = "부채꼴 접기 및 음성 인식 취소"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            elevation = dp(8).toFloat()
            background = circleDrawable(COLOR_LISTENING, strokeColorHex = "#FFFFFF", strokeDp = 2)
            setOnClickListener {
                collapseAndCancel(showToastMessage = "음성 입력을 취소했습니다.")
            }
        }
        val anchorParams = FrameLayout.LayoutParams(fabSizePx, fabSizePx).apply {
            leftMargin = (rawAnchorX - fabSizePx / 2f).roundToInt()
                .coerceIn(dp(8), (screenW - fabSizePx - dp(8)).coerceAtLeast(dp(8)))
            topMargin = (anchorY - fabSizePx / 2f).roundToInt()
        }
        root.addView(closeAnchorBtn, anchorParams)

        // Fan-out AI app icon items
        apps.forEachIndexed { index, app ->
            val point = fanPoints[index]
            val resolved = TargetAppRepository.resolveEffectiveTarget(
                packageManager,
                app,
                installedApps
            )
            fanAppLookup[app.id] = app

            val itemView = buildFanAppItem(resolved, iconCirclePx)
            val leftPx = (rawAnchorX + point.offsetX - itemWidthPx / 2f).roundToInt()
                .coerceIn(dp(6), (screenW - itemWidthPx - dp(6)).coerceAtLeast(dp(6)))
            val topPx = (anchorY + point.offsetY - itemHeightPx / 2f).roundToInt()
                .coerceIn(topSafePx, (screenH - itemHeightPx - dp(12)).coerceAtLeast(topSafePx))

            val itemParams = FrameLayout.LayoutParams(itemWidthPx, itemHeightPx).apply {
                leftMargin = leftPx
                topMargin = topPx
            }
            root.addView(itemView, itemParams)
        }

        val overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        )

        fabButton?.visibility = View.GONE
        windowManager.addView(root, overlayParams)
        fanOverlayRoot = root
    }

    private fun buildStatusCard(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(Color.argb((0xF0 * opacityAlpha()).roundToInt().coerceIn(0, 255), 0x18, 0x1A, 0x1F))
                setStroke(dp(1), Color.parseColor("#33FFFFFF"))
            }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleView = TextView(this).apply {
            text = "듣고 있어요"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minWidth = dp(48)
            minimumWidth = dp(48)
            minHeight = dp(34)
            minimumHeight = dp(34)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#33FFFFFF"))
            }
            setOnClickListener {
                collapseAndCancel(showToastMessage = null)
            }
        }
        val doneBtn = Button(this).apply {
            text = "완료"
            isAllCaps = false
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            minWidth = dp(52)
            minimumWidth = dp(52)
            minHeight = dp(34)
            minimumHeight = dp(34)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(Color.WHITE)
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
            setTextColor(Color.parseColor("#E5E7EB"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, dp(6), 0, dp(4))
        }
        fanTranscriptText = transcriptView
        card.addView(transcriptView)

        val hintView = TextView(this).apply {
            text = "부채꼴에서 보낼 AI 앱을 미리 선택하거나, 말한 뒤 선택할 수 있어요."
            setTextColor(Color.parseColor("#99F6E4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(6))
        }
        fanTargetHintText = hintView
        card.addView(hintView)

        val continueBtn = Button(this).apply {
            text = "이어 말하기 (대기 시간 연장)"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(40)
            minimumHeight = dp(40)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#0F766E"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
            setOnClickListener { extendContinuation() }
        }
        card.addView(continueBtn)


        card.addView(TextView(this).apply {
            text = MainActivity.PRINCIPLE_NOTICE
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(4), 0, 0)
        })

        return card
    }

    private fun buildFanAppItem(resolved: ResolvedTargetApp, iconCirclePx: Int): LinearLayout {
        val app = resolved.app
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setOnClickListener { onTargetAppTapped(app) }
        }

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
            layoutParams = LinearLayout.LayoutParams(iconCirclePx, iconCirclePx)
            elevation = dp(4).toFloat()
            background = iconFrameDrawable(
                fillColorHex = if (appIconBitmap != null) "#00000000" else app.accentColorHex,
                strokeColorHex = if (resolved.isInstalled) "#FFFFFF" else "#FBBF24",
                strokeDp = 2,
                sizePx = iconCirclePx
            )
            if (appIconBitmap == null) setPadding(dp(4), dp(4), dp(4), dp(4))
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
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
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

        val labelView = TextView(this).apply {
            text = if (resolved.isInstalled) app.displayName else "${app.displayName}*"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(5), dp(1), dp(5), dp(1))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(6).toFloat()
                setColor(Color.parseColor("#CC14161A"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3)
            }
        }
        item.addView(labelView)

        return item
    }

    private fun onTargetAppTapped(app: TargetApp) {
        selectedTargetApp = app
        updateFanSelectionHighlight(app.id)

        val readyTranscript = pendingTranscript
        if (currentState == OverlayState.AWAITING_TARGET && !readyTranscript.isNullOrBlank()) {
            finalizeAndLaunch(readyTranscript, app)
        } else {
            fanTargetHintText?.text = "선택된 앱: ${app.displayName} (음성 인식이 끝나면 복사 후 열어요)"
        }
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
        val recognizer = speechRecognizer ?: run {
            initSpeechRecognizer()
            speechRecognizer
        }
        if (recognizer == null) {
            collapseAndCancel(showToastMessage = "음성 인식기를 초기화할 수 없습니다.")
            return
        }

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
            val graceMs = if (continuationEnabled()) continuationGraceMs() else 1_500L
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, graceMs)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, graceMs)
            // v0.5.1: do NOT force a 60s minimum session; some engines then
            // never endpoint and deliver no results/error, hanging the overlay.
        }

        try {
            recognizerActive = true
            recognizer.startListening(intent)
            armInactivityWatchdog()
        } catch (_: Exception) {
            recognizerActive = false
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
        inContinuation = true
        emptyContinuationRestarts = 0
        armSilenceGrace()
        armInactivityWatchdog()
        fanStatusTitle?.text = "계속 말씀하시면 이어서 들어요"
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

    /** Silence grace expired (or user tapped 완료): finalize accumulated text. */
    private fun finalizeAfterSilenceGrace() {
        if (currentState == OverlayState.IDLE || isCollapsing) return
        disarmSilenceGrace()
        val joined = accumulatedSegments.joinToString(" ").trim()
            .ifBlank { pendingTranscript?.trim().orEmpty() }
        if (joined.isBlank()) {
            collapseAndCancel(showToastMessage = "인식된 문장이 없습니다.")
            return
        }
        pendingTranscript = joined
        inContinuation = false
        recognizerActive = false
        // Stop recognizer quietly; state moves on below.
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
            fanTargetHintText?.text = "아래 부채꼴에서 앱 아이콘을 누르면 복사 후 실행합니다."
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

        // Android 10+ blocks clipboard reads from a non-focused overlay,
        // so the old "include clipboard" option was removed (v0.5): only
        // the recognized transcript is copied.
        val finalText = transcript.trim()

        val resolved = TargetAppRepository.resolveEffectiveTarget(packageManager, targetApp)
        val isSamsungNotes = targetApp.id == "samsung_notes" ||
            resolved.resolvedPackageName == "com.samsung.android.app.notes"
        val appendMode = prefs().getBoolean(VoiceOverlayPrefs.KEY_APPEND_MODE, true)
        if (isSamsungNotes && appendMode) {
            deliverAppendToSamsungNotes(transcript.trim(), resolved)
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

    private fun copyToClipboard(text: String) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Voice Overlay", text))
        } catch (_: Exception) {
            // Clipboard write errors are rare, avoid crashing the overlay service.
        }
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

        val recognizer = speechRecognizer
        speechRecognizer = null
        mainHandler.post {
            try { recognizer?.cancel() } catch (_: Exception) { }
            try { recognizer?.destroy() } catch (_: Exception) { }
            initSpeechRecognizer()
            isCollapsing = false
        }

        if (!showToastMessage.isNullOrBlank()) {
            showToast(showToastMessage)
        }
    }

    private fun removeFanOverlay() {
        fanOverlayRoot?.let { root ->
            if (root.isAttachedToWindow) {
                windowManager.removeView(root)
            }
        }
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
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한이 부족합니다."
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 오류로 음성 인식에 실패했습니다."
        SpeechRecognizer.ERROR_NO_MATCH -> "음성을 인식하지 못했습니다. 다시 시도해 주세요."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "음성 인식기가 사용 중입니다."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "입력 시간이 초과되었습니다."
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
        private const val INACTIVITY_TIMEOUT_MS = 15_000L
        private const val SESSION_CAP_MS = 120_000L
        private const val MAX_TOTAL_RESTARTS = 24
        private const val MAX_EMPTY_RESTARTS = 8
        private const val RESTART_DELAY_MS = 250L
        private const val AWAITING_TIMEOUT_MS = 60_000L

        const val ACTION_HIDE_FAB = "io.github.kjh8078.voiceoverlay.HIDE_FAB"
        const val ACTION_SHOW_FAB = "io.github.kjh8078.voiceoverlay.SHOW_FAB"
        const val ACTION_TOGGLE_FAB = "io.github.kjh8078.voiceoverlay.TOGGLE_FAB"
    }
}
