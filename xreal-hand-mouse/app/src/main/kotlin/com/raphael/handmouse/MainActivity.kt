package com.raphael.handmouse

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.PowerManager
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.raphael.handmouse.capture.GlassesConnection
import com.raphael.handmouse.overlay.DexDisplayMonitor
import com.raphael.handmouse.service.EyeCaptureService
import com.raphael.handmouse.service.HandMouseAccessibilityService
import com.raphael.handmouse.tracking.HandPoint
import com.raphael.handmouse.tracking.HandTracker
import com.raphael.handmouse.tracking.PinchDetector
import com.raphael.handmouse.ui.HandOverlayView
import com.raphael.handmouse.util.Prefs

class MainActivity : AppCompatActivity(), EyeCaptureService.StateListener, EyeCaptureService.TrackingListener {

    companion object {
        private const val HANDSHAKE_WARNING_SECONDS = 10
        private const val ACTION_MAIN_USB_PERMISSION = "com.raphael.handmouse.MAIN_USB_PERMISSION"
    }

    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var accessibilityDot: View
    private lateinit var countdownText: TextView
    private lateinit var logText: TextView
    private lateinit var btnGrantPermissions: Button
    private lateinit var btnStartCapture: Button
    private lateinit var setupCard: View
    private lateinit var setupOnetimeNote: View
    private lateinit var setupCompleteLabel: View
    private lateinit var btnToggleSetup: Button
    private lateinit var previewImage: ImageView
    private lateinit var handOverlay: HandOverlayView
    private lateinit var btnTogglePreview: Button
    private lateinit var previewCard: View
    private lateinit var accessibilityStatusText: TextView
    private lateinit var btnOpenAccessibilitySettings: Button
    private lateinit var dexDisplayStatusText: TextView
    private lateinit var voiceLangGroup: RadioGroup
    private lateinit var gesturesCard: View
    private lateinit var btnToggleGestures: Button
    private lateinit var voiceCommandsCard: View
    private lateinit var btnToggleVoiceCommands: Button
    private lateinit var voiceCommandsText: TextView

    private lateinit var btnBatteryAppSettings: Button
    private lateinit var btnBatteryBackgroundUsage: Button
    private lateinit var btnBatteryDeviceSettings: Button

    private val debugPinchDetector = PinchDetector()
    private lateinit var prefs: Prefs
    private var countdownTimer: CountDownTimer? = null
    private lateinit var dexDisplayMonitor: DexDisplayMonitor

