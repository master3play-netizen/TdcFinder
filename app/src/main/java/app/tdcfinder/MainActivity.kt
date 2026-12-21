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
import android.view.Surface
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.UVCCamera
import java.lang.reflect.Proxy
import java.nio.ByteBuffer

class MainActivity : AppCompatActivity() {

    private var W = 640
    private var H = 480

    private lateinit var view: CameraView
    private lateinit var status: TextView
    private lateinit var info: TextView
    private val ui = Handler(Looper.getMainLooper())

    private var helper: CameraHelper? = null
    private var dummyTexture: SurfaceTexture? = null
    private var dummySurface: Surface? = null
    private var selecting = false
    private var retry = 0
    private var sizeQueue: List<Any> = emptyList()

    private val detector = HoleDetector()
    private val params = Params()
    @Volatile private var bitmap: Bitmap? = null
    private var bmpA: Bitmap? = null
    private var bmpB: Bitmap? = null
    private var filterOn = true
    private var skipped = 0
    private var sizeList: List<Any> = emptyList()
    private var sizeIdx = -1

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

        tone = try { ToneGenerator(AudioManager.STREAM_ALARM, 100) } catch (e: Exception) { null }
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

        setupControls()

    }

    private fun cameraPermissionGranted() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onStart() {
        super.onStart()
        if (cameraPermissionGranted()) startHelper()
        else ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // запускаем в любом случае: на части устройств доступ к UVC не требует этого разрешения
        if (helper == null) startHelper()
    }

    override fun onStop() {
        stopHelper()
        super.onStop()
    }

    override fun onDestroy() {
        tone?.release()
        super.onDestroy()
    }

    // ---------- камера (высокоуровневый CameraHelper) ----------

    private fun startHelper() {
        stopHelper()
        selecting = false
        retry = 0
        sizeQueue = emptyList()
        try {
            val h = CameraHelper()
            helper = h

            // Слушатель состояний через Proxy: не зависит от точного набора методов интерфейса.
            val cb = Proxy.newProxyInstance(
                ICameraHelper.StateCallback::class.java.classLoader,
                arrayOf(ICameraHelper.StateCallback::class.java)
            ) { _, method, args ->
                val device = args?.getOrNull(0) as? UsbDevice
                try {
                    when (method.name) {
                        "onAttach" -> if (device != null) selectOnce(device)
                        "onDeviceOpen" -> {
                            setStatus("Открываю камеру…")
                            setInfo(describe(helper))
                            helper?.let { loadSizes(it) }
                            helper?.openCamera()
                        }
                        "onCameraOpen" -> onCameraOpened()
                        "onCameraClose" -> { }
                        "onDeviceClose" -> { }
                        "onDetach" -> { selecting = false; setStatus("Эндоскоп отключён") }
                        "onCancel" -> { selecting = false; setStatus("Нет разрешения на USB-устройство") }
                        "onError" -> onCameraError(args?.getOrNull(1))
                    }
                } catch (e: Throwable) {
                    setStatus("Ошибка: ${e.message ?: e.javaClass.simpleName}")
                }
                null
            }
            h.setStateCallback(cb as ICameraHelper.StateCallback)

            // если эндоскоп уже подключён к моменту запуска
            ui.postDelayed({
                try {
                    helper?.deviceList?.firstOrNull()?.let { selectOnce(it) }
                } catch (_: Throwable) {}
            }, 500)
        } catch (e: Throwable) {
            setStatus("Не удалось запустить камеру: ${e.message}")
        }
    }

    private fun selectOnce(device: UsbDevice) {
        if (selecting) return
        selecting = true
        helper?.selectDevice(device)
    }

    private fun onCameraOpened() {
        val h = helper ?: return
        h.startPreview()

        // реальный размер кадра, выбранный библиотекой
        try {
            val size = h.javaClass.getMethod("getPreviewSize").invoke(h)
            if (size != null) {
                val w = readInt(size, "width")
                val hh = readInt(size, "height")
                if (w > 0 && hh > 0) { W = w; H = hh }
            }
        } catch (_: Throwable) {}

        val a = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val b = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        a.setHasAlpha(false); b.setHasAlpha(false)
        bmpA = a; bmpB = b
        bitmap = a
        view.bitmap = a

        // освободить прежнюю фиктивную поверхность (при смене размера)
        try { dummySurface?.release() } catch (_: Throwable) {}
        try { dummyTexture?.release() } catch (_: Throwable) {}
        if (sizeList.isEmpty()) loadSizes(h)
        ui.post {
            findViewById<Button>(R.id.btnSize).text = "Размер кадра: ${W}x${H}\n(нажмите, чтобы сменить)"
        }

        // фиктивная поверхность: кадры рисуем сами из callback
        val tex = SurfaceTexture(10)
        tex.setDefaultBufferSize(W, H)
        val surf = Surface(tex)
        dummyTexture = tex
        dummySurface = surf
        h.addSurface(surf, false)

        // важно: setFrameCallback только после startPreview и addSurface
        h.setFrameCallback(IFrameCallback { buf -> onFrame(buf) }, UVCCamera.PIXEL_FORMAT_RGBX)
        setStatus("Ищу отверстие… (${W}x${H})")
    }

    /** Если камера не открылась с размером по умолчанию - пробуем другие размеры из её списка. */
    private fun onCameraError(err: Any?) {
        val msg = err?.toString() ?: "неизвестная ошибка"
        setInfo("Ошибка: $msg\n" + describe(helper))
        val h = helper
        if (h == null) { setStatus("Ошибка камеры: $msg"); return }
        try {
            if (sizeQueue.isEmpty() && retry == 0) {
                val list = h.javaClass.getMethod("getSupportedSizeList").invoke(h) as? List<*>
                sizeQueue = (list ?: emptyList<Any>()).filterNotNull().sortedBy {
                    Math.abs(readInt(it, "width") * readInt(it, "height") - 640 * 480)
                }
            }
            if (retry < sizeQueue.size && retry < 6) {
                val next = sizeQueue[retry++]
                setStatus("Пробую другой размер кадра (${readInt(next, "width")}x${readInt(next, "height")})…")
                try { h.closeCamera() } catch (_: Throwable) {}
                val m = h.javaClass.methods.firstOrNull { it.name == "setPreviewSize" && it.parameterCount == 1 }
                m?.invoke(h, next)
                ui.postDelayed({ try { helper?.openCamera() } catch (_: Throwable) {} }, 400)
                return
            }
        } catch (_: Throwable) {}
        setStatus("Ошибка камеры: $msg")
    }

    /** Что камера сообщает о себе: форматы и размеры (для диагностики). */
    private fun describe(h: CameraHelper?): String {
        if (h == null) return ""
        val sb = StringBuilder()
        try {
            val f = h.javaClass.getMethod("getSupportedFormatList").invoke(h)
            sb.append("Форматы: ").append(f ?: "нет данных").append('\n')
        } catch (e: Throwable) { sb.append("Форматы: недоступно\n") }
        try {
            val l = h.javaClass.getMethod("getSupportedSizeList").invoke(h) as? List<*>
            if (l == null) sb.append("Размеры: нет данных")
            else sb.append("Размеров: ${l.size}  ").append(l.take(12).joinToString { it.toString() })
        } catch (e: Throwable) { sb.append("Размеры: недоступно") }
        return sb.toString().take(900)
    }

    private fun setInfo(t: String) = ui.post { info.text = t }

    private fun stopHelper() {
        try {
            helper?.release()
        } catch (_: Throwable) {}
        helper = null
        try { dummySurface?.release() } catch (_: Throwable) {}
        try { dummyTexture?.release() } catch (_: Throwable) {}
        dummySurface = null
        dummyTexture = null
    }

    private fun readInt(o: Any, name: String): Int {
        try { return o.javaClass.getField(name).getInt(o) } catch (_: Throwable) {}
        try {
            val m = "get" + name.substring(0, 1).uppercase() + name.substring(1)
            return (o.javaClass.getMethod(m).invoke(o) as Number).toInt()
        } catch (_: Throwable) {}
        return -1
    }

    // ---------- обработка кадра (поток камеры) ----------

    private fun onFrame(buf: ByteBuffer) {
        val a = bmpA ?: return
        val b = bmpB ?: return
        if (buf.capacity() < W * H * 4) return
        if (filterOn && looksCorrupt(buf)) { skipped++; return }
        // пишем в тот буфер, который сейчас НЕ показывается
        val target = if (bitmap === a) b else a
        buf.rewind()
        target.copyPixelsFromBuffer(buf)
        bitmap = target
        view.bitmap = target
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

    /** Грубый признак сбойного кадра: много ярко-зелёных пикселей (обрыв декодирования). */
    private fun looksCorrupt(buf: ByteBuffer): Boolean {
        val total = W * H
        var n = 0
        var bad = 0
        var px = 0
        while (px < total) {
            val o = px * 4
            val r = buf.get(o).toInt() and 0xFF
            val g = buf.get(o + 1).toInt() and 0xFF
            val bl = buf.get(o + 2).toInt() and 0xFF
            if (g > r + 50 && g > bl + 50) bad++
            n++
            px += 37
        }
        return bad * 100 > n * 3
    }

    private fun loadSizes(h: CameraHelper) {
        try {
            val l = h.javaClass.getMethod("getSupportedSizeList").invoke(h) as? List<*>
            sizeList = l?.filterNotNull() ?: emptyList()
        } catch (_: Throwable) {}
    }

    private fun applySize(next: Any) {
        val h = helper ?: return
        setStatus("Размер кадра: ${readInt(next, "width")}x${readInt(next, "height")}…")
        try { h.closeCamera() } catch (_: Throwable) {}
        try {
            h.javaClass.methods.firstOrNull { it.name == "setPreviewSize" && it.parameterCount == 1 }?.invoke(h, next)
        } catch (_: Throwable) {}
        ui.postDelayed({ try { helper?.openCamera() } catch (_: Throwable) {} }, 500)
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
            (if (bestDist < 9f) "%.0f%%".format(bestDist * 100) else "—") + "\n$fps к/с (${W}x${H})\nСбойных кадров пропущено: $skipped"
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
        filterOn = prefs.getBoolean("filter", true)
        findViewById<CheckBox>(R.id.chkFilter).apply {
            isChecked = filterOn
            setOnCheckedChangeListener { _, c -> filterOn = c; prefs.edit().putBoolean("filter", c).apply() }
        }
        findViewById<Button>(R.id.btnSize).setOnClickListener {
            if (sizeList.isEmpty()) { setStatus("Список размеров пуст"); return@setOnClickListener }
            sizeIdx = (sizeIdx + 1) % sizeList.size
            applySize(sizeList[sizeIdx])
        }
        findViewById<CheckBox>(R.id.chkInvert).apply {
            isChecked = params.invert
            setOnCheckedChangeListener { _, c -> params.invert = c; prefs.edit().putBoolean("invert", c).apply() }
        }
    }
}
