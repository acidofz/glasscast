package uz.waree.glasscast

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import com.meta.wearable.dat.core.types.Device
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import uz.waree.glasscast.databinding.ActivityMainBinding

class MainActivity : ComponentActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var settings: Settings
    private val c = StreamController

    private val androidPerms = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.any { !it }) toast("Без разрешений на микрофон и Bluetooth стрим не заработает")
        startDatIfAllowed()
    }

    private fun hasBluetooth() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun startDatIfAllowed() {
        if (hasBluetooth()) c.initDat()
    }

    private val glassesCameraPerm = registerForActivityResult(Wearables.RequestPermissionContract()) { result ->
        result.onSuccess { status ->
            if (status == PermissionStatus.Granted) c.connectGlasses(settings.quality)
            else toast("Доступ к камере очков не выдан")
        }.onFailure { error, _ -> toast("Разрешение очков: ${error.description}") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        settings = Settings(this)

        askAndroidPermissions()
        bindControls()
        bindPreview()
        observe()
    }

    // ------------------------------------------------------------ permissions

    private fun askAndroidPermissions() {
        val need = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) androidPerms.launch(need.toTypedArray()) else startDatIfAllowed()
    }

    // ------------------------------------------------------------ controls

    private fun bindControls() {
        val platformSegs = mapOf(Platform.TWITCH to b.segTwitch, Platform.YOUTUBE to b.segYoutube, Platform.CUSTOM to b.segCustom)
        val qualitySegs = mapOf(Quality.HIGH to b.segHigh, Quality.MEDIUM to b.segMed, Quality.LOW to b.segLow)

        fun renderPlatform() {
            val p = settings.platform
            platformSegs.forEach { (k, v) -> seg(v, k == p) }
            b.etKey.hint = if (p == Platform.CUSTOM) "rtmp://сервер/app/ключ" else "Ключ трансляции ${p.label}"
            b.etKey.setText(settings.key(p))
        }
        fun renderOptions() {
            qualitySegs.forEach { (k, v) -> seg(v, k == settings.quality) }
            seg(b.segPortrait, !settings.landscape)
            seg(b.segLandscape, settings.landscape)
            seg(b.segMicPhone, !settings.glassesMic)
            seg(b.segMicGlasses, settings.glassesMic)
        }

        platformSegs.forEach { (k, v) ->
            v.setOnClickListener { if (!c.isLive) { settings.platform = k; renderPlatform() } else busy() }
        }
        qualitySegs.forEach { (k, v) ->
            v.setOnClickListener {
                if (c.isLive) return@setOnClickListener busy()
                settings.quality = k
                renderOptions()
                restartPreview()
                if (c.glasses.value != GlassesState.OFF) {
                    // The glasses stream quality is fixed per session: reconnect with the new one.
                    c.disconnectGlasses()
                    connectGlasses()
                }
            }
        }
        b.segPortrait.setOnClickListener { setLandscape(false); renderOptions() }
        b.segLandscape.setOnClickListener { setLandscape(true); renderOptions() }
        b.segMicPhone.setOnClickListener { if (!c.isLive) { settings.glassesMic = false; renderOptions() } else busy() }
        b.segMicGlasses.setOnClickListener { if (!c.isLive) { settings.glassesMic = true; renderOptions() } else busy() }

        b.etKey.doAfterTextChanged { settings.setKey(settings.platform, it?.toString().orEmpty()) }

        b.btnGlasses.setOnClickListener {
            if (c.glasses.value == GlassesState.OFF) connectGlasses() else c.disconnectGlasses()
        }
        b.btnGlasses.setOnLongClickListener {
            if (!c.datReady.value) return@setOnLongClickListener true
            c.disconnectGlasses()
            Wearables.startUnregistration(this)
            toast("Отвязываю очки. Потом нажми «Подключить очки», чтобы привязать заново")
            true
        }
        b.tvDiag.setOnClickListener {
            if (!c.datReady.value) return@setOnClickListener
            when {
                c.needsGlassesAppUpdate.value -> Wearables.openDATGlassesAppUpdate(this)
                diagNeedsFirmware -> Wearables.openFirmwareUpdate(this)
            }
        }
        b.btnLive.setOnClickListener {
            if (c.isLive || c.live.value != LiveState.OFFLINE) {
                c.stopLive()
                return@setOnClickListener
            }
            val key = settings.key(settings.platform).trim()
            if (key.isEmpty()) return@setOnClickListener toast("Вставь ключ трансляции")
            if (settings.platform == Platform.CUSTOM && !key.startsWith("rtmp")) return@setOnClickListener toast("Адрес должен начинаться с rtmp:// или rtmps://")
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                askAndroidPermissions()
                return@setOnClickListener
            }
            c.goLive(settings.platform.url(key), settings.quality, settings.landscape, settings.glassesMic)
        }

        renderPlatform()
        renderOptions()
    }

    private fun setLandscape(v: Boolean) {
        if (c.isLive) return busy()
        settings.landscape = v
        restartPreview()
    }

    private fun connectGlasses() {
        if (!c.datReady.value) {
            if (!hasBluetooth()) askAndroidPermissions() else c.initDat()
            if (!c.datReady.value) return
        }
        lifecycleScope.launch {
            if (Wearables.registrationState.value != RegistrationState.REGISTERED) {
                toast("Открываю Meta AI, чтобы привязать очки")
                Wearables.startRegistration(this@MainActivity)
                return@launch
            }
            Wearables.checkPermissionStatus(Permission.CAMERA)
                .onSuccess { status ->
                    if (status == PermissionStatus.Granted) c.connectGlasses(settings.quality)
                    else glassesCameraPerm.launch(Permission.CAMERA)
                }
                .onFailure { _, _ -> glassesCameraPerm.launch(Permission.CAMERA) }
        }
    }

    private fun seg(v: TextView, on: Boolean) {
        v.setBackgroundResource(if (on) R.drawable.bg_seg_on else R.drawable.bg_seg_off)
        v.setTextColor(getColor(if (on) android.R.color.white else R.color.muted))
    }

    private fun busy() = toast("Сначала останови эфир")

    // ------------------------------------------------------------ preview

    private var surfaceReady = false

    private fun bindPreview() {
        b.preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                c.startPreview(b.preview, settings.quality, settings.landscape)
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                c.stopPreview()
            }
        })
        b.previewBox.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPreview() }
    }

    /** Keep the preview at the stream's aspect ratio inside the box. */
    private fun fitPreview() {
        val q = settings.quality
        val aw = q.width(settings.landscape).toFloat()
        val ah = q.height(settings.landscape).toFloat()
        val bw = b.previewBox.width.toFloat()
        val bh = b.previewBox.height.toFloat()
        if (bw <= 0 || bh <= 0) return
        val s = minOf(bw / aw, bh / ah)
        val lp = b.preview.layoutParams
        val w = (aw * s).toInt()
        val h = (ah * s).toInt()
        if (lp.width != w || lp.height != h) {
            lp.width = w
            lp.height = h
            b.preview.layoutParams = lp
        }
    }

    private fun restartPreview() {
        fitPreview()
        if (!surfaceReady) return
        c.stopPreview()
        c.startPreview(b.preview, settings.quality, settings.landscape)
    }

    // ------------------------------------------------------------ state

    private fun observe() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { c.messages.collect { toast(it) } }
                launch { c.datReady.first { it }; observeDiagnostics() }
                launch {
                    c.datReady.first { it }
                    combine(c.glasses, Wearables.registrationState) { g, r -> g to r }.collect { (g, r) ->
                        val (text, color) = when {
                            r != RegistrationState.REGISTERED -> "Очки не привязаны" to R.color.muted
                            g == GlassesState.OFF -> "Очки: нет" to R.color.muted
                            g == GlassesState.CONNECTING -> "Подключаю…" to R.color.warn
                            g == GlassesState.WAITING_VIDEO -> "Ждём видео…" to R.color.warn
                            g == GlassesState.PAUSED -> "Пауза на очках" to R.color.warn
                            else -> "Очки ●" to R.color.good
                        }
                        b.tvGlasses.text = text
                        b.tvGlasses.setTextColor(getColor(color))
                        b.btnGlasses.text = if (g == GlassesState.OFF) "Подключить очки" else "Отключить очки"
                        b.tvHint.visibility = if (g == GlassesState.STREAMING) View.GONE else View.VISIBLE
                        b.tvHint.text = when (g) {
                            GlassesState.OFF -> "Подключи очки,\nчтобы увидеть картинку"
                            GlassesState.PAUSED -> "Очки поставили видео на паузу.\nКоснись дужки, чтобы продолжить"
                            else -> "Ждём картинку с очков…"
                        }
                    }
                }
                launch {
                    c.live.collect { st ->
                        b.btnLive.text = when (st) {
                            LiveState.OFFLINE -> "В эфир"
                            LiveState.CONNECTING -> "Подключаюсь…"
                            LiveState.LIVE -> "Стоп"
                            LiveState.RECONNECTING -> "Переподключаюсь…"
                        }
                        b.btnLive.setBackgroundResource(
                            if (st == LiveState.OFFLINE) R.drawable.bg_btn_primary else R.drawable.bg_btn_live,
                        )
                        b.tvLive.setTextColor(getColor(if (st == LiveState.LIVE) R.color.live else R.color.muted))
                        if (st == LiveState.OFFLINE) {
                            b.tvLive.text = "Офлайн"
                            b.tvStats.visibility = View.GONE
                        }
                    }
                }
                launch {
                    while (true) {
                        val since = c.liveSince.value
                        if (since > 0 && c.live.value != LiveState.OFFLINE) {
                            val s = (SystemClock.elapsedRealtime() - since) / 1000
                            val time = "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60)
                            b.tvLive.text = if (c.live.value == LiveState.LIVE) "● LIVE $time" else "⟳ $time"
                            val mbps = c.bitrate.value / 1_000_000.0
                            b.tvStats.text = "%s · %.1f Мбит/с".format(settings.quality.label, mbps)
                            b.tvStats.visibility = View.VISIBLE
                        }
                        delay(1000)
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ diagnostics

    private var diagNeedsFirmware = false

    /** One line that says what the SDK sees: registration, devices, link and compatibility. */
    private suspend fun observeDiagnostics(): Unit = coroutineScope {
        val meta = mutableMapOf<Any, Device>()
        val jobs = mutableMapOf<Any, Job>()
        fun render(reg: Any?, count: Int) {
            val d = meta.values.firstOrNull()
            val link = d?.linkState?.toString()
            val compat = d?.compatibility?.toString()
            diagNeedsFirmware = compat?.contains("UPDATE") == true
            val parts = mutableListOf("привязка: ${reg ?: "?"}", "очков видно: $count")
            if (d != null) {
                parts += "${d.name}: $link"
                parts += "совместимость: $compat"
            }
            var text = parts.joinToString(" · ")
            if (count == 0) text += "\nЕсли 0: Developer Mode в Meta AI, очки надеты и «Connected». Долгое нажатие «Подключить очки» — привязать заново"
            if (diagNeedsFirmware) text += "\nНужно обновить прошивку очков — нажми сюда"
            if (c.needsGlassesAppUpdate.value) text += "\nНужно обновить приложение на очках — нажми сюда"
            b.tvDiag.text = text
        }
        var reg: Any? = null
        var count = 0
        launch { Wearables.registrationState.collect { reg = it; render(reg, count) } }
        launch { c.needsGlassesAppUpdate.collect { render(reg, count) } }
        Wearables.devices.collect { ids ->
            count = ids.size
            (jobs.keys - ids.toSet()).forEach { id -> jobs.remove(id)?.cancel(); meta.remove(id) }
            ids.forEach { id ->
                jobs.getOrPut(id) {
                    launch {
                        Wearables.devicesMetadata[id]?.collect { dev -> meta[id] = dev; render(reg, count) }
                    }
                }
            }
            render(reg, count)
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