    private val requestCameraPermission =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            appendLog(if (granted) "Permissão CAMERA concedida" else "Permissão CAMERA negada")
            updatePermissionsButtonState()
        }

    private val requestNotificationsPermission =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            appendLog(if (granted) "Permissão de notificações concedida" else "Permissão de notificações negada")
            updatePermissionsButtonState()
        }

    private val requestRecordAudioPermission =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { granted ->
            appendLog(if (granted) "Permissão de microfone concedida" else "Permissão de microfone negada")
            if (granted) EyeCaptureService.getInstance()?.refreshForegroundServiceTypes()
            updatePermissionsButtonState()
        }

    private val usbAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
                appendLog("USB attached — escaneando óculos...")
                onGlassesAttached()
            }
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_MAIN_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            if (granted) {
                appendLog("Permissão USB dos óculos concedida — iniciando captura")
                startCaptureService()
            } else {
                appendLog("Permissão USB dos óculos negada — toque em iniciar pra tentar de novo")
                btnStartCapture.isEnabled = true
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        accessibilityDot = findViewById(R.id.accessibilityDot)
        countdownText = findViewById(R.id.countdownText)
        logText = findViewById(R.id.logText)
        logText.movementMethod = ScrollingMovementMethod()
        btnGrantPermissions = findViewById(R.id.btnGrantPermissions)
        btnStartCapture = findViewById(R.id.btnStartCapture)
        setupCard = findViewById(R.id.setupCard)
        setupOnetimeNote = findViewById(R.id.setupOnetimeNote)
        setupCompleteLabel = findViewById(R.id.setupCompleteLabel)
        btnToggleSetup = findViewById(R.id.btnToggleSetup)
        previewImage = findViewById(R.id.previewImage)
        handOverlay = findViewById(R.id.handOverlay)
        accessibilityStatusText = findViewById(R.id.accessibilityStatusText)
        btnOpenAccessibilitySettings = findViewById(R.id.btnOpenAccessibilitySettings)
        dexDisplayStatusText = findViewById(R.id.dexDisplayStatusText)
        voiceLangGroup = findViewById(R.id.voiceLangGroup)
        gesturesCard = findViewById(R.id.gesturesCard)
        btnToggleGestures = findViewById(R.id.btnToggleGestures)
        voiceCommandsCard = findViewById(R.id.voiceCommandsCard)
        btnToggleVoiceCommands = findViewById(R.id.btnToggleVoiceCommands)
        voiceCommandsText = findViewById(R.id.voiceCommandsText)
        btnTogglePreview = findViewById(R.id.btnTogglePreview)
        previewCard = findViewById(R.id.previewCard)
        btnBatteryAppSettings = findViewById(R.id.btnBatteryAppSettings)
        btnBatteryBackgroundUsage = findViewById(R.id.btnBatteryBackgroundUsage)
        btnBatteryDeviceSettings = findViewById(R.id.btnBatteryDeviceSettings)

        prefs = Prefs(this)

        appendLog(getString(R.string.usb_prompt_warning))

        btnGrantPermissions.setOnClickListener { runPermissionWizard() }
        btnStartCapture.setOnClickListener { startCapture() }
        btnToggleSetup.setOnClickListener {
            prefs.setupSectionExpanded = !prefs.setupSectionExpanded
            applySetupSectionState()
        }
        btnTogglePreview.setOnClickListener { setPreviewVisible(!prefs.previewVisible) }

        // 기존 Open Accessibility Settings 버튼을 블랙박스 즉시 저장 버튼으로 전환
        btnOpenAccessibilitySettings.text = "지금 블랙박스 저장 (Save 3-Min Replay)"
        btnOpenAccessibilitySettings.setOnClickListener {
            triggerManualSave("화면 저장 버튼")
        }
        statusText.setOnClickListener {
            triggerManualSave("상단 상태바 터치")
        }

        btnToggleGestures.setOnClickListener { setGesturesVisible(!prefs.gesturesVisible) }
        setGesturesVisible(prefs.gesturesVisible)

        btnToggleVoiceCommands.setOnClickListener { setVoiceCommandsVisible(!prefs.voiceCommandsVisible) }
        setVoiceCommandsVisible(prefs.voiceCommandsVisible)
        updateVoiceCommandsText()

        val checkedId = when (prefs.voiceLanguage) {
            "pt-BR" -> R.id.voiceLangPt
            "en-US" -> R.id.voiceLangEn
            else -> R.id.voiceLangSystem
        }
        voiceLangGroup.check(checkedId)
        voiceLangGroup.setOnCheckedChangeListener { _, id ->
            prefs.voiceLanguage = when (id) {
                R.id.voiceLangPt -> "pt-BR"
                R.id.voiceLangEn -> "en-US"
                else -> com.raphael.handmouse.util.Prefs.VOICE_LANGUAGE_SYSTEM
            }
            updateVoiceCommandsText()
        }

        btnBatteryAppSettings.setOnClickListener {
            runBestEffortIntent(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
        }
        btnBatteryBackgroundUsage.setOnClickListener {
            runBestEffortIntent(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        btnBatteryDeviceSettings.setOnClickListener {
            runBestEffortIntent(Intent(Intent.ACTION_POWER_USAGE_SUMMARY))
        }

        dexDisplayMonitor = DexDisplayMonitor(this).apply {
            listener = DexDisplayMonitor.Listener { display -> updateDexDisplayStatus(display) }
        }

        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        val permFilter = IntentFilter(ACTION_MAIN_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbAttachReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(usbPermissionReceiver, permFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(usbAttachReceiver, filter)
            registerReceiver(usbPermissionReceiver, permFilter)
        }

        updatePermissionsButtonState()
        applySetupSectionState()
    }

    private fun triggerManualSave(source: String) {
        val service = EyeCaptureService.getInstance()
        if (service != null) {
            service.saveReplayNow(source)
        } else {
            Toast.makeText(this, "블랙박스 서비스가 아직 실행되지 않았습니다.", Toast.LENGTH_SHORT).show()
            appendLog("[$source] 서비스 미실행 상태")
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val keyName = KeyEvent.keyCodeToString(event.keyCode)
            appendLog("키 입력 감지: keyCode=${event.keyCode} ($keyName)")
            if (event.keyCode != KeyEvent.KEYCODE_BACK &&
                event.keyCode != KeyEvent.KEYCODE_HOME &&
                event.keyCode != KeyEvent.KEYCODE_APP_SWITCH
            ) {
                triggerManualSave("물리 버튼($keyName)")
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        EyeCaptureService.stateListener = this
        EyeCaptureService.getInstance()?.let { service ->
            onStateChanged(service.state, "Estado atual (sincronizado ao abrir)")
        }
        setPreviewVisible(prefs.previewVisible)
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            appendLog("Iniciado por USB_DEVICE_ATTACHED")
            onGlassesAttached()
        } else {
            maybeResumeCapture()
        }
        dexDisplayMonitor.start()
        updateAccessibilityStatus()
    }

    private fun maybeResumeCapture() {
        if (!prefs.captureActive || !allWizardPermissionsGranted()) return
        val service = EyeCaptureService.getInstance()
        if (service == null) {
            appendLog("Captura desejada mas serviço parado — retomando")
            ensureUsbPermissionThenStart()
            return
        }
        when (service.state) {
            EyeCaptureService.PipelineState.IDLE, EyeCaptureService.PipelineState.ERROR -> {
                appendLog("Captura parada (${service.state}) — retomando")
                ensureUsbPermissionThenStart()
            }
            else -> {}
        }
    }

    override fun onPause() {
        super.onPause()
        EyeCaptureService.stateListener = null
        EyeCaptureService.getInstance()?.removeTrackingListener(this)
        EyeCaptureService.getInstance()?.previewFramesEnabled = false
        dexDisplayMonitor.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(usbAttachReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(usbPermissionReceiver) } catch (_: Exception) {}
        countdownTimer?.cancel()
    }

    private fun updateAccessibilityStatus() {
        val active = HandMouseAccessibilityService.instance != null
        accessibilityStatusText.text = "아래 버튼을 누르면 최근 최대 3분 영상이 갤러리(Movies/XrealReplay)에 저장됩니다."
        tintDot(accessibilityDot, if (active) R.color.hm_accent else R.color.hm_warning)
    }

    private fun tintDot(dot: View, colorRes: Int) {
        dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
    }

    private fun updateDexDisplayStatus(display: android.view.Display?) {
        dexDisplayStatusText.text = if (display == null) {
            getString(R.string.dex_display_status_none)
        } else {
            val mode = display.mode
            "Display do DeX: id=${display.displayId} \"${display.name}\" ${mode.physicalWidth}x${mode.physicalHeight}"
        }
    }

    private fun runPermissionWizard() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationsPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        requestBatteryExemption()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestRecordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        updatePermissionsButtonState()
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            appendLog("Solicitando isenção de otimização de bateria...")
            runBestEffortIntent(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            })
        }
    }

    private fun runBestEffortIntent(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            appendLog("Não foi possível abrir a tela de configurações: ${e.message}")
        }
    }

    private fun allWizardPermissionsGranted(): Boolean {
        val cameraOk = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        val notifOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return cameraOk && notifOk
    }

    private fun updatePermissionsButtonState() {
        val ready = allWizardPermissionsGranted()
        btnStartCapture.isEnabled = ready
        val pipelineState = EyeCaptureService.getInstance()?.state
        if (ready && (pipelineState == null || pipelineState == EyeCaptureService.PipelineState.IDLE)) {
            statusText.text = getString(R.string.status_permissions_ready)
        }
    }

    private fun applySetupSectionState() {
        val expanded = prefs.setupSectionExpanded
        setupCard.visibility = if (expanded) View.VISIBLE else View.GONE
        btnToggleSetup.text = getString(if (expanded) R.string.btn_preview_hide else R.string.btn_preview_show)
        setupCompleteLabel.visibility = if (prefs.setupCompleted) View.VISIBLE else View.GONE
        setupOnetimeNote.visibility = if (prefs.setupCompleted) View.GONE else View.VISIBLE
    }

    private fun startCapture() {
        ensureUsbPermissionThenStart()
    }

    private fun ensureUsbPermissionThenStart() {
        val usb = getSystemService(Context.USB_SERVICE) as UsbManager
        val glasses: UsbDevice? = usb.deviceList.values.firstOrNull { it.vendorId == GlassesConnection.XREAL_VID }
        if (glasses == null) {
            appendLog("Nenhum óculos XREAL no USB — conecte o cabo e tente de novo")
            return
        }
        if (!usb.hasPermission(glasses)) {
            appendLog("Solicitando permissão USB dos óculos (pré-requisito do serviço)...")
            btnStartCapture.isEnabled = false
            val intent = Intent(ACTION_MAIN_USB_PERMISSION).apply { setPackage(packageName) }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            usb.requestPermission(glasses, PendingIntent.getBroadcast(this, 3, intent, flags))
            return
        }
        startCaptureService()
    }

    private fun startCaptureService() {
        appendLog("Iniciando EyeCaptureService...")
        EyeCaptureService.start(this)
        EyeCaptureService.stateListener = this
        if (prefs.previewVisible) {
            EyeCaptureService.getInstance()?.previewFramesEnabled = true
            EyeCaptureService.getInstance()?.addTrackingListener(this)
        }
        btnStartCapture.isEnabled = false
    }

    private fun onGlassesAttached() {
        val service = EyeCaptureService.getInstance()
        if (service != null) {
            service.retryScan()
        } else if (prefs.captureActive && allWizardPermissionsGranted()) {
            ensureUsbPermissionThenStart()
        }
    }

    private fun setPreviewVisible(visible: Boolean) {
        prefs.previewVisible = visible
        previewCard.visibility = if (visible) View.VISIBLE else View.GONE
        btnTogglePreview.text =
            getString(if (visible) R.string.btn_preview_hide else R.string.btn_preview_show)
        val service = EyeCaptureService.getInstance() ?: return
        service.previewFramesEnabled = visible
        if (visible) service.addTrackingListener(this) else service.removeTrackingListener(this)
    }

    private fun setGesturesVisible(visible: Boolean) {
        prefs.gesturesVisible = visible
        gesturesCard.visibility = if (visible) View.VISIBLE else View.GONE
        btnToggleGestures.text =
            getString(if (visible) R.string.btn_preview_hide else R.string.btn_preview_show)
    }

    private fun setVoiceCommandsVisible(visible: Boolean) {
        prefs.voiceCommandsVisible = visible
        voiceCommandsCard.visibility = if (visible) View.VISIBLE else View.GONE
        btnToggleVoiceCommands.text =
            getString(if (visible) R.string.btn_preview_hide else R.string.btn_preview_show)
    }

    private fun updateVoiceCommandsText() {
        voiceCommandsText.text = getString(
            when (prefs.voiceLanguage) {
                "pt-BR" -> R.string.voice_commands_list_pt
                "en-US" -> R.string.voice_commands_list_en
                else -> R.string.voice_commands_list_system
            }
        )
    }

    override fun onStateChanged(state: EyeCaptureService.PipelineState, message: String) {
        statusText.text = "[$state] $message"
        appendLog(message)

        tintDot(statusDot, when (state) {
            EyeCaptureService.PipelineState.STREAMING -> R.color.hm_accent
            EyeCaptureService.PipelineState.ERROR -> R.color.hm_error
            else -> R.color.hm_warning
        })

        if (state == EyeCaptureService.PipelineState.STREAMING && !prefs.setupCompleted && allWizardPermissionsGranted()) {
            prefs.setupCompleted = true
            prefs.setupSectionExpanded = false
            applySetupSectionState()
        }

        when (state) {
            EyeCaptureService.PipelineState.CAMERA_ENABLING,
            EyeCaptureService.PipelineState.REQUESTING_CAMERA_PERMISSION -> startHandshakeCountdown()
            EyeCaptureService.PipelineState.STREAMING,
            EyeCaptureService.PipelineState.ERROR -> stopHandshakeCountdown()
            else -> {}
        }
    }

    override fun onLog(message: String) {
        appendLog(message)
    }

    private fun startHandshakeCountdown() {
        countdownTimer?.cancel()
        countdownTimer = object : CountDownTimer(HANDSHAKE_WARNING_SECONDS * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                countdownText.text = getString(R.string.countdown_accept_usb_prompt, millisUntilFinished / 1000)
            }

            override fun onFinish() {
                countdownText.text = ""
            }
        }.start()
    }

    private fun stopHandshakeCountdown() {
        countdownTimer?.cancel()
        countdownText.text = ""
    }

    override fun onFrameConverted(bitmap: Bitmap, conversionMs: Double) {
        previewImage.setImageBitmap(bitmap)
        lastConversionMs = conversionMs
    }

    override fun onHandResult(result: HandTracker.Result) {
        val points = result.landmarks.map { HandPoint(it.x(), it.y(), it.z()) }
        val pinchEvent = debugPinchDetector.update(points)
        if (pinchEvent != null) {
            appendLog("Pinch: $pinchEvent")
        }

        val metrics = HandOverlayView.Metrics(
            inferenceFps = result.inferenceFps,
            endToEndLatencyMs = result.latencyMs,
            conversionMs = lastConversionMs,
        )
        handOverlay.update(result.landmarks, debugPinchDetector.isPinched, metrics)
    }

    override fun onHandLost() {
        debugPinchDetector.reset()
        handOverlay.clearHand()
    }

    override fun onTrackingError(message: String) {
        appendLog("Erro de tracking: $message")
    }

    private var lastConversionMs: Double = 0.0

    private fun appendLog(message: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        logText.append("[$time] $message\n")
    }
}
