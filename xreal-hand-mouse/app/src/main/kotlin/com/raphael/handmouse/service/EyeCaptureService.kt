package com.raphael.handmouse.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.raphael.handmouse.MainActivity
import com.raphael.handmouse.R
import com.raphael.handmouse.capture.GlassesConnection
import com.raphael.handmouse.capture.HevcNal
import com.raphael.handmouse.capture.UvcCameraHelper
import com.raphael.handmouse.replay.H265CircularBuffer
import com.raphael.handmouse.tracking.HandTracker
import com.raphael.handmouse.util.CameraScanRetryPolicy
import com.raphael.handmouse.util.Prefs
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class EyeCaptureService : Service() {

    companion object {
        private const val TAG = "EyeCaptureService"
        private const val NOTIF_CHANNEL_ID = "eye_capture"
        private const val NOTIF_CHANNEL_ID_USB_DETACHED = "usb_detached"
        private const val NOTIF_ID = 1
        private const val NOTIF_ID_SAVED = 2
        private const val NOTIF_ID_USB_DETACHED = 3
        private const val ACTION_CAMERA_USB_PERMISSION = "com.raphael.handmouse.CAMERA_USB_PERMISSION"
        const val ACTION_SAVE_REPLAY = "com.raphael.handmouse.ACTION_SAVE_REPLAY"
        private const val CAMERA_SCAN_RETRY_DELAY_MS = 2000L
        private const val DETACH_NOTIFY_GRACE_MS = 5000L
        private const val MAX_STREAM_RESTART_ATTEMPTS = 6
        private const val STREAM_RESTART_DELAY_MS = 1500L
        private const val DEAD_STREAMS_FORCE_RECONFIGURE = 3
        private const val GLASSES_POLL_INTERVAL_MS = 10_000L
        private const val STREAM_ERROR_RETRY_DELAY_MS = 15_000L
        private const val SOFT_RESTART_SETTLE_MS = 400L
        private const val STREAM_STABLE_FRAME_COUNT = 90

        @Volatile
        private var instance: EyeCaptureService? = null

        fun getInstance(): EyeCaptureService? = instance

        @Volatile
        var stateListener: StateListener? = null

        fun start(context: Context) {
            if (!isGlassesReady(context)) {
                Log.w(TAG, "start(): XREAL USB 권한 대기 중")
                return
            }
            Prefs(context).captureActive = true
            val intent = Intent(context, EyeCaptureService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun isGlassesAttached(context: Context): Boolean {
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            return usb.deviceList.values.any { it.vendorId == GlassesConnection.XREAL_VID }
        }

        fun isGlassesReady(context: Context): Boolean {
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            return usb.deviceList.values.any {
                it.vendorId == GlassesConnection.XREAL_VID && usb.hasPermission(it)
            }
        }

        fun stop(context: Context) {
            Prefs(context).captureActive = false
            context.stopService(Intent(context, EyeCaptureService::class.java))
        }
    }

    enum class PipelineState {
        IDLE, CONNECTING_HID, CAMERA_ENABLING, FINDING_CAMERA, REQUESTING_CAMERA_PERMISSION, STREAMING, ERROR
    }

    interface StateListener {
        fun onStateChanged(state: PipelineState, message: String)
        fun onLog(message: String)
    }

    interface TrackingListener {
        fun onFrameConverted(bitmap: Bitmap, conversionMs: Double)
        fun onHandResult(result: HandTracker.Result)
        fun onHandLost()
        fun onTrackingError(message: String)
    }

    var state: PipelineState = PipelineState.IDLE
        private set

    @Volatile
    var previewFramesEnabled = false

    private val trackingListeners = CopyOnWriteArraySet<TrackingListener>()

    fun addTrackingListener(listener: TrackingListener) {
        trackingListeners.add(listener)
    }

    fun removeTrackingListener(listener: TrackingListener) {
        trackingListeners.remove(listener)
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var controlThread: android.os.HandlerThread
    private lateinit var controlHandler: Handler
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var glassesConnection: GlassesConnection
    private lateinit var uvcCameraHelper: UvcCameraHelper

    private val replayBuffer = H265CircularBuffer()
    private val hevcNal = HevcNal()
    private val saveExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "ReplayMp4Saver") }
    private val isSaving = AtomicBoolean(false)

    private var pendingCameraDevice: android.hardware.usb.UsbDevice? = null
    private var pipelineActive = false
    private var streamRestartAttempts = 0

    @Volatile
    private var framesSinceStreamStart = 0

    @Volatile
    private var consecutiveDeadStreams = 0

    private val streamRestartRunnable = Runnable { startPipeline(freshBudget = false) }
    private var reconnectNudgeSent = false

    private val glassesPresencePoll = object : Runnable {
        override fun run() {
            if (!pipelineActive && Prefs(this@EyeCaptureService).captureActive) {
                when {
                    isGlassesReady(this@EyeCaptureService) -> {
                        log("안경 재연결 감지 — 블랙박스 버퍼링 자동 재개")
                        reconnectNudgeSent = false
                        startPipeline()
                    }
                    isGlassesAttached(this@EyeCaptureService) -> {
                        if (!reconnectNudgeSent) {
                            reconnectNudgeSent = true
                            notifyDisconnected()
                        }
                    }
                    else -> reconnectNudgeSent = false
                }
            }
            controlHandler.postDelayed(this, GLASSES_POLL_INTERVAL_MS)
        }
    }

    private val findCameraRunnable = Runnable { findAndStartCamera() }
    private var cameraScanAttempts = 0

    private val cameraPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != ACTION_CAMERA_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            controlHandler.post {
                val device = pendingCameraDevice
                pendingCameraDevice = null
                if (granted && device != null) {
                    uvcCameraHelper.startStream(device)
                } else {
                    setState(PipelineState.ERROR, "카메라 USB 권한이 거부되었습니다")
                }
            }
        }
    }

    private fun usbDeviceFrom(intent: Intent): android.hardware.usb.UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, android.hardware.usb.UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    private val detachNotifyRunnable = Runnable {
        if (!isGlassesAttached(this)) {
            setState(PipelineState.IDLE, "XREAL 안경 연결 해제됨")
            notifyDisconnected()
        }
    }

    private val usbDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            if (usbDeviceFrom(intent)?.vendorId != GlassesConnection.XREAL_VID) return
            controlHandler.post {
                stopPipeline()
                controlHandler.removeCallbacks(detachNotifyRunnable)
                controlHandler.postDelayed(detachNotifyRunnable, DETACH_NOTIFY_GRACE_MS)
            }
        }
    }

    private val usbAttachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
            if (usbDeviceFrom(intent)?.vendorId != GlassesConnection.XREAL_VID) return
            controlHandler.post {
                controlHandler.removeCallbacks(detachNotifyRunnable)
                NotificationManagerCompat.from(this@EyeCaptureService).cancel(NOTIF_ID_USB_DETACHED)
                if (!pipelineActive) startPipeline() else glassesConnection.scanForGlasses()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()

        controlThread = android.os.HandlerThread("PipelineControl").apply { start() }
        controlHandler = Handler(controlThread.looper)

        glassesConnection = GlassesConnection(this)
        glassesConnection.listener = glassesListener

        uvcCameraHelper = UvcCameraHelper(this)
        uvcCameraHelper.listener = uvcListener

        val filter = IntentFilter(ACTION_CAMERA_USB_PERMISSION)
        val usbDetachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        val usbAttachFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(cameraPermissionReceiver, filter, Context.RECEIVER_EXPORTED)
            registerReceiver(usbDetachReceiver, usbDetachFilter, Context.RECEIVER_EXPORTED)
            registerReceiver(usbAttachReceiver, usbAttachFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(cameraPermissionReceiver, filter)
            registerReceiver(usbDetachReceiver, usbDetachFilter)
            registerReceiver(usbAttachReceiver, usbAttachFilter)
        }

        controlHandler.postDelayed(glassesPresencePoll, GLASSES_POLL_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SAVE_REPLAY) {
            saveReplayNow("상단 알림창 버튼")
            return START_STICKY
        }
        try {
            startForeground(
                NOTIF_ID,
                buildNotification("XREAL 3분 블랙박스 대기 중..."),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground 실패: ${e.message}")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        acquireWakeLock()
        controlHandler.post { startPipeline() }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        controlHandler.post { stopPipeline(); glassesConnection.shutdown() }
        controlThread.quitSafely()
        saveExecutor.shutdown()
        runCatching { unregisterReceiver(cameraPermissionReceiver) }
        runCatching { unregisterReceiver(usbDetachReceiver) }
        runCatching { unregisterReceiver(usbAttachReceiver) }
        releaseWakeLock()
        instance = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun retryScan() {
        controlHandler.post {
            if (!pipelineActive) startPipeline() else glassesConnection.scanForGlasses()
        }
    }

    fun refreshForegroundServiceTypes() {}

    fun saveReplayNow(triggerSource: String = "수동 저장") {
        if (!isSaving.compareAndSet(false, true)) {
            showToast("이미 블랙박스 영상을 MP4로 변환 중입니다...")
            log("이미 블랙박스 영상 저장 중입니다...")
            return
        }
        val bufferedSec = replayBuffer.getBufferedSeconds()
        showToast("[$triggerSource] 최근 ${bufferedSec}초 영상 저장 시작 (잠시 대기)...")
        log("[$triggerSource] 최근 ${bufferedSec}초 블랙박스 영상 저장 시작...")

        saveExecutor.execute {
            try {
                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val fileName = "XREAL_Replay_$timestamp.mp4"
                val tempFile = File(cacheDir, fileName)

                val muxed = replayBuffer.dumpToMp4(tempFile)
                if (!muxed || !tempFile.exists() || tempFile.length() == 0L) {
                    showToast("저장 실패: 버퍼에 영상이 아직 부족합니다.")
                    log("저장 실패: 버퍼에 아직 충분한 영상 프레임이 쌓이지 않았습니다.")
                    tempFile.delete()
                    return@execute
                }

                val savedUri = exportToGallery(tempFile, fileName)
                tempFile.delete()

                if (savedUri != null) {
                    showToast("저장 완료! 갤러리 Movies/XrealReplay/$fileName")
                    log("저장 완료! 갤러리 Movies/XrealReplay/$fileName (${bufferedSec}초)")
                    notifySaved(fileName, bufferedSec)
                } else {
                    showToast("갤러리(MediaStore) 파일 기록 실패")
                    log("갤러리(MediaStore) 파일 기록 실패")
                }
            } catch (e: Exception) {
                showToast("영상 저장 오류: ${e.message}")
                log("영상 저장 중 오류: ${e.message}")
            } finally {
                isSaving.set(false)
            }
        }
    }

    private fun showToast(msg: String) {
        handler.post {
            Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun exportToGallery(sourceFile: File, displayName: String): android.net.Uri? {
        val resolver = contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/XrealReplay")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }

    private fun startPipeline(freshBudget: Boolean = true) {
        if (pipelineActive) return
        pipelineActive = true
        cameraScanAttempts = 0
        framesSinceStreamStart = 0
        reconnectNudgeSent = false
        if (freshBudget) streamRestartAttempts = 0

        setState(PipelineState.CONNECTING_HID, "XREAL 안경 연결 중...")
        glassesConnection.start()
    }

    private fun stopPipeline() {
        if (!pipelineActive) return
        pipelineActive = false

        controlHandler.removeCallbacks(findCameraRunnable)
        controlHandler.removeCallbacks(streamRestartRunnable)

        uvcCameraHelper.stopStream()
        glassesConnection.stop()
    }

    private fun setState(newState: PipelineState, message: String) {
        state = newState
        Log.d(TAG, "[$newState] $message")
        handler.post { stateListener?.onStateChanged(newState, message) }
    }

    private fun log(message: String) {
        Log.d(TAG, message)
        handler.post { stateListener?.onLog(message) }
    }

    private val glassesListener = object : GlassesConnection.Listener {
        override fun onConnected(deviceName: String) {
            setState(PipelineState.CAMERA_ENABLING, "연결됨: $deviceName — Eye 카메라 활성화 중...")
            val force = consecutiveDeadStreams >= DEAD_STREAMS_FORCE_RECONFIGURE
            if (force) {
                log("연속 스트림 중단 감지 — USB 강제 재구성 실행")
                consecutiveDeadStreams = 0
            }
            glassesConnection.enableEyeCamera(forceReconfigure = force)
        }

        override fun onDisconnected() {
            setState(PipelineState.IDLE, "연결 해제됨")
        }

        override fun onError(message: String) {
            setState(PipelineState.ERROR, message)
        }

        override fun onLog(message: String) {
            log(message)
        }

        override fun onCameraEnabled() {
            log("카메라 활성화 완료 — UVC 스트림 탐색 중...")
            controlHandler.post { findAndStartCamera() }
        }
    }

    private fun findAndStartCamera() {
        if (!pipelineActive) return
        setState(PipelineState.FINDING_CAMERA, "Eye 카메라 인터페이스 탐색 중...")
        val device = uvcCameraHelper.findCamera()
        if (device == null) {
            cameraScanAttempts++
            if (CameraScanRetryPolicy.shouldRetry(cameraScanAttempts)) {
                controlHandler.postDelayed(findCameraRunnable, CAMERA_SCAN_RETRY_DELAY_MS)
            } else {
                setState(PipelineState.ERROR, "Eye 카메라를 찾지 못했습니다. USB 케이블을 확인하세요.")
            }
            return
        }

        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        if (usbManager.hasPermission(device)) {
            uvcCameraHelper.startStream(device)
        } else {
            setState(PipelineState.REQUESTING_CAMERA_PERMISSION, "카메라 USB 권한 요청 중 (2/2)...")
            pendingCameraDevice = device
            val permIntent = Intent(ACTION_CAMERA_USB_PERMISSION).apply { setPackage(packageName) }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            usbManager.requestPermission(device, PendingIntent.getBroadcast(this, 1, permIntent, flags))
        }
    }

    private val uvcListener = object : UvcCameraHelper.Listener {
        override fun onCameraFound(description: String) {
            log(description)
        }

        override fun onStreamStarted() {
            framesSinceStreamStart = 0
            val modeName = if (uvcCameraHelper.activeFormatSubtype == 0x06) "MJPEG" else "HEVC"
            setState(PipelineState.STREAMING, "3분 블랙박스 녹화 중 ($modeName 무디코딩 버퍼링)")
            updateMainNotification("XREAL 3분 블랙박스 작동 중 ($modeName)")
        }

        override fun onStreamStopped() {
            setState(PipelineState.IDLE, "스트림 중지됨")
        }

        override fun onError(message: String) {
            setState(PipelineState.ERROR, message)
        }

        override fun onStreamStalled() {
            controlHandler.post {
                if (!pipelineActive) return@post

                if (framesSinceStreamStart < STREAM_STABLE_FRAME_COUNT) {
                    consecutiveDeadStreams++
                } else {
                    consecutiveDeadStreams = 0
                }

                if (streamRestartAttempts >= MAX_STREAM_RESTART_ATTEMPTS) {
                    setState(
                        PipelineState.ERROR,
                        "카메라 스트림 응답 없음 — ${STREAM_ERROR_RETRY_DELAY_MS / 1000}초 후 자동 재시도합니다."
                    )
                    stopPipeline()
                    controlHandler.removeCallbacks(streamRestartRunnable)
                    controlHandler.postDelayed(streamRestartRunnable, STREAM_ERROR_RETRY_DELAY_MS)
                    return@post
                }
                streamRestartAttempts++

                if (framesSinceStreamStart >= STREAM_STABLE_FRAME_COUNT) {
                    log("스트림 일시 정지 — 소프트 재연결 ($streamRestartAttempts/$MAX_STREAM_RESTART_ATTEMPTS)")
                    uvcCameraHelper.stopStream()
                    setState(PipelineState.CAMERA_ENABLING, "카메라 스트림 재연결 중...")
                    controlHandler.removeCallbacks(findCameraRunnable)
                    controlHandler.postDelayed(findCameraRunnable, SOFT_RESTART_SETTLE_MS)
                    return@post
                }

                log("프레임 수신 지연 — 카메라 재활성화 ($streamRestartAttempts/$MAX_STREAM_RESTART_ATTEMPTS)")
                stopPipeline()
                controlHandler.removeCallbacks(streamRestartRunnable)
                controlHandler.postDelayed(streamRestartRunnable, STREAM_RESTART_DELAY_MS)
            }
        }

        override fun onLog(message: String) {
            log(message)
        }

        override fun onFrameReceived(data: ByteArray) {
            if (framesSinceStreamStart < STREAM_STABLE_FRAME_COUNT) {
                framesSinceStreamStart++
                if (framesSinceStreamStart >= STREAM_STABLE_FRAME_COUNT) streamRestartAttempts = 0
            }

            val ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L
            if (uvcCameraHelper.activeFormatSubtype == 0x06) {
                replayBuffer.pushMjpegFrame(data, ptsUs)
            } else {
                replayBuffer.pushHevcAccessUnit(data, hevcNal, ptsUs)
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:capture").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    getString(R.string.notif_channel_capture),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIF_CHANNEL_ID_USB_DETACHED,
                    getString(R.string.notif_channel_usb_detached),
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val saveIntent = Intent(this, EyeCaptureService::class.java).apply {
            action = ACTION_SAVE_REPLAY
        }
        val savePendingIntent = PendingIntent.getService(
            this, 10, saveIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            .setContentTitle("XREAL 3분 블랙박스")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_save, "지금 3분 저장", savePendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateMainNotification(text: String) {
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun notifySaved(fileName: String, seconds: Int) {
        val notif = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID_USB_DETACHED)
            .setContentTitle("XREAL 블랙박스 저장 완료 (${seconds}초)")
            .setContentText("갤러리 Movies/XrealReplay/$fileName")
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setAutoCancel(true)
            .build()
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIF_ID_SAVED, notif)
        }
    }

    private fun notifyDisconnected() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 2, intent, flags)

        val notification = NotificationCompat.Builder(this, NOTIF_CHANNEL_ID_USB_DETACHED)
            .setContentTitle(getString(R.string.notif_usb_detached_title))
            .setContentText(getString(R.string.notif_usb_detached_text))
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setFullScreenIntent(pendingIntent, true)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()

        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIF_ID_USB_DETACHED, notification)
        }
    }
}
