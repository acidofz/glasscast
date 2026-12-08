package uz.waree.glasscast

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import androidx.core.content.ContextCompat
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.StreamState
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.pedro.common.ConnectChecker
import com.pedro.encoder.input.sources.audio.MicrophoneSource
import com.pedro.library.rtmp.RtmpStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class GlassesState { OFF, CONNECTING, WAITING_VIDEO, STREAMING, PAUSED }
enum class LiveState { OFFLINE, CONNECTING, LIVE, RECONNECTING }

/**
 * Owns the glasses session and the RTMP stream for the whole app process,
 * so the stream survives the activity being closed (the foreground service keeps us alive).
 */
object StreamController : ConnectChecker {

    private const val TAG = "GlassCast"
    private const val NO_DEVICE_HINT =
        "Приложение не видит очки. Смотри строку диагностики под заголовком"

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val videoSource = GlassesVideoSource()
    private lateinit var rtmp: RtmpStream
    private val converter = I420Converter()

    private var session: DeviceSession? = null
    private var camera: Camera? = null
    private var sessionJobs = mutableListOf<Job>()

    private var prepared: Pair<Quality, Boolean>? = null
    private var glassesMicOn = false

    private val _glasses = MutableStateFlow(GlassesState.OFF)
    val glasses = _glasses.asStateFlow()

    private val _live = MutableStateFlow(LiveState.OFFLINE)
    val live = _live.asStateFlow()

    private val _bitrate = MutableStateFlow(0L)
    val bitrate = _bitrate.asStateFlow()

    /** elapsedRealtime when we went live, 0 when offline. */
    private val _liveSince = MutableStateFlow(0L)
    val liveSince = _liveSince.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages = _messages.asSharedFlow()

    private val _datReady = MutableStateFlow(false)
    val datReady = _datReady.asStateFlow()

    /** Starts the Meta DAT SDK. Call only after BLUETOOTH_CONNECT is granted. */
    fun initDat() {
        if (_datReady.value) return
        Wearables.initialize(app)
            .onSuccess { _datReady.value = true }
            .onFailure { error, _ -> say("Не удалось запустить SDK очков: ${error.description}") }
    }

    /** Set when the glasses report that their on-glasses DAT app must be updated. */
    private val _needsGlassesAppUpdate = MutableStateFlow(false)
    val needsGlassesAppUpdate = _needsGlassesAppUpdate.asStateFlow()

    fun init(context: Context) {
        app = context.applicationContext
        rtmp = RtmpStream(app, this, videoSource, MicrophoneSource())
        rtmp.getStreamClient().setReTries(10)
    }

    private fun say(msg: String) {
        Log.i(TAG, msg)
        _messages.tryEmit(msg)
    }

    // ---------------------------------------------------------------- encoder / preview

