package io.github.kjh8078.voiceoverlay

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.ListView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.app.Activity
import android.app.AlertDialog
import android.widget.Switch

/** Shared preference keys for 말로 AI configuration (local only). */
object VoiceOverlayPrefs {
    const val PREFS_NAME = "voice_overlay_prefs"
    const val KEY_SELECTED_APPS_JSON = "selected_apps_json"
    const val KEY_OVERLAY_OPACITY = "overlay_opacity_percent"
    const val KEY_FAB_HIDDEN = "fab_hidden"
    const val ACTION_UPDATE_OPACITY = "io.github.kjh8078.voiceoverlay.UPDATE_OPACITY"
    const val DEFAULT_OPACITY = 85
    const val MIN_OPACITY = 30
    const val KEY_CONTINUATION_ENABLED = "continuation_enabled"
    const val KEY_CONTINUATION_GRACE_MS = "continuation_grace_ms_v2"
    const val DEFAULT_CONTINUATION_GRACE_MS = 8_000
    // v0.5.10: the speech code never honours less than the 3s minimum silence
    // (OverlayService.MIN_SILENCE_END_MS), so the setting's minimum is 3s too
    // (the UI used to offer 2s while 3s was actually applied).
    const val MIN_CONTINUATION_GRACE_MS = 3_000
    const val MAX_CONTINUATION_GRACE_MS = 15_000
    const val KEY_APPEND_MODE = "append_mode_notes"
    const val KEY_APPEND_BUFFER = "append_buffer_text"
    const val KEY_AUTO_UPDATE_CHECK = "auto_update_check"
    const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
    // Experimental wake word ("하이 말로"): opt-in, default off, auto-off after 1h.
    const val KEY_WAKEWORD_ENABLED = "wakeword_enabled"
    const val KEY_WAKEWORD_ENABLED_AT_MS = "wakeword_enabled_at_ms"
    const val KEY_WAKEWORD_SENSITIVITY = "wakeword_sensitivity_x100"
    const val DEFAULT_WAKEWORD_SENSITIVITY_X100 = 145
    const val KEY_WAKEWORD_LAST_DISTANCE = "wakeword_last_distance_x1000"
    const val KEY_WAKEWORD_LAST_THRESHOLD = "wakeword_last_threshold_x1000"
    const val KEY_WAKEWORD_DETECT_COUNT = "wakeword_detect_count"
    const val ACTION_WAKEWORD_CHANGED = "io.github.kjh8078.voiceoverlay.WAKEWORD_CHANGED"
    // Experimental voice send command ("뮤즈에게 전송") during a dictation session.
    // Default ON in this release so it can be tried immediately; the
    // settings switch turns it off (icon tap only, as before).
    const val KEY_VOICE_SEND_COMMAND_ENABLED = "voice_send_command_enabled"
}

/**
 * Entry screen that guides the user through required permissions, configures the ordered
 * AI target app list (max 7), and starts or stops [OverlayService].
 * No network, no tracking, no accessibility automation.
 */
class MainActivity : Activity() {


    private lateinit var overlayStatusText: TextView
    private lateinit var audioStatusText: TextView
    private lateinit var notificationStatusText: TextView
    private lateinit var recognizerStatusText: TextView

    private lateinit var selectedAppsSummaryText: TextView
    private lateinit var selectedAppsContainer: LinearLayout
    private lateinit var addableAppsContainer: LinearLayout
    private lateinit var addInstalledAppButton: Button


