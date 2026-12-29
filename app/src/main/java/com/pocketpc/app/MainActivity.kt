package com.pocketpc.app

import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import android.app.AlertDialog
import android.hardware.input.InputManager
import android.view.InputDevice
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private lateinit var isoStatus: TextView
    private lateinit var engineStatus: TextView
    private lateinit var ramInput: EditText
    private lateinit var displayView: VncDisplayView
    private lateinit var softKeyboardInput: EditText
    private lateinit var virtualKeyboardControls: LinearLayout
    private lateinit var inputDevicesStatus: TextView
    private lateinit var mainScreen: LinearLayout
    private var oldSystemUiVisibility = 0
    private var joystickXKey = 0
    private var joystickYKey = 0
    private val inputManager by lazy { getSystemService(INPUT_SERVICE) as InputManager }
    private val inputListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshInputDevices()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshInputDevices()
        override fun onInputDeviceChanged(deviceId: Int) = refreshInputDevices()
    }
    private var isoFile: File? = null
    @Volatile private var nativeReady = false
    private val handler = Handler(Looper.getMainLooper())
    private val statusRefresh = object : Runnable {
        override fun run() {
            if (::engineStatus.isInitialized && nativeReady) engineStatus.text = nativeEngineStatus()
            handler.postDelayed(this, 1500)
        }
    }

    private val chooseIso = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importIso(uri)
    }

    private external fun nativeLoadEngine(libDir: String): Boolean
    private external fun nativeStartVm(args: Array<String>, romDir: String, storageDir: String): Boolean
    private external fun nativeStopVm()
    private external fun nativeEngineStatus(): String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        restoreIso()
        buildScreen()
        inputManager.registerInputDeviceListener(inputListener, handler)
        refreshInputDevices()
        handler.post(statusRefresh)
        thread(name = "PocketPC-engine-loader") {
            val result = runCatching {
                loadNativeLibraries()
                nativeLoadEngine(applicationInfo.nativeLibraryDir)
            }.getOrElse {
                runOnUiThread { engineStatus.text = "خطا در بارگذاری موتور: ${it.message}" }
                false
            }
            nativeReady = result
            runOnUiThread {
                if (result) engineStatus.text = nativeEngineStatus()
                else engineStatus.text = "موتور QEMU بارگذاری نشد؛ فایل‌های کتابخانه را بررسی کنید."
            }
        }
    }

    private fun loadNativeLibraries() {
        System.loadLibrary("compat-musl")
        System.loadLibrary("compat-limbo")
        System.loadLibrary("glib-2.0")
        System.loadLibrary("pixman-1")
        System.loadLibrary("SDL2")
        System.loadLibrary("compat-SDL2-addons")
        System.loadLibrary("compat-SDL2-ext")
        System.loadLibrary("limbo")
        System.loadLibrary("qemu-system-x86_64")
        System.loadLibrary("pocketpc_native")
    }

    private fun restoreIso() {
        val path = getSharedPreferences("pocketpc_settings", MODE_PRIVATE).getString("iso_path", null)
        if (path != null) {
            val file = File(path)
            if (file.isFile) isoFile = file
        }
    }

    private fun importIso(uri: Uri) {
        isoStatus.text = "در حال کپی فایل ISO به حافظهٔ برنامه…"
        thread(name = "PocketPC-iso-import") {
            val result = runCatching {
                val folder = File(filesDir, "isos").apply { mkdirs() }
                val target = File(folder, "windows-installer.iso")
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(target).use { output -> input.copyTo(output, 1024 * 1024) }
                } ?: error("امکان خواندن فایل انتخاب‌شده وجود ندارد.")
                target
            }
            runOnUiThread {
                result.onSuccess { file ->
                    isoFile = file
                    getSharedPreferences("pocketpc_settings", MODE_PRIVATE).edit()
                        .putString("iso_path", file.absolutePath).apply()
                    isoStatus.text = "ISO آماده است: ${file.name} (${file.length() / (1024 * 1024)} MB)"
                }.onFailure {
                    isoStatus.text = "خطا در خواندن ISO: ${it.message}"
                }
            }
        }
    }

    private fun startVm() {
        if (!nativeReady) {
            engineStatus.text = "موتور هنوز آماده نشده است."
            return
        }
        val ram = ramInput.text.toString().toIntOrNull()?.coerceIn(256, 2048) ?: 512
        val disk = File(filesDir, "disks/windows-xp.raw")
        val roms = File(filesDir, "roms")
        try {
            if (!roms.exists()) copyRomAssets(assets, "roms", roms)
            if (!disk.parentFile!!.exists()) disk.parentFile!!.mkdirs()
            if (!disk.exists()) {
                java.io.RandomAccessFile(disk, "rw").use { it.setLength(4L * 1024L * 1024L * 1024L) }
            }
            val args = mutableListOf(
                "qemu-system-x86_64", "-L", roms.absolutePath,
                "-machine", "pc", "-accel", "tcg,thread=single",
                "-cpu", "qemu64", "-smp", "1", "-m", ram.toString(),
                "-drive", "file=${disk.absolutePath},format=raw,if=ide,index=0",
                "-boot", if (isoFile != null) "order=dc" else "order=c",
                "-display", "none", "-vnc", "127.0.0.1:0",
                "-vga", "std", "-no-reboot",
                "-monitor", "none", "-serial", "none", "-parallel", "none",
                "-usb", "-device", "usb-tablet", "-device", "usb-kbd"
            )
            isoFile?.let { args.addAll(listOf("-cdrom", it.absolutePath)) }
            val ok = nativeStartVm(args.toTypedArray(), roms.absolutePath, filesDir.absolutePath)
            engineStatus.text = if (ok) {
                displayView.connect()
                "ماشین مجازی شروع شد؛ در انتظار تصویر VNC…"
            } else nativeEngineStatus()
        } catch (e: Exception) {
            engineStatus.text = "خطا در آماده‌سازی ماشین مجازی: ${e.message}"
        }
    }

    private fun copyRomAssets(assetManager: android.content.res.AssetManager, assetPath: String, destination: File) {
        destination.mkdirs()
        val entries = assetManager.list(assetPath) ?: emptyArray()
        for (entry in entries) {
            val childAsset = "$assetPath/$entry"
            val childFile = File(destination, entry)
            val children = assetManager.list(childAsset)
            if (children != null && children.isNotEmpty()) {
                copyRomAssets(assetManager, childAsset, childFile)
            } else {
                assetManager.open(childAsset).use { input ->
                    FileOutputStream(childFile).use { output -> input.copyTo(output) }
                }
            }
        }
    }

    private fun buildScreen() {
        val pad = (18 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFFF4F6FA.toInt())
        }
        mainScreen = root
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        scroll.addView(content)
        content.addView(text("Pocket PC", 30, true))
        content.addView(text("شبیه‌ساز x86 روی اندروید — موتور TCG", 15, false))
        content.addView(spacer(18))
        content.addView(text("فایل نصب ویندوز", 19, true))
        content.addView(button("انتخاب فایل ISO") { chooseIso.launch(arrayOf("application/octet-stream", "application/x-iso9660-image", "*/*")) })
        isoStatus = text(isoFile?.let { "ISO انتخاب‌شده: ${it.name}" } ?: "هنوز ISO انتخاب نشده است", 13, false)
        content.addView(isoStatus)
        content.addView(spacer(16))
        content.addView(text("حافظهٔ ماشین مجازی (MB)", 17, true))
        ramInput = EditText(this).apply {
            setText("512")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "256 تا 2048"
            setSingleLine(true)
        }
        content.addView(ramInput, ViewGroup.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        content.addView(text("دیسک مجازی خام با ظرفیت اسمی ۴ گیگابایت ساخته می‌شود؛ فایل ISO در حافظهٔ داخلی برنامه کپی خواهد شد.", 12, false))
        content.addView(button("ساخت و اجرای ماشین مجازی") { startVm() })
        content.addView(button("درخواست خاموش‌سازی") {
            if (nativeReady) {
                nativeStopVm()
                displayView.close()
                engineStatus.text = nativeEngineStatus()
            }
        })
        content.addView(spacer(12))
        content.addView(text("نمایشگر ماشین مجازی — لمس برای کنترل موس", 16, true))
        displayView = VncDisplayView(this)
        content.addView(displayView, ViewGroup.LayoutParams(-1, (300 * resources.displayMetrics.density).toInt()))
        content.addView(button("نمایش تمام‌صفحه") { enterFullscreen() })
        softKeyboardInput = EditText(this).apply {
            hint = "برای تایپ در ویندوز اینجا را لمس کنید"
            isSingleLine = true
            addTextChangedListener(object : android.text.TextWatcher {
                private var clearing = false
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                    if (!clearing && count > 0 && after == 0) repeat(count) {
                        displayView.sendKey(0xff08, true); displayView.sendKey(0xff08, false)
                    }
                }
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (!clearing && count > 0 && s != null) {
                        val inserted = s.substring(start, start + count)
                        inserted.codePoints().forEach { cp ->
                            val sym = if (cp <= 0xff) cp else (0x01000000 or cp)
                            displayView.sendKey(sym, true)
                            displayView.sendKey(sym, false)
                        }
                        clearing = true
                        text?.clear()
                        clearing = false
                    }
                }
                override fun afterTextChanged(s: android.text.Editable?) { }
            })
        }
        content.addView(softKeyboardInput, ViewGroup.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        inputDevicesStatus = text("در حال بررسی کیبورد، موس و دسته…", 12, false)
        content.addView(inputDevicesStatus)
        content.addView(button("تنظیم نگاشت دکمه‌های دسته") { showGamepadMappingDialog() })
        content.addView(text("کنترل لمسی کیبورد (در نبود کیبورد فیزیکی)", 15, true))
        virtualKeyboardControls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        listOf("↑" to 0xff52, "←" to 0xff51, "↓" to 0xff54, "→" to 0xff53, "Enter" to 0xff0d, "Esc" to 0xff1b).forEach { (label, key) ->
            val control = button(label) {
                displayView.sendKey(key, true); displayView.sendKey(key, false)
            }
            virtualKeyboardControls.addView(control, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        content.addView(virtualKeyboardControls)
        content.addView(spacer(16))
        content.addView(text("وضعیت موتور", 18, true))
        engineStatus = text("در حال آماده‌سازی موتور…", 14, false)
        content.addView(engineStatus)
        content.addView(spacer(14))
        content.addView(text("تصویر مهمان از VNC محلی نمایش داده می‌شود؛ صدا و ذخیرهٔ وضعیت ماشین هنوز اضافه نشده‌اند. در این نسخه برای اجرای پایدار، برنامه را باز نگه دارید.", 12, false))
        root.addView(scroll, ViewGroup.LayoutParams(-1, -1))
        setContentView(root)
    }


    private fun enterFullscreen() {
        oldSystemUiVisibility = window.decorView.systemUiVisibility
        window.decorView.systemUiVisibility = (
            android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
            android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        )
        val full = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(6, 2, 6, 2)
        }
        toolbar.addView(button("بازگشت") { exitFullscreen() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbar.addView(button("کیبورد") { softKeyboardInput.requestFocus(); 
            val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(softKeyboardInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        full.addView(toolbar, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        (displayView.parent as? android.view.ViewGroup)?.removeView(displayView)
        full.addView(displayView, LinearLayout.LayoutParams(-1, 0, 1f))
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(4, 2, 4, 2)
        }
        listOf("↑" to 0xff52, "←" to 0xff51, "↓" to 0xff54, "→" to 0xff53, "Enter" to 0xff0d, "Esc" to 0xff1b).forEach { (label, key) ->
            val b = button(label) { displayView.sendKey(key, true); displayView.sendKey(key, false) }
            controls.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        full.addView(controls, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(full)
    }

    private fun exitFullscreen() {
        (displayView.parent as? android.view.ViewGroup)?.removeView(displayView)
        window.decorView.systemUiVisibility = oldSystemUiVisibility
        setContentView(mainScreen)
        val parent = displayView.parent
        if (parent == null) {
            // Restore the display in its original position, immediately before the fullscreen button.
            val content = (mainScreen.getChildAt(0) as? ScrollView)?.getChildAt(0) as? LinearLayout
            if (content != null) {
                val index = content.indexOfChild(content.findViewWithTag<android.view.View>("fullscreen_button"))
                content.addView(displayView, 0, ViewGroup.LayoutParams(-1, (300 * resources.displayMetrics.density).toInt()))
            }
        }
    }

    private fun refreshInputDevices() {
        if (!::inputDevicesStatus.isInitialized) return
        val devices = mutableListOf<InputDevice>()
        for (deviceId: Int in InputDevice.getDeviceIds()) {
            val device: InputDevice? = InputDevice.getDevice(deviceId)
            if (device != null) devices.add(device)
        }
        val keyboard = devices.any { !it.isVirtual && it.keyboardType != InputDevice.KEYBOARD_TYPE_NONE }
        val mouse = devices.any { !it.isVirtual && (it.sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE }
        val gamepad = devices.any { !it.isVirtual && (it.sources and (InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK)) != 0 }
        runOnUiThread {
            virtualKeyboardControls.visibility = if (keyboard || gamepad) android.view.View.GONE else android.view.View.VISIBLE
            softKeyboardInput.visibility = if (keyboard) android.view.View.GONE else android.view.View.VISIBLE
            inputDevicesStatus.text = "کیبورد: " + (if (keyboard) "وصل" else "نیست") +
                " | موس: " + (if (mouse) "وصل" else "نیست") + " | دسته: " + (if (gamepad) "وصل" else "نیست")
        }
    }

    private fun showGamepadMappingDialog() {
        val prefs = getSharedPreferences("pocketpc_settings", MODE_PRIVATE)
        val labels = listOf("A (Space)", "B (Esc)", "X (Enter)", "Y (Tab)", "L1 (Shift)", "R1 (Ctrl)")
        val defaults = listOf(0x20, 0xff1b, 0xff0d, 0xff09, 0xffe1, 0xffe3)
        val codes = listOf(android.view.KeyEvent.KEYCODE_BUTTON_A, android.view.KeyEvent.KEYCODE_BUTTON_B,
            android.view.KeyEvent.KEYCODE_BUTTON_X, android.view.KeyEvent.KEYCODE_BUTTON_Y,
            android.view.KeyEvent.KEYCODE_BUTTON_L1, android.view.KeyEvent.KEYCODE_BUTTON_R1)
        val fields = labels.mapIndexed { index, label ->
            EditText(this).apply {
                hint = label + " — کد کلید مقصد"
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(prefs.getInt("pad_" + codes[index], defaults[index]).toString())
            }
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 12, 32, 4)
            fields.forEach { addView(it) }
        }
        AlertDialog.Builder(this).setTitle("شخصی‌سازی دسته")
            .setMessage("کد عددی کلید مقصد را برای هر دکمه وارد کن.")
            .setView(panel).setNegativeButton("لغو", null)
            .setNeutralButton("بازنشانی") { _, _ ->
                prefs.edit().apply { codes.forEach { remove("pad_" + it) } }.apply()
            }
            .setPositiveButton("ذخیره") { _, _ ->
                prefs.edit().apply {
                    fields.forEachIndexed { i, field ->
                        field.text.toString().toIntOrNull()?.let { putInt("pad_" + codes[i], it) }
                    }
                }.apply()
                Toast.makeText(this, "نگاشت دسته ذخیره شد.", Toast.LENGTH_SHORT).show()
            }.show()
    }

    private fun text(value: String, size: Int, bold: Boolean) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(0xFF172033.toInt())
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(8, 8, 8, 8)
    }

    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        setOnClickListener { action() }
    }

    private fun spacer(dp: Int) = TextView(this).apply {
        height = (dp * resources.displayMetrics.density).toInt()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val padDefault = when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_BUTTON_A -> 0x20
            android.view.KeyEvent.KEYCODE_BUTTON_B -> 0xff1b
            android.view.KeyEvent.KEYCODE_BUTTON_X -> 0xff0d
            android.view.KeyEvent.KEYCODE_BUTTON_Y -> 0xff09
            android.view.KeyEvent.KEYCODE_BUTTON_L1 -> 0xffe1
            android.view.KeyEvent.KEYCODE_BUTTON_R1 -> 0xffe3
            else -> 0
        }
        val padKey = if (padDefault != 0) getSharedPreferences("pocketpc_settings", MODE_PRIVATE).getInt("pad_" + event.keyCode, padDefault) else 0
        val key = if (padKey != 0) padKey else when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_ENTER -> 0xff0d
            android.view.KeyEvent.KEYCODE_ESCAPE -> 0xff1b
            android.view.KeyEvent.KEYCODE_DEL -> 0xff08
            android.view.KeyEvent.KEYCODE_FORWARD_DEL -> 0xffff
            android.view.KeyEvent.KEYCODE_TAB -> 0xff09
            android.view.KeyEvent.KEYCODE_DPAD_LEFT -> 0xff51
            android.view.KeyEvent.KEYCODE_DPAD_UP -> 0xff52
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> 0xff53
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> 0xff54
            android.view.KeyEvent.KEYCODE_HOME -> 0xff50
            android.view.KeyEvent.KEYCODE_MOVE_END -> 0xff57
            android.view.KeyEvent.KEYCODE_PAGE_UP -> 0xff55
            android.view.KeyEvent.KEYCODE_PAGE_DOWN -> 0xff56
            android.view.KeyEvent.KEYCODE_SHIFT_LEFT, android.view.KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xffe1
            android.view.KeyEvent.KEYCODE_CTRL_LEFT, android.view.KeyEvent.KEYCODE_CTRL_RIGHT -> 0xffe3
            android.view.KeyEvent.KEYCODE_ALT_LEFT, android.view.KeyEvent.KEYCODE_ALT_RIGHT -> 0xffe9
            android.view.KeyEvent.KEYCODE_BUTTON_A -> 0x20
            android.view.KeyEvent.KEYCODE_BUTTON_B -> 0xff1b
            android.view.KeyEvent.KEYCODE_BUTTON_X -> 0xff0d
            android.view.KeyEvent.KEYCODE_BUTTON_Y -> 0xff09
            android.view.KeyEvent.KEYCODE_BUTTON_L1 -> 0xffe1
            android.view.KeyEvent.KEYCODE_BUTTON_R1 -> 0xffe3
            in android.view.KeyEvent.KEYCODE_F1..android.view.KeyEvent.KEYCODE_F12 -> 0xffbe + (event.keyCode - android.view.KeyEvent.KEYCODE_F1)
            else -> event.unicodeChar.takeIf { it in 1..0xff } ?: 0
        }
        if (key != 0 && ::displayView.isInitialized && (displayView.hasFocus() || (event.source and (InputDevice.SOURCE_GAMEPAD or InputDevice.SOURCE_JOYSTICK)) != 0)) {
            displayView.sendKey(key, event.action == android.view.KeyEvent.ACTION_DOWN)
            return true
        }
        return super.dispatchKeyEvent(event)
    }


    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean {
        if (event.action == android.view.MotionEvent.ACTION_MOVE &&
            (event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
            ::displayView.isInitialized) {
            val deadzone = 0.35f
            val x = event.getAxisValue(android.view.MotionEvent.AXIS_X)
                .takeIf { kotlin.math.abs(it) >= deadzone } ?: 0f
            val y = event.getAxisValue(android.view.MotionEvent.AXIS_Y)
                .takeIf { kotlin.math.abs(it) >= deadzone } ?: 0f
            val nextX = when { x < 0f -> 0xff51; x > 0f -> 0xff53; else -> 0 }
            val nextY = when { y < 0f -> 0xff52; y > 0f -> 0xff54; else -> 0 }
            if (nextX != joystickXKey) {
                if (joystickXKey != 0) displayView.sendKey(joystickXKey, false)
                if (nextX != 0) displayView.sendKey(nextX, true)
                joystickXKey = nextX
            }
            if (nextY != joystickYKey) {
                if (joystickYKey != 0) displayView.sendKey(joystickYKey, false)
                if (nextY != 0) displayView.sendKey(nextY, true)
                joystickYKey = nextY
            }
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onDestroy() {
        handler.removeCallbacks(statusRefresh)
        runCatching { inputManager.unregisterInputDeviceListener(inputListener) }
        if (nativeReady) runCatching { nativeStopVm() }
        if (::displayView.isInitialized) displayView.close()
        super.onDestroy()
    }
}