    /** (Re)prepares encoders for the given quality/orientation. Only possible while idle. */
    fun ensurePrepared(quality: Quality, landscape: Boolean): Boolean {
        videoSource.landscape = landscape
        if (prepared == quality to landscape) return true
        if (rtmp.isStreaming) return false
        if (rtmp.isOnPreview) rtmp.stopPreview()
        val ok = try {
            rtmp.prepareVideo(
                width = quality.width(landscape),
                height = quality.height(landscape),
                bitrate = quality.bitrate,
                fps = quality.fps,
                iFrameInterval = 2,
                rotation = 0,
            ) && rtmp.prepareAudio(44100, true, 128_000)
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "prepare failed", e)
            false
        }
        prepared = if (ok) quality to landscape else null
        if (ok) {
            // Keep the GL preview at the stream's own size so nothing gets squeezed.
            runCatching { rtmp.getGlInterface().setPreviewResolution(quality.width(landscape), quality.height(landscape)) }
        }
        if (!ok) say("Телефон не поддерживает такие настройки видео")
        return ok
    }

    fun startPreview(view: SurfaceView, quality: Quality, landscape: Boolean) {
        if (!ensurePrepared(quality, landscape)) return
        if (!rtmp.isOnPreview) rtmp.startPreview(view)
    }

    fun stopPreview() {
        if (rtmp.isOnPreview) rtmp.stopPreview()
    }

    // ---------------------------------------------------------------- glasses

    fun connectGlasses(quality: Quality) {
        if (session != null || _glasses.value == GlassesState.CONNECTING) return
        if (!_datReady.value) {
            say("SDK очков не запущен: разреши Bluetooth и перезапусти приложение")
            return
        }
        _glasses.value = GlassesState.CONNECTING
        scope.launch {
            // Right after start the SDK may not have discovered the glasses yet: wait a little.
            val found = withTimeoutOrNull(10_000) { Wearables.devices.first { it.isNotEmpty() } }
            if (found == null) {
                _glasses.value = GlassesState.OFF
                say(NO_DEVICE_HINT)
                return@launch
            }
            Wearables.createSession(AutoDeviceSelector()).fold(
                onSuccess = { s ->
                    session = s
                    sessionJobs += scope.launch {
                        s.errors.collect { error ->
                            if (error.toString().contains("UPDATE_REQUIRED")) _needsGlassesAppUpdate.value = true
                            say("Очки: ${error.description}")
                        }
                    }
                    sessionJobs += scope.launch {
                        s.state.collect { state ->
                            Log.i(TAG, "session state $state")
                            if (state == DeviceSessionState.STARTED && camera == null) attachCamera(s, quality)
                        }
                    }
                    s.start()
                },
                onFailure = { error, _ ->
                    _glasses.value = GlassesState.OFF
                    val d = error.description
                    if (error.toString().contains("UPDATE_REQUIRED")) _needsGlassesAppUpdate.value = true
                    say(if (d.contains("eligible", ignoreCase = true)) NO_DEVICE_HINT else "Не удалось подключиться к очкам: $d")
                },
            )
        }
    }

    private fun attachCamera(s: DeviceSession, quality: Quality) {
        s.addCamera(StreamConfiguration(videoQuality = quality.glasses, frameRate = quality.fps)).fold(
            onSuccess = { cam ->
                camera = cam
                _glasses.value = GlassesState.WAITING_VIDEO
                sessionJobs += scope.launch {
                    cam.stream.state.collect { st ->
                        _glasses.value = when (st) {
                            StreamState.STREAMING -> GlassesState.STREAMING
                            StreamState.PAUSED -> GlassesState.PAUSED
                            StreamState.STOPPED, StreamState.CLOSED -> GlassesState.OFF
                            else -> GlassesState.WAITING_VIDEO
                        }
                    }
                }
                sessionJobs += CoroutineScope(Dispatchers.Default).launch {
                    cam.stream.videoStream.collect { f ->
                        if (f.isCompressed) return@collect
                        converter.convert(f.buffer, f.width, f.height)?.let { videoSource.frame = it }
                    }
                }
                cam.stream.start().onFailure { error, _ -> say("Видео с очков: ${error.description}") }
            },
            onFailure = { error, _ -> say("Камера очков: ${error.description}") },
        )
    }

    fun disconnectGlasses() {
        sessionJobs.forEach { it.cancel() }
        sessionJobs.clear()
        runCatching { camera?.stop() }
        runCatching { session?.stop() }
        camera = null
        session = null
        videoSource.frame = null
        _glasses.value = GlassesState.OFF
    }

    // ---------------------------------------------------------------- live

    fun goLive(url: String, quality: Quality, landscape: Boolean, glassesMic: Boolean) {
        if (rtmp.isStreaming) return
        if (!ensurePrepared(quality, landscape)) return
        setGlassesMic(glassesMic)
        ContextCompat.startForegroundService(app, Intent(app, StreamService::class.java))
        _live.value = LiveState.CONNECTING
        rtmp.startStream(url)
    }

    fun stopLive() {
        if (rtmp.isStreaming) rtmp.stopStream()
        _live.value = LiveState.OFFLINE
        _liveSince.value = 0L
        _bitrate.value = 0L
        setGlassesMic(false)
        if (session == null) app.stopService(Intent(app, StreamService::class.java))
    }

    val isLive: Boolean get() = rtmp.isStreaming

    /** Routes recording through the glasses' Bluetooth mic (call-quality audio) or back to the phone mic. */
    private fun setGlassesMic(on: Boolean) {
        if (on == glassesMicOn) return
        val am = app.getSystemService(AudioManager::class.java)
        try {
            if (on) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val bt = am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    if (bt == null) {
                        say("Микрофон очков не найден, пишу с телефона")
                        return
                    }
                    am.setCommunicationDevice(bt)
                } else {
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    am.isBluetoothScoOn = true
                }
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                rtmp.changeAudioSource(MicrophoneSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION))
            } else {
                rtmp.changeAudioSource(MicrophoneSource())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
                else {
                    @Suppress("DEPRECATION")
                    am.stopBluetoothSco()
                }
                am.mode = AudioManager.MODE_NORMAL
            }
            glassesMicOn = on
        } catch (e: Exception) {
            Log.e(TAG, "mic switch failed", e)
            say("Не получилось переключить микрофон")
        }
    }

    // ---------------------------------------------------------------- ConnectChecker

    override fun onConnectionStarted(url: String) {
        scope.launch { _live.value = LiveState.CONNECTING }
    }

    override fun onConnectionSuccess() {
        scope.launch {
            _live.value = LiveState.LIVE
            if (_liveSince.value == 0L) _liveSince.value = SystemClock.elapsedRealtime()
        }
    }

    override fun onConnectionFailed(reason: String) {
        scope.launch {
            if (rtmp.getStreamClient().reTry(5000, reason)) {
                _live.value = LiveState.RECONNECTING
                say("Связь потеряна, переподключаюсь…")
            } else {
                stopLive()
                say("Не удалось выйти в эфир: $reason")
            }
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        _bitrate.value = bitrate
    }

    override fun onDisconnect() {
        scope.launch {
            if (_live.value != LiveState.RECONNECTING) {
                _live.value = LiveState.OFFLINE
                _liveSince.value = 0L
            }
        }
    }

    override fun onAuthError() {
        scope.launch {
            stopLive()
            say("Сервер отклонил ключ трансляции")
        }
    }

    override fun onAuthSuccess() {}
}