    private lateinit var updateStatusText: TextView
    private var wakeStatusText: TextView? = null
    private var wakeEnrollSegmenter: WakeWordSegmenter? = null
    private var wakeEnrolling = false
    private var selectedApps: List<TargetApp> = emptyList()
    private var cachedInstalledApps: List<InstalledLauncherApp> = emptyList()


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Remove dead settings from older versions (HTTPS stub / clipboard
        // include) so no stale credential-shaped value stays on device.
        getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove("endpoint_url").remove("api_key").remove("include_clipboard_text").apply()
        title = "말로 AI 설정 및 권한"
        setContentView(buildContentView())
        loadSavedSettings()
        refreshAppSections()
        refreshStatus()
        maybeAutoCheckUpdate()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RUNTIME_PERMISSIONS) refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshAppSections()
        refreshStatus()
        renderWakeStatus()
    }

    private fun buildContentView(): ScrollView {
        val scrollView = ScrollView(this)
        // targetSdk 35 edge-to-edge: keep content clear of system bars.
        scrollView.setOnApplyWindowInsetsListener { view, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                top = bars.top; bottom = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }
            view.setPadding(view.paddingLeft, top, view.paddingRight, bottom)
            insets
        }
        scrollView.requestApplyInsets()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // Core safety principle banner
        container.addView(principleBanner())

        // Section 1: Permissions
        container.addView(sectionTitle("1. 필수 권한 안내"))
        container.addView(
            bodyText(
                "화면 어디서나 플로팅 버튼을 표시하고 한국어 음성 지시를 인식하려면 아래 권한이 필요합니다. " +
                    "마이크는 버튼을 눌러 말할 때만 켜집니다.\n\n" +
                    "Android 15 이상에서 토글이 잠겨 있거나 '액세스 거부됨'이 뜨면: " +
                    "설정 > 앱 > 말로 AI > ⋮(오른쪽 위) > 제한된 설정 허용을 먼저 켜 주세요. " +
                    "삼성 One UI: 설정 > 애플리케이션 > 말로 AI > ⋮ > 제한된 설정 허용."
            )
        )

        overlayStatusText = statusText()
        audioStatusText = statusText()
        notificationStatusText = statusText()
        recognizerStatusText = statusText()

        container.addView(overlayStatusText)
        container.addView(audioStatusText)
        container.addView(notificationStatusText)
        container.addView(recognizerStatusText)

        container.addView(
            actionButton("다른 앱 위에 표시 권한 열기") {
                openOverlayPermissionSettings()
            }
        )
        container.addView(
            actionButton("마이크 / 알림 권한 요청") {
                requestRuntimePermissions()
            }
        )

        // Automatic update check (GitHub Releases; the app's only network use)
        container.addView(subSectionTitle("자동 업데이트 확인"))
        val updatePrefs = getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        container.addView(Switch(this).apply {
            text = "자동 업데이트 확인 (하루 1회, GitHub Releases)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48)
            setPadding(0, dp(6), 0, dp(6))
            isChecked = updatePrefs.getBoolean(VoiceOverlayPrefs.KEY_AUTO_UPDATE_CHECK, true)
            setOnCheckedChangeListener { _, isChecked ->
                updatePrefs.edit().putBoolean(VoiceOverlayPrefs.KEY_AUTO_UPDATE_CHECK, isChecked).apply()
            }
        })
        updateStatusText = helperText(
            "현재 버전 ${UpdateChecker.currentVersionName(this)}. 업데이트 확인은 GitHub에 최신 버전만 묻고, " +
                "음성·텍스트는 보내지 않습니다. 새 버전이 있으면 알려만 드리고, 설치는 직접 하셔야 합니다."
        )
        container.addView(updateStatusText)
        container.addView(actionButton("지금 업데이트 확인") { checkUpdate(manual = true) })

        // Section 2: Overlay control
        container.addView(sectionTitle("2. 플로팅 오버레이"))
        container.addView(
            bodyText(
                "주 흐름은 '음성 인식 → 클립보드 복사 → 선택한 AI 앱 실행'입니다. " +
                    "화면 오른쪽 가장자리 버튼을 눌러 말하기와 앱 선택을 한 번에 진행합니다."
            )
        )


        container.addView(
            helperText(
                "참고: '클립보드 텍스트 함께 보내기'는 Android 10 이상에서 사용할 수 없어 제거했습니다. " +
                    "말한 문장만 복사됩니다. 삼성 노트 이어쓰기는 아래 설정에서 켜고 끕니다."
            )
        )

        container.addView(
            actionButton("오버레이 시작") {
                startOverlayService()
            }
        )
        // Overlay transparency (button + fan background/card), applied live via broadcast.
        val opacityLabel = bodyText("")
        fun renderOpacityLabel(percent: Int) {
            opacityLabel.text = "오버레이 투명도: ${percent}% (낮을수록 투명)"
        }
        val savedOpacity = getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(VoiceOverlayPrefs.KEY_OVERLAY_OPACITY, VoiceOverlayPrefs.DEFAULT_OPACITY)
            .coerceIn(VoiceOverlayPrefs.MIN_OPACITY, 100)
        renderOpacityLabel(savedOpacity)
        container.addView(opacityLabel)
        container.addView(SeekBar(this).apply {
            max = 100 - VoiceOverlayPrefs.MIN_OPACITY
            progress = savedOpacity - VoiceOverlayPrefs.MIN_OPACITY
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val percent = progress + VoiceOverlayPrefs.MIN_OPACITY
                    renderOpacityLabel(percent)
                    getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putInt(VoiceOverlayPrefs.KEY_OVERLAY_OPACITY, percent).apply()
                    sendBroadcast(
                        Intent(VoiceOverlayPrefs.ACTION_UPDATE_OPACITY).setPackage(packageName)
                    )
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })
        // v8: continuation ("이어 말하기") — longer, adjustable silence grace.
        val contPrefs = getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        container.addView(Switch(this).apply {
            text = "이어 말하기 (잠깐 쉬어도 문장 이어붙이기)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48)
            setPadding(0, dp(6), 0, dp(6))
            isChecked = contPrefs.getBoolean(VoiceOverlayPrefs.KEY_CONTINUATION_ENABLED, true)
            setOnCheckedChangeListener { _, isChecked ->
                contPrefs.edit().putBoolean(VoiceOverlayPrefs.KEY_CONTINUATION_ENABLED, isChecked).apply()
            }
        })
        val graceLabel = bodyText("")
        fun renderGraceLabel(ms: Int) {
            graceLabel.text = "이어 말하기 대기 시간: ${ms / 1000.0}초 (말을 멈춘 뒤 이 시간 안에 이어 말하면 한 문장으로 붙어요)"
        }
        val savedGrace = contPrefs.getInt(
            VoiceOverlayPrefs.KEY_CONTINUATION_GRACE_MS,
            VoiceOverlayPrefs.DEFAULT_CONTINUATION_GRACE_MS
        ).coerceIn(VoiceOverlayPrefs.MIN_CONTINUATION_GRACE_MS, VoiceOverlayPrefs.MAX_CONTINUATION_GRACE_MS)
        renderGraceLabel(savedGrace)
        container.addView(graceLabel)
        container.addView(SeekBar(this).apply {
            // 3.0s..15.0s in 0.5s steps
            max = (VoiceOverlayPrefs.MAX_CONTINUATION_GRACE_MS - VoiceOverlayPrefs.MIN_CONTINUATION_GRACE_MS) / 500
            progress = (savedGrace - VoiceOverlayPrefs.MIN_CONTINUATION_GRACE_MS) / 500
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val ms = VoiceOverlayPrefs.MIN_CONTINUATION_GRACE_MS + progress * 500
                    renderGraceLabel(ms)
                    contPrefs.edit().putInt(VoiceOverlayPrefs.KEY_CONTINUATION_GRACE_MS, ms).apply()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        })
        container.addView(
            helperText("말하는 중 상단 카드의 '이어 말하기' 버튼을 누르면 대기 시간이 처음부터 다시 시작돼요. 다 말했으면 '완료'를 누르면 바로 넘어갑니다.")
        )
        // v8: Samsung Notes append mode. ACTION_SEND always creates a NEW
        // note there and Samsung Notes exposes no public append-to-existing
        // intent, so append mode accumulates a buffer, copies only the new
        // segment, and reopens Notes (launch intent) for paste-at-cursor.
        container.addView(Switch(this).apply {
            text = "삼성 노트 이어쓰기 (새 노트 만들지 않기)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48)
            setPadding(0, dp(6), 0, dp(6))
            isChecked = contPrefs.getBoolean(VoiceOverlayPrefs.KEY_APPEND_MODE, true)
            setOnCheckedChangeListener { _, isChecked ->
                contPrefs.edit().putBoolean(VoiceOverlayPrefs.KEY_APPEND_MODE, isChecked).apply()
            }
        })
        val appendStatus = bodyText("")
        fun renderAppendStatus() {
            val buf = contPrefs.getString(VoiceOverlayPrefs.KEY_APPEND_BUFFER, "").orEmpty()
            appendStatus.text = if (buf.isBlank()) {
                "이어쓰기 누적: 없음. 삼성 노트로 말하면 여기에 쌓이고, 새 문장만 복사돼 기존 노트에 붙여넣을 수 있어요."
            } else {
                "이어쓰기 누적: ${buf.length}자\n${buf.takeLast(200)}"
            }
        }
        renderAppendStatus()
        container.addView(appendStatus)
        container.addView(actionButton("누적 텍스트 전체 복사") {
            val buf = contPrefs.getString(VoiceOverlayPrefs.KEY_APPEND_BUFFER, "").orEmpty()
            if (buf.isBlank()) {
                Toast.makeText(this, "누적된 텍스트가 없어요.", Toast.LENGTH_SHORT).show()
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("말로 AI 누적", buf))
                Toast.makeText(this, "누적 ${buf.length}자를 복사했어요.", Toast.LENGTH_SHORT).show()
            }
        })
        container.addView(actionButton("누적 텍스트 비우기 (새 노트 시작)") {
            contPrefs.edit().remove(VoiceOverlayPrefs.KEY_APPEND_BUFFER).apply()
            renderAppendStatus()
            Toast.makeText(this, "누적을 비웠어요. 다음 말하기부터 새로 쌓입니다.", Toast.LENGTH_SHORT).show()
        })
        // Experimental: wake word "하이 말로" (experimental, opt-in, default off)
        container.addView(subSectionTitle("실험: '하이 말로' 호출 대기"))
        container.addView(
            bodyText(
                "버튼을 누르지 않고 \"하이 말로\"라고 부르면 말하기 창이 열려요. " +
                    "내 목소리를 3번 등록해 기기 안에서만 비교하고, 음성은 저장·전송하지 않아요. " +
                    "켜 둔 동안 마이크가 계속 대기하므로 배터리를 더 쓰고, 1시간 뒤 자동으로 꺼져요."
            )
        )
        val wakeStatus = bodyText("")
        wakeStatusText = wakeStatus
        container.addView(wakeStatus)
        container.addView(actionButton("'하이 말로' 목소리 등록 (3번 말하기)") {
            startWakeEnrollment()
        })
        container.addView(Switch(this).apply {
            text = "'하이 말로' 호출 대기 켜기 (실험)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48)
            setPadding(0, dp(6), 0, dp(6))
            isChecked = contPrefs.getBoolean(VoiceOverlayPrefs.KEY_WAKEWORD_ENABLED, false)
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked && WakeWordStore.count(this@MainActivity) < 2) {
                    Toast.makeText(
                        this@MainActivity,
                        "먼저 '하이 말로' 목소리를 등록해 주세요.",
                        Toast.LENGTH_LONG
                    ).show()
                    setChecked(false)
                    return@setOnCheckedChangeListener
                }
                contPrefs.edit()
                    .putBoolean(VoiceOverlayPrefs.KEY_WAKEWORD_ENABLED, isChecked)
                    .putLong(
                        VoiceOverlayPrefs.KEY_WAKEWORD_ENABLED_AT_MS,
                        if (isChecked) System.currentTimeMillis() else 0L
                    )
                    .apply()
                sendBroadcast(
                    Intent(VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED).setPackage(packageName)
                )
                if (isChecked) {
                    // Make sure the overlay service (mic holder) is running.
                    sendOverlayAction(OverlayService.ACTION_SHOW_FAB)
                    Toast.makeText(
                        this@MainActivity,
                        "'하이 말로' 대기를 켰어요. 1시간 뒤 자동으로 꺼져요.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                renderWakeStatus()
            }
        })
        val sensitivityLabel = bodyText("")
        fun renderSensitivity() {
            val x100 = contPrefs.getInt(
                VoiceOverlayPrefs.KEY_WAKEWORD_SENSITIVITY,
                VoiceOverlayPrefs.DEFAULT_WAKEWORD_SENSITIVITY_X100
            )
            sensitivityLabel.text =
                "호출 민감도: ${x100 / 100.0} (높을수록 잘 열리고, 오작동도 늘어요)"
        }
        renderSensitivity()
        container.addView(sensitivityLabel)
        container.addView(SeekBar(this).apply {
            max = 95 // 1.05 .. 2.00 step 0.01
            progress = (
                contPrefs.getInt(
                    VoiceOverlayPrefs.KEY_WAKEWORD_SENSITIVITY,
                    VoiceOverlayPrefs.DEFAULT_WAKEWORD_SENSITIVITY_X100
                ) - 105
                ).coerceIn(0, 95)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                    contPrefs.edit()
                        .putInt(VoiceOverlayPrefs.KEY_WAKEWORD_SENSITIVITY, 105 + value)
                        .apply()
                    renderSensitivity()
                }
                override fun onStartTrackingTouch(bar: SeekBar?) = Unit
                override fun onStopTrackingTouch(bar: SeekBar?) {
                    sendBroadcast(
                        Intent(VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED).setPackage(packageName)
                    )
                }
            })
        })
        container.addView(subSectionTitle("실험: 말로 전송 명령"))
        container.addView(
            bodyText(
                "말하기 중에 \"뮤즈에게 전송\"이라고 말하면(앱 이름은 지정한 앱 기준) " +
                    "아이콘을 누르지 않아도 그 앱으로 바로 보내요. 내용은 명령 앞 문장까지만 보내고, " +
                    "\"전송해줘\"만 말하면 선택한 앱(없으면 첫 번째 앱)으로 보내요. " +
                    "보낸다는 건 복사 후 앱을 여는 것까지이고, 앱 안의 전송 버튼은 여전히 직접 눌러야 해요. " +
                    "내용 끝에 우연히 같은 말이 붙으면 명령으로 오인할 수 있으니, 불편하면 아래 스위치를 꺼 주세요."
            )
        )
        container.addView(Switch(this).apply {
            text = "'뮤즈에게 전송' 음성 명령 켜기 (실험)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            minHeight = dp(48)
            setPadding(0, dp(6), 0, dp(6))
            isChecked = contPrefs.getBoolean(
                VoiceOverlayPrefs.KEY_VOICE_SEND_COMMAND_ENABLED, true
            )
            setOnCheckedChangeListener { _, isChecked ->
                contPrefs.edit()
                    .putBoolean(VoiceOverlayPrefs.KEY_VOICE_SEND_COMMAND_ENABLED, isChecked)
                    .apply()
                Toast.makeText(
                    this@MainActivity,
                    if (isChecked) "음성 전송 명령을 켰어요. 말하기 중에 \"뮤즈에게 전송\"이라고 해 보세요."
                    else "음성 전송 명령을 껐어요. 아이콘을 눌러 보내면 돼요.",
                    Toast.LENGTH_LONG
                ).show()
            }
        })
        container.addView(actionButton("등록한 목소리 삭제") {
            WakeWordStore.delete(this)
            contPrefs.edit()
                .putBoolean(VoiceOverlayPrefs.KEY_WAKEWORD_ENABLED, false)
                .apply()
            sendBroadcast(
                Intent(VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED).setPackage(packageName)
            )
            renderWakeStatus()
            Toast.makeText(this, "등록한 목소리를 삭제했어요.", Toast.LENGTH_SHORT).show()
        })
        renderWakeStatus()

        container.addView(
            helperText("플로팅 버튼을 길게 누르면 숨겨지고, 가장자리 탭을 누르면 다시 불러옵니다. 알림에서도 숨기기/보이기를 할 수 있어요.")
        )
        container.addView(
            actionButton("말로 버튼 누른 것처럼 시작") {
                sendOverlayAction(OverlayService.ACTION_TRIGGER_FAB)
            }
        )
        container.addView(
            actionButton("플로팅 버튼 숨기기") {
                sendOverlayAction(OverlayService.ACTION_HIDE_FAB)
            }
        )
        container.addView(
            actionButton("플로팅 버튼 불러오기") {
                sendOverlayAction(OverlayService.ACTION_SHOW_FAB)
            }
        )
        container.addView(
            actionButton("오버레이 중지") {
                stopService(Intent(this, OverlayService::class.java))
                Toast.makeText(this, "오버레이 서비스를 중지했습니다.", Toast.LENGTH_SHORT).show()
            }
        )

        // Section 3: Target AI Apps (ordered, max 7)
        container.addView(sectionTitle("3. 보낼 AI 앱"))
        container.addView(bodyText("말하기 창에 이 순서로 나옵니다. 최대 7개."))

        selectedAppsSummaryText = statusText().apply {
            setTypeface(typeface, Typeface.BOLD)
        }
        container.addView(selectedAppsSummaryText)

        selectedAppsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(selectedAppsContainer)

        container.addView(subSectionTitle("추가할 수 있는 앱"))
        addableAppsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(addableAppsContainer)

        addInstalledAppButton = actionButton("설치된 앱에서 추가") {
            showInstalledAppPickerDialog(targetAppIdToLink = null)
        }
        container.addView(addInstalledAppButton)

        container.addView(
            actionButton("기본 6개 앱 목록으로 초기화") {
                selectedApps = TargetAppCatalog.defaultSelectedApps
                TargetAppRepository.saveSelectedApps(this, selectedApps)
                renderAppSections()
                Toast.makeText(this, "기본 앱 목록으로 초기화했습니다.", Toast.LENGTH_SHORT).show()
            }
        )

        scrollView.addView(container)
        return scrollView
    }

    private fun principleBanner(): TextView = TextView(this).apply {
        text = PRINCIPLE_NOTICE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor("#115E59"))
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor("#E6F4F1"))
            setStroke(dp(1), Color.parseColor("#0F766E"))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(8)
        }
    }

    private fun refreshAppSections() {
        cachedInstalledApps = TargetAppRepository.queryInstalledLauncherApps(packageManager)
        selectedApps = TargetAppRepository.loadSelectedApps(this)
        renderAppSections()
    }

    private fun renderAppSections() {
        val isAtLimit = selectedApps.size >= TargetAppListRules.MAX_SELECTED_APPS
        selectedAppsSummaryText.text = if (isAtLimit) {
            "선택됨 ${selectedApps.size} / ${TargetAppListRules.MAX_SELECTED_APPS}개 — 최대 7개에 도달해 추가할 수 없습니다."
        } else {
            "선택됨 ${selectedApps.size} / ${TargetAppListRules.MAX_SELECTED_APPS}개"
        }
        selectedAppsSummaryText.setTextColor(
            Color.parseColor(if (isAtLimit) "#B45309" else "#115E59")
        )

        selectedAppsContainer.removeAllViews()
        if (selectedApps.isEmpty()) {
            selectedAppsContainer.addView(
                helperText("선택된 앱이 없습니다. 아래에서 앱을 추가해 주세요.")
            )
        } else {
            selectedApps.forEachIndexed { index, app ->
                val resolved = TargetAppRepository.resolveEffectiveTarget(
                    packageManager,
                    app,
                    cachedInstalledApps
                )
                selectedAppsContainer.addView(buildSelectedAppRow(index, resolved))
            }
        }

        addableAppsContainer.removeAllViews()
        val addableCatalog = TargetAppRepository.getAddableCatalogApps(selectedApps)
        if (addableCatalog.isEmpty()) {
            addableAppsContainer.addView(
                helperText("기본 카탈로그 앱이 모두 선택되어 있습니다.")
            )
        } else {
            for (candidate in addableCatalog) {
                val resolved = TargetAppRepository.resolveEffectiveTarget(
                    packageManager,
                    candidate,
                    cachedInstalledApps
                )
                addableAppsContainer.addView(buildAddableCatalogRow(resolved, isAtLimit))
            }
        }

        addInstalledAppButton.isEnabled = !isAtLimit
        addInstalledAppButton.alpha = if (isAtLimit) 0.5f else 1f
    }

    private fun buildSelectedAppRow(index: Int, resolved: ResolvedTargetApp): LinearLayout {
        val app = resolved.app
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#F5F5F4"))
                setStroke(dp(1), Color.parseColor("#D6D3D1"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        row.addView(buildAppBadgeView(resolved))

        val infoColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginStart = dp(10)
                marginEnd = dp(6)
            }
        }

        infoColumn.addView(TextView(this).apply {
            text = "${index + 1}. ${app.displayName}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
        })

        infoColumn.addView(TextView(this).apply {
            text = describeResolutionStatus(resolved)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(
                Color.parseColor(if (resolved.isInstalled) "#0F766E" else "#B45309")
            )
        })
        row.addView(infoColumn)

        // Allow manual linking for unconfirmed-package entries (Muse, 피클, Claude Duet)
        if (app.packageName == null) {
            row.addView(compactRowButton(if (resolved.resolvedByLabel) "변경" else "연결", true) {
                showInstalledAppPickerDialog(targetAppIdToLink = app.id)
            })
        }

        row.addView(compactRowButton("▲", index > 0) {
            selectedApps = TargetAppListRules.moveUp(selectedApps, index)
            TargetAppRepository.saveSelectedApps(this, selectedApps)
            renderAppSections()
        })

        row.addView(compactRowButton("▼", index < selectedApps.lastIndex) {
            selectedApps = TargetAppListRules.moveDown(selectedApps, index)
            TargetAppRepository.saveSelectedApps(this, selectedApps)
            renderAppSections()
        })

        row.addView(compactRowButton("빼기", true) {
            selectedApps = TargetAppListRules.removeAt(selectedApps, index)
            TargetAppRepository.saveSelectedApps(this, selectedApps)
            renderAppSections()
        })

        return row
    }

    private fun buildAddableCatalogRow(
        resolved: ResolvedTargetApp,
        isAtLimit: Boolean
    ): LinearLayout {
        val app = resolved.app
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1), Color.parseColor("#E5E7EB"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        }

        row.addView(buildAppBadgeView(resolved))

        val infoColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            ).apply {
                marginStart = dp(10)
                marginEnd = dp(6)
            }
        }

        infoColumn.addView(TextView(this).apply {
            text = app.displayName
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
        })

        infoColumn.addView(TextView(this).apply {
            text = describeResolutionStatus(resolved)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor("#4B5563"))
        })
        row.addView(infoColumn)

        row.addView(compactRowButton("추가", !isAtLimit) {
            val updated = TargetAppListRules.addApp(selectedApps, app)
            if (updated.size == selectedApps.size) {
                Toast.makeText(
                    this,
                    "최대 ${TargetAppListRules.MAX_SELECTED_APPS}개까지만 추가할 수 있습니다.",
                    Toast.LENGTH_SHORT
                ).show()
                return@compactRowButton
            }
            selectedApps = updated
            TargetAppRepository.saveSelectedApps(this, selectedApps)
            renderAppSections()
        })

        return row
    }

    /**
     * Lists installed launcher apps (`ACTION_MAIN` + `CATEGORY_LAUNCHER`).
     * - When [targetAppIdToLink] is null: adds the chosen app to the selected list (up to 7).
     * - When [targetAppIdToLink] is non-null: binds the chosen package to that unlinked slot.
     */
    private fun showInstalledAppPickerDialog(targetAppIdToLink: String?) {
        if (targetAppIdToLink == null &&
            selectedApps.size >= TargetAppListRules.MAX_SELECTED_APPS
        ) {
            Toast.makeText(
                this,
                "최대 ${TargetAppListRules.MAX_SELECTED_APPS}개에 도달했습니다.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        cachedInstalledApps = TargetAppRepository.queryInstalledLauncherApps(packageManager)
        val candidates = if (targetAppIdToLink == null) {
            val selectedPkgs = selectedApps.mapNotNull { it.packageName }.toSet()
            cachedInstalledApps.filter { it.packageName !in selectedPkgs }
        } else {
            cachedInstalledApps
        }

        if (candidates.isEmpty()) {
            Toast.makeText(this, "표시할 설치된 앱이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        val dialogTitle = if (targetAppIdToLink == null) {
            "설치된 앱에서 추가"
        } else {
            "연결할 설치된 앱 선택"
        }

        // v9: show the actual installed-app icon next to each candidate,
        // rendered through the same AppIconRenderer path (size/mask/scale)
        // as the settings list and fan overlay, so an app looks identical
        // before and after adding it. (Before: text-only list, no icons.)
        val iconPx = dp(AppIconRenderer.LIST_ICON_DP)
        val listView = ListView(this)
        listView.adapter = object : BaseAdapter() {
            override fun getCount(): Int = candidates.size
            override fun getItem(position: Int): InstalledLauncherApp = candidates[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val candidate = candidates[position]
                val row: LinearLayout
                val iconView: ImageView
                val labelView: TextView
                val pkgView: TextView
                if (convertView is LinearLayout && convertView.tag is Array<*>) {
                    row = convertView
                    @Suppress("UNCHECKED_CAST")
                    val holder = row.tag as Array<View>
                    iconView = holder[0] as ImageView
                    labelView = holder[1] as TextView
                    pkgView = holder[2] as TextView
                } else {
                    iconView = ImageView(this@MainActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(iconPx, iconPx)
                        scaleType = ImageView.ScaleType.FIT_XY
                    }
                    labelView = TextView(this@MainActivity).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                        setTypeface(typeface, Typeface.BOLD)
                        maxLines = 1
                    }
                    pkgView = TextView(this@MainActivity).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setTextColor(Color.parseColor("#6B7280"))
                        maxLines = 1
                    }
                    val column = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                        ).apply { marginStart = dp(12) }
                        addView(labelView)
                        addView(pkgView)
                    }
                    row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(56)
                        setPadding(dp(16), dp(8), dp(16), dp(8))
                        addView(iconView)
                        addView(column)
                        tag = arrayOf<View>(iconView, labelView, pkgView)
                    }
                }
                val bitmap = AppIconRenderer.loadIconBitmapOrNull(
                    packageManager, candidate.packageName, iconPx
                )
                if (bitmap != null) {
                    iconView.setImageBitmap(bitmap)
                    iconView.background = null
                } else {
                    iconView.setImageDrawable(null)
                    iconView.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = iconPx * AppIconRenderer.CORNER_RADIUS_RATIO
                        setColor(safeParseColor(
                            TargetAppCatalog.colorForPackage(candidate.packageName)
                        ))
                    }
                }
                iconView.contentDescription = candidate.label
                labelView.text = candidate.label
                pkgView.text = candidate.packageName
                return row
            }
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(dialogTitle)
            .setView(listView)
            .setNegativeButton("취소", null)
            .create()
        listView.setOnItemClickListener { _, _, which, _ ->
            val chosen = candidates[which]
            dialog.dismiss()
            if (targetAppIdToLink == null) {
                val newApp = TargetAppRepository.fromInstalledApp(chosen)
                val updated = TargetAppListRules.addApp(selectedApps, newApp)
                if (updated.size > selectedApps.size) {
                    selectedApps = updated
                    TargetAppRepository.saveSelectedApps(this, selectedApps)
                    renderAppSections()
                    Toast.makeText(this, "${chosen.label} 앱을 추가했습니다.", Toast.LENGTH_SHORT).show()
                }
            } else {
                selectedApps = TargetAppListRules.linkPackage(
                    selectedApps,
                    targetAppIdToLink,
                    chosen.packageName
                )
                TargetAppRepository.saveSelectedApps(this, selectedApps)
                renderAppSections()
                Toast.makeText(
                    this,
                    "${chosen.label} (${chosen.packageName})에 연결했습니다.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        dialog.show()
    }

    /**
     * App icon badge used by both the selected list and addable catalog.
     * Same size (LIST_ICON_DP), same AppIconRenderer bitmap (launcher scale +
     * rounded mask) as the installed-app picker and fan overlay (v9).
     */
    private fun buildAppBadgeView(resolved: ResolvedTargetApp): View {
        val sizePx = dp(AppIconRenderer.LIST_ICON_DP)
        val bitmap = AppIconRenderer.loadIconBitmapOrNull(
            packageManager,
            resolved.resolvedPackageName,
            sizePx
        )
        if (bitmap != null) {
            return ImageView(this).apply {
                setImageBitmap(bitmap)
                scaleType = ImageView.ScaleType.FIT_XY
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
                contentDescription = resolved.app.displayName
            }
        }
        return TextView(this).apply {
            text = resolved.app.initials
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = sizePx * AppIconRenderer.CORNER_RADIUS_RATIO
                setColor(safeParseColor(resolved.app.accentColorHex))
            }
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            contentDescription = resolved.app.displayName
        }
    }

    private fun describeResolutionStatus(resolved: ResolvedTargetApp): String {
        val pkg = resolved.resolvedPackageName
        return when {
            pkg == null -> "미연결 — 설치된 앱 연결 필요"
            resolved.resolvedByLabel -> "라벨 자동 연결 · $pkg"
            resolved.isInstalled -> "설치됨 · $pkg"
            else -> "미설치 · $pkg"
        }
    }

    private fun compactRowButton(label: String, enabled: Boolean, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.4f
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minWidth = dp(40)
            minimumWidth = dp(40)
            minHeight = dp(38)
            minimumHeight = dp(38)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(4)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun maybeAutoCheckUpdate() {
        val prefs = getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(VoiceOverlayPrefs.KEY_AUTO_UPDATE_CHECK, true)) return
        val last = prefs.getLong(VoiceOverlayPrefs.KEY_LAST_UPDATE_CHECK_MS, 0L)
        if (System.currentTimeMillis() - last < UpdateChecker.AUTO_CHECK_INTERVAL_MS) return
        checkUpdate(manual = false)
    }

    private fun checkUpdate(manual: Boolean) {
        val prefs = getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        // v0.5.4 (N7): KEY_LAST_UPDATE_CHECK_MS is saved only on success
        // (below), so a network failure does not suppress checks for a day.
        if (manual) updateStatusText.text = "GitHub Releases에서 최신 버전을 확인 중…"
        val current = UpdateChecker.currentVersionName(this)
        Thread {
            val result = UpdateChecker.checkLatest(current)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result != null) {
                    prefs.edit()
                        .putLong(VoiceOverlayPrefs.KEY_LAST_UPDATE_CHECK_MS, System.currentTimeMillis())
                        .apply()
                }
                when {
                    result == null -> if (manual) {
                        updateStatusText.text = "업데이트 확인에 실패했어요. 네트워크를 확인해 주세요."
                    }
                    result.isNewer -> {
                        updateStatusText.text = "새 버전 ${result.latestTag}이(가) 있어요. 현재 $current."
                        AlertDialog.Builder(this)
                            .setTitle("새 버전 ${result.latestTag}")
                            .setMessage("말로 AI 새 버전이 GitHub Releases에 올라왔어요. 다운로드 페이지로 이동할까요? 설치는 직접 하셔야 합니다.")
                            .setPositiveButton("받으러 가기") { _, _ ->
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(result.releaseUrl)))
                                } catch (_: Exception) {
                                    Toast.makeText(this, UpdateChecker.RELEASES_URL, Toast.LENGTH_LONG).show()
                                }
                            }
                            .setNegativeButton("나중에", null)
                            .show()
                    }
                    manual -> updateStatusText.text = "최신 버전입니다. (현재 $current, 최신 ${result.latestTag})"
                }
            }
        }.start()
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun requestRuntimePermissions() {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissions(permissions.toTypedArray(), REQUEST_RUNTIME_PERMISSIONS)
    }

    private fun loadSavedSettings() {
        // Settings are read live by OverlayService; nothing to preload.
    }


    private fun renderWakeStatus() {
        val view = wakeStatusText ?: return
        val prefs = getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val count = WakeWordStore.count(this)
        val enabled = prefs.getBoolean(VoiceOverlayPrefs.KEY_WAKEWORD_ENABLED, false)
        val lastDist = prefs.getInt(VoiceOverlayPrefs.KEY_WAKEWORD_LAST_DISTANCE, -1)
        val lastThr = prefs.getInt(VoiceOverlayPrefs.KEY_WAKEWORD_LAST_THRESHOLD, -1)
        val detects = prefs.getInt(VoiceOverlayPrefs.KEY_WAKEWORD_DETECT_COUNT, 0)
        view.text = buildString {
            append("등록된 목소리: ${count}개")
            append(if (enabled) " · 호출 대기 켜짐" else " · 호출 대기 꺼짐")
            if (lastDist >= 0 && lastThr >= 0) {
                append("\n최근 판정 거리 ${lastDist / 1000.0} / 기준 ${lastThr / 1000.0}")
                append(" (거리 < 기준이면 열려요) · 누적 호출 ${detects}회")
            }
        }
    }

    /**
     * Enroll "하이 말로" three times. Each capture is one VAD segment;
     * only MFCC templates are kept (raw audio dropped immediately).
     * The overlay wake listener is paused via broadcast so the two
     * AudioRecord users never fight over the mic.
     */
    private fun startWakeEnrollment() {
        if (wakeEnrolling) return
        if (!hasAudioPermission()) {
            Toast.makeText(this, "마이크 권한을 먼저 허용해 주세요.", Toast.LENGTH_LONG).show()
            requestRuntimePermissions()
            return
        }
        wakeEnrolling = true
        val collected = mutableListOf<WakeWordEngine.Template>()
        fun captureNext() {
            val step = collected.size + 1
            runOnUiThread {
                Toast.makeText(
                    this,
                    "${step}/3: '하이 말로'라고 말해 주세요.",
                    Toast.LENGTH_LONG
                ).show()
            }
            val segmenter = WakeWordSegmenter(
                oneShot = true,
                timeoutMs = 8_000L,
                onSegment = { pcm ->
                    val template = WakeWordEngine.extract(pcm)
                    if (template == null) {
                        runOnUiThread {
                            Toast.makeText(
                                this,
                                "너무 짧거나 작게 들렸어요. 다시 등록해 주세요.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        wakeEnrolling = false
                        sendBroadcast(
                            Intent(VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED)
                                .setPackage(packageName)
                        )
                        return@WakeWordSegmenter
                    }
                    collected.add(template)
                    if (collected.size < 3) {
                        // poc5: this runs on the old segmenter thread;
                        // let its AudioRecord release before opening
                        // the next capture, or the mic open can fail.
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed({ captureNext() }, 400L)
                    } else {
                        val ok = WakeWordStore.save(this, collected)
                        wakeEnrolling = false
                        runOnUiThread {
                            renderWakeStatus()
                            Toast.makeText(
                                this,
                                if (ok) "등록 완료! 이제 호출 대기를 켜 보세요."
                                else "등록 저장에 실패했어요.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        sendBroadcast(
                            Intent(VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED)
                                .setPackage(packageName)
                        )
                    }
                },
                onTimeout = {
                    wakeEnrolling = false
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            "음성이 안 들렸어요. 조용한 곳에서 다시 등록해 주세요.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    sendBroadcast(
                        Intent(VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED).setPackage(packageName)
                    )
                },
                onError = { message ->
                    wakeEnrolling = false
                    runOnUiThread {
                        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    }
                }
            )
            wakeEnrollSegmenter = segmenter
            if (!segmenter.start()) {
                wakeEnrolling = false
                Toast.makeText(
                    this,
                    "마이크를 열 수 없어요. 다른 녹음/통화를 끝내고 다시 해 주세요.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        // Pause the service-side listener first, then capture.
        sendBroadcast(
            Intent(VoiceOverlayPrefs.ACTION_WAKEWORD_CHANGED)
                .setPackage(packageName)
                .putExtra("pause_for_enroll", true)
        )
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
            { captureNext() }, 500L
        )
    }

    private fun sendOverlayAction(action: String) {
        if (!Settings.canDrawOverlays(this) || !hasAudioPermission()) {
            Toast.makeText(this, "먼저 오버레이/마이크 권한을 허용해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        startForegroundService(Intent(this, OverlayService::class.java).setAction(action))
    }

    private fun startOverlayService() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "먼저 '다른 앱 위에 표시' 권한을 허용해 주세요.", Toast.LENGTH_LONG).show()
            openOverlayPermissionSettings()
            return
        }
        if (!hasAudioPermission()) {
            Toast.makeText(this, "먼저 마이크(RECORD_AUDIO) 권한을 허용해 주세요.", Toast.LENGTH_LONG).show()
            requestRuntimePermissions()
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(
                this,
                "이 기기에서 SpeechRecognizer 서비스를 찾을 수 없습니다.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        // v0.5.4 (N6): without POST_NOTIFICATIONS (Android 13+) the FGS
        // notification is hidden, so its 숨기기/보이기 action is unusable.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasNotificationPermission()
        ) {
            Toast.makeText(
                this,
                "알림을 허용해야 숨김/보이기 버튼을 쓸 수 있어요.",
                Toast.LENGTH_LONG
            ).show()
        }

        // Explicit start must always bring the 말로 button back, even if
        // it was hidden (long-press) before an update killed the service.
        val serviceIntent = Intent(this, OverlayService::class.java)
            .setAction(OverlayService.ACTION_SHOW_FAB)
        startForegroundService(serviceIntent)
        Toast.makeText(this, "말로 버튼을 띄웠습니다.", Toast.LENGTH_SHORT).show()
    }

    private fun refreshStatus() {
        val overlayGranted = Settings.canDrawOverlays(this)
        val audioGranted = hasAudioPermission()
        val notificationGranted = hasNotificationPermission()
        val recognizerAvailable = SpeechRecognizer.isRecognitionAvailable(this)

        overlayStatusText.text =
            "• 다른 앱 위에 표시 (SYSTEM_ALERT_WINDOW): ${if (overlayGranted) "허용됨" else "미허용"}"
        audioStatusText.text =
            "• 마이크 권한 (RECORD_AUDIO): ${if (audioGranted) "허용됨" else "미허용"}"
        notificationStatusText.text =
            "• 알림 권한 (POST_NOTIFICATIONS): ${if (notificationGranted) "허용됨" else "미허용 (Android 13+ 권장)"}"
        recognizerStatusText.text =
            "• 기기 음성 인식 서비스 (SpeechRecognizer): ${if (recognizerAvailable) "사용 가능" else "사용 불가"}"

    }

    private fun hasAudioPermission(): Boolean {
return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return true
        }
return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private fun safeParseColor(hex: String): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: IllegalArgumentException) {
            Color.parseColor("#0F766E")
        }
    }

    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(18), 0, dp(6))
    }

    private fun subSectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(14), 0, dp(4))
    }

    private fun bodyText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(0, 0, 0, dp(8))
    }

    private fun helperText(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(Color.parseColor("#4B5563"))
        setPadding(0, dp(2), 0, dp(8))
    }

    private fun statusText(): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(0, dp(3), 0, dp(3))
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        minHeight = dp(48)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(8)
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
        private const val REQUEST_RUNTIME_PERMISSIONS = 1001
        const val PRINCIPLE_NOTICE =
            "전송은 AI 앱에서 직접 누르세요. 이 앱은 대신 누르지 않습니다."
    }
}
