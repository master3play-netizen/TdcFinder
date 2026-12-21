package app.tdcfinder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbDevice
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.WindowManager
import android.widget.CheckBox
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import java.nio.ByteBuffer

class MainActivity : AppCompatActivity() {

    // Разрешение кадра. Если ваш эндоскоп его не поддерживает - поменяйте (например 1280x720).
    private var W = 640
    private var H = 480

    private lateinit var view: CameraView
    private lateinit var status: TextView
    private lateinit var info: TextView
    private val ui = Handler(Looper.getMainLooper())

    private var usbMonitor: USBMonitor? = null
    private var camera: UVCCamera? = null
    private val detector = HoleDetector()
    private val params = Params()
    private lateinit var bitmap: Bitmap

    private var tone: ToneGenerator? = null
    private var vibrator: Vibrator? = null
    private var soundOn = true

    // состояние фиксации
    private var centeredCount = 0
    private var lostCount = 0
    private var locked = false
    private var lastBeep = 0L
    private var lastFps = 0L
    private var frames = 0
    private var fps = 0
    private var bestDist = 9f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        view = findViewById(R.id.cameraView)
        status = findViewById(R.id.status)
        info = findViewById(R.id.info)
        bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888).also { it.setHasAlpha(false) }
        view.bitmap = bitmap

        tone = try { ToneGenerator(AudioManager.STREAM_ALARM, 100) } catch (e: Exception) { null }
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

        setupControls()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1)

        usbMonitor = USBMonitor(this, object : USBMonitor.OnDeviceConnectListener {
            override fun onAttach(device: UsbDevice?) {
                if (device != null) usbMonitor?.requestPermission(device)
            }
            override fun onDeviceOpen(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?, createNew: Boolean) {
                if (ctrlBlock != null) openCamera(ctrlBlock)
            }
            override fun onDeviceClose(device: UsbDevice?, ctrlBlock: USBMonitor.UsbControlBlock?) { closeCamera() }
            override fun onDetach(device: UsbDevice?) { closeCamera(); setStatus("Эндоскоп отключён") }
            override fun onCancel(device: UsbDevice?) { setStatus("Нет разрешения на USB-устройство") }
        })
    }

    override fun onStart() {
        super.onStart()
        usbMonitor?.register()
        // если эндоскоп уже подключён - запросить доступ
        ui.postDelayed({
            usbMonitor?.deviceList?.firstOrNull()?.let { usbMonitor?.requestPermission(it) }
        }, 400)
    }

    override fun onStop() {
        closeCamera()
        usbMonitor?.unregister()
        super.onStop()
    }

    override fun onDestroy() {
        usbMonitor?.destroy()
        usbMonitor = null
        tone?.release()
        super.onDestroy()
    }

    // ---------- камера ----------

    /** Размеры кадра: сначала те, что сообщает камера, потом запасные. */
    private fun candidateSizes(cam: UVCCamera): List<Pair<Int, Int>> {
        val reported = LinkedHashSet<Pair<Int, Int>>()
        try {
            val list = cam.javaClass.getMethod("getSupportedSizeList").invoke(cam) as? List<*>
            list?.forEach { sz ->
                if (sz != null) {
                    val w = readInt(sz, "width")
                    val h = readInt(sz, "height")
                    if (w > 0 && h > 0) reported.add(w to h)
                }
            }
        } catch (_: Throwable) {}
        val fallback = listOf(
            640 to 480, 320 to 240, 800 to 600, 1280 to 720, 352 to 288,
            1024 to 768, 1280 to 960, 720 to 480, 1920 to 1080, 176 to 144
        )
        val all = LinkedHashSet<Pair<Int, Int>>()
        all.addAll(reported.sortedBy { Math.abs(it.first * it.second - 640 * 480) })
        all.addAll(fallback)
        return all.toList()
    }

    private fun readInt(o: Any, name: String): Int {
        try { return o.javaClass.getField(name).getInt(o) } catch (_: Throwable) {}
        try {
            val m = "get" + name.substring(0, 1).uppercase() + name.substring(1)
            return (o.javaClass.getMethod(m).invoke(o) as Number).toInt()
        } catch (_: Throwable) {}
        return -1
    }

    private fun openCamera(ctrl: USBMonitor.UsbControlBlock) {
        closeCamera()
        try {
            val ctor = UVCCamera::class.java.constructors.first()
            val cam: UVCCamera = if (ctor.parameterCount == 0) {
                ctor.newInstance() as UVCCamera
            } else {
                val arg = try { ctor.parameterTypes[0].getDeclaredConstructor().newInstance() } catch (e: Exception) { null }
                ctor.newInstance(arg) as UVCCamera
            }
            cam.open(ctrl)

            val sizes = candidateSizes(cam)
            var ok = false
            var lastErr = ""
            loop@ for ((w, h) in sizes) {
                for (fmt in intArrayOf(UVCCamera.FRAME_FORMAT_MJPEG, UVCCamera.FRAME_FORMAT_YUYV)) {
                    try {
                        cam.setPreviewSize(w, h, fmt)
                        W = w; H = h
                        ok = true
                        break@loop
                    } catch (e: Exception) {
                        lastErr = e.message ?: e.javaClass.simpleName
                    }
                }
            }
            if (!ok) {
                cam.destroy()
                setStatus("Не подошёл ни один размер кадра. Пробовал: " +
                    sizes.joinToString { "${it.first}x${it.second}" } + ". Ошибка: $lastErr")
                return
            }

            bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888).also { it.setHasAlpha(false) }
            view.bitmap = bitmap

            // фиктивная поверхность: сами рисуем кадры из callback
            cam.setPreviewTexture(SurfaceTexture(10).apply { setDefaultBufferSize(W, H) })
            cam.setFrameCallback(IFrameCallback { buf -> onFrame(buf) }, UVCCamera.PIXEL_FORMAT_RGBX)
            cam.startPreview()
            camera = cam
            setStatus("Ищу отверстие… (${W}x${H})")
        } catch (e: Exception) {
            setStatus("Ошибка камеры: ${e.message}")
        }
    }

    private fun closeCamera() {
        try {
            camera?.setFrameCallback(null, 0)
            camera?.stopPreview()
            camera?.destroy()
        } catch (_: Exception) {}
        camera = null
    }

    // ---------- обработка кадра (поток камеры) ----------

    private fun onFrame(buf: ByteBuffer) {
        if (buf.capacity() < W * H * 4) return
        buf.rewind()
        bitmap.copyPixelsFromBuffer(buf)
        val res = detector.analyze(buf, W, H, params)

        // фиксация: 3 кадра подряд в допуске -> найдено; потеря: 8 кадров вне допуска
        if (res.found && res.centered) { centeredCount++; lostCount = 0 }
        else { centeredCount = 0; lostCount++ }
        val wasLocked = locked
        if (!locked && centeredCount >= 3) locked = true
        if (locked && lostCount >= 8) locked = false
        if (locked && !wasLocked) vibrate()

        if (res.found && res.dist < bestDist) bestDist = res.dist
        beep(res)

        frames++
        val now = System.currentTimeMillis()
        if (now - lastFps >= 1000) { fps = frames; frames = 0; lastFps = now }

        view.result = res
        view.locked = locked
        view.tolPct = params.tolPct
        ui.post {
            view.invalidate()
            updateText(res)
        }
    }

    private fun beep(res: Result) {
        if (!soundOn) return
        val t = tone ?: return
        val now = System.currentTimeMillis()
        if (locked) {
            if (now - lastBeep > 180) { t.startTone(ToneGenerator.TONE_DTMF_9, 150); lastBeep = now }
        } else if (res.found) {
            // чем ближе к центру - тем чаще писк (600 мс далеко ... 100 мс почти в центре)
            val prox = (1f - res.dist / 0.9f).coerceIn(0f, 1f)
            val interval = (600 - 500 * prox).toLong()
            if (now - lastBeep > interval) { t.startTone(ToneGenerator.TONE_PROP_BEEP, 60); lastBeep = now }
        }
    }

    private fun vibrate() {
        val v = vibrator ?: return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(350, VibrationEffect.DEFAULT_AMPLITUDE))
        else @Suppress("DEPRECATION") v.vibrate(350)
    }

    // ---------- интерфейс ----------

    private fun setStatus(s: String) = ui.post { status.text = s }

    private fun updateText(res: Result) {
        status.text = when {
            locked -> "ВМТ НАЙДЕНО"
            res.found -> "Отверстие в кадре"
            else -> "Ищу отверстие…"
        }
        status.setTextColor(
            when {
                locked -> 0xFF00E646.toInt()
                res.found -> 0xFFFFEB3B.toInt()
                else -> 0xFFFFFFFF.toInt()
            }
        )
        val d = if (res.found) "%.0f%%".format(res.dist * 100) else "—"
        info.text = "Смещение от центра: $d\nЛучшее за сеанс: " +
            (if (bestDist < 9f) "%.0f%%".format(bestDist * 100) else "—") + "\n$fps к/с"
    }

    private fun setupControls() {
        val prefs = getSharedPreferences("tdc", MODE_PRIVATE)
        params.darkPct = prefs.getInt("dark", 50)
        params.tolPct = prefs.getInt("tol", 8)
        params.minPct = prefs.getInt("min", 4)
        params.maxPct = prefs.getInt("max", 60)
        params.invert = prefs.getBoolean("invert", false)
        soundOn = prefs.getBoolean("sound", true)

        fun bind(id: Int, key: String, value: Int, min: Int, set: (Int) -> Unit) {
            val sb = findViewById<SeekBar>(id)
            sb.progress = value - min
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                    set(p + min); prefs.edit().putInt(key, p + min).apply()
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        bind(R.id.seekDark, "dark", params.darkPct, 10) { params.darkPct = it }
        bind(R.id.seekTol, "tol", params.tolPct, 2) { params.tolPct = it }
        bind(R.id.seekMin, "min", params.minPct, 2) { params.minPct = it }
        bind(R.id.seekMax, "max", params.maxPct, 5) { params.maxPct = it }

        findViewById<CheckBox>(R.id.chkSound).apply {
            isChecked = soundOn
            setOnCheckedChangeListener { _, c -> soundOn = c; prefs.edit().putBoolean("sound", c).apply() }
        }
        findViewById<CheckBox>(R.id.chkInvert).apply {
            isChecked = params.invert
            setOnCheckedChangeListener { _, c -> params.invert = c; prefs.edit().putBoolean("invert", c).apply() }
        }
    }
}
