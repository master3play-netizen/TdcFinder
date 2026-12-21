package app.tdcfinder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.serenegiant.usb.IFrameCallback
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import java.nio.ByteBuffer

class MainActivity : AppCompatActivity() {

    // Разрешение кадра (можно менять на лету через панель DEBUG)
    private var W = 640
    private var H = 360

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

    // --- отладка ---
    private var debugFormat: Int = UVCCamera.FRAME_FORMAT_YUYV
    private var lastCtrl: USBMonitor.UsbControlBlock? = null
    private var logView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)
        view = findViewById(R.id.cameraView)
        status = findViewById(R.id.status)
        info = findViewById(R.id.info)
        recreateBitmap()

        tone = try { ToneGenerator(AudioManager.STREAM_ALARM, 100) } catch (e: Exception) { null }
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator

        setupControls()
        setupDebugUI()
        log("Старт: W=$W H=$H format=${fmtName(debugFormat)}")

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

    private fun recreateBitmap() {
        bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888).also { it.setHasAlpha(false) }
        view.bitmap = bitmap
    }

    private fun fmtName(f: Int) = if (f == UVCCamera.FRAME_FORMAT_YUYV) "YUYV" else "MJPEG"

    // ---------- отладка / лог ----------

    private fun log(msg: String) {
        Log.d("UVC", msg)
        runOnUiThread {
            logView?.append("$msg\n")
            (logView?.parent as? ScrollView)?.let {
                it.post { it.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }
    }

    private fun setupDebugUI() {
        val content = findViewById<ViewGroup>(android.R.id.content)
        if (content.findViewWithTag<ViewGroup>("debugPanel") != null) return

        val container = LinearLayout(this).apply {
            tag = "debugPanel"
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF333333.toInt())
            setPadding(16, 4, 16, 4)
        }
        val title = TextView(this).apply {
            text = "DEBUG (W / H / format)"
            setTextColor(Color.WHITE)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val toggle = Button(this).apply {
            text = "▲"
            textSize = 12f
            minHeight = 0
            minWidth = 0
            setPadding(24, 0, 24, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        header.addView(title)
        header.addView(toggle)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(8, 4, 8, 4)
        }
        val etW = EditText(this).apply {
            hint = "W"
            setText(W.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val etH = EditText(this).apply {
            hint = "H"
            setText(H.toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_item,
                listOf("YUYV", "MJPEG")
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            setSelection(if (debugFormat == UVCCamera.FRAME_FORMAT_YUYV) 0 else 1)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnApply = Button(this).apply {
            text = "Apply"
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        controls.addView(etW)
        controls.addView(etH)
        controls.addView(spinner)
        controls.addView(btnApply)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                240
            )
        }
        logView = TextView(this).apply {
            setTextColor(Color.GREEN)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(12, 8, 12, 8)
        }
        scroll.addView(logView)

        container.addView(header)
        container.addView(controls)
        container.addView(scroll)
        content.addView(container)

        var expanded = true
        toggle.setOnClickListener {
            expanded = !expanded
            controls.visibility = if (expanded) View.VISIBLE else View.GONE
            scroll.visibility = if (expanded) View.VISIBLE else View.GONE
            toggle.text = if (expanded) "▲" else "▼"
        }

        btnApply.setOnClickListener {
            val newW = etW.text.toString().toIntOrNull()
            val newH = etH.text.toString().toIntOrNull()
            if (newW == null || newH == null || newW <= 0 || newH <= 0) {
                log("Ошибка: W и H должны быть положительными числами")
                return@setOnClickListener
            }
            if (newW * newH > 8_000_000) {
                log("Слишком большой размер: ${newW}x${newH} (макс ~4K)")
                return@setOnClickListener
            }

            debugFormat = if (spinner.selectedItemPosition == 0)
                UVCCamera.FRAME_FORMAT_YUYV else UVCCamera.FRAME_FORMAT_MJPEG
            val fname = fmtName(debugFormat)
            log("=== Apply: W=$newW H=$newH format=$fname ===")

            val changed = (newW != W || newH != H)
            closeCamera()
            W = newW
            H = newH
            if (changed) {
                recreateBitmap()
                log("Bitmap пересоздан под ${W}x${H}")
            }
            val ctrl = lastCtrl
            if (ctrl == null) {
                log("Камера не подключена — подключите эндоскоп и нажмите Apply ещё раз")
            } else {
                openCamera(ctrl)
            }
        }
    }

    // ---------- камера ----------

    private fun openCamera(ctrl: USBMonitor.UsbControlBlock) {
        lastCtrl = ctrl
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

            val fname = fmtName(debugFormat)
            log("Пробую ${W}x${H} $fname ...")
            try {
                cam.setPreviewSize(W, H, debugFormat)
                log("✓ Успех: ${W}x${H} $fname")
            } catch (e: IllegalArgumentException) {
                log("✗ Не подошёл: ${e.message}")
                val alt = if (debugFormat == UVCCamera.FRAME_FORMAT_YUYV)
                    UVCCamera.FRAME_FORMAT_MJPEG else UVCCamera.FRAME_FORMAT_YUYV
                val aname = fmtName(alt)
                log("Пробую альтернативу ${W}x${H} $aname ...")
                try {
                    cam.setPreviewSize(W, H, alt)
                    log("✓ Успех с альтернативой: ${W}x${H} $aname")
                    debugFormat = alt
                } catch (e2: IllegalArgumentException) {
                    log("✗ Альтернатива тоже не подошла: ${e2.message}")
                    throw e2
                }
            }

            cam.setPreviewTexture(SurfaceTexture(10).apply { setDefaultBufferSize(W, H) })
            cam.setFrameCallback(IFrameCallback { buf -> onFrame(buf) }, UVCCamera.PIXEL_FORMAT_RGBX)
            cam.startPreview()
            camera = cam
            setStatus("Ищу отверстие…")
        } catch (e: Exception) {
            val m = "Ошибка камеры: ${e.message}"
            log("✗ $m")
            setStatus(m)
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
        if (camera == null) return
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
