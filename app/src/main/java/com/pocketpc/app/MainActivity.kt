package com.pocketpc.app

import androidx.activity.ComponentActivity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : ComponentActivity() {
    private lateinit var isoStatus: TextView
    private lateinit var engineStatus: TextView
    private val selectedIsos = mutableListOf<Uri>()
    private val preferences by lazy { getSharedPreferences("pocketpc_settings", MODE_PRIVATE) }

    private val chooseIsos = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: SecurityException) { }
                if (uri !in selectedIsos) selectedIsos.add(uri)
            }
            saveIsoSelection()
            refreshIsoStatus()
            Toast.makeText(this, "${uris.size} فایل انتخاب شد", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoreIsoSelection()
        buildScreen()
    }

    private fun restoreIsoSelection() {
        val saved = preferences.getStringSet("iso_uris", emptySet()).orEmpty()
        saved.forEach { value ->
            runCatching { Uri.parse(value) }.getOrNull()?.let { uri ->
                if (uri !in selectedIsos) selectedIsos.add(uri)
            }
        }
    }

    private fun saveIsoSelection() {
        preferences.edit()
            .putStringSet("iso_uris", selectedIsos.map { it.toString() }.toSet())
            .apply()
    }

    private fun displayName(uri: Uri): String {
        return runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull() ?: (uri.lastPathSegment ?: "فایل انتخاب‌شده")
    }

    private fun refreshIsoStatus() {
        if (!::isoStatus.isInitialized) return
        isoStatus.text = if (selectedIsos.isEmpty()) {
            "هنوز فایلی انتخاب نشده است"
        } else {
            buildString {
                append("فایل‌های انتخاب‌شده (${selectedIsos.size}):")
                selectedIsos.forEachIndexed { index, uri ->
                    append("\n${index + 1}) ${displayName(uri)}")
                }
            }
        }
    }

    private fun buildScreen() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFFF4F6FA.toInt())
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        scroll.addView(content)

        content.addView(text("Pocket PC", 30, true))
        content.addView(text("محیط آماده‌سازی رایانه مجازی", 16, false))
        content.addView(spacer(22))
        content.addView(text("۱) انتخاب فایل‌های نصب ویندوز", 20, true))
        content.addView(text("فایل ISO باید متعلق به خودتان و دارای مجوز استفاده باشد. می‌توانید چند فایل را هم‌زمان انتخاب کنید؛ فایل‌ها داخل برنامه کپی نمی‌شوند.", 14, false))
        content.addView(spacer(10))
        content.addView(button("انتخاب چند فایل ISO") {
            chooseIsos.launch(arrayOf("application/octet-stream", "application/x-iso9660-image", "*/*"))
        })
        isoStatus = text("هنوز فایلی انتخاب نشده است", 14, false)
        content.addView(isoStatus)
        refreshIsoStatus()
        content.addView(spacer(24))
        content.addView(text("۲) وضعیت موتور مجازی‌سازی", 20, true))
        engineStatus = text("موتور QEMU هنوز به این نسخه متصل نشده است. اجرای ویندوز در این نسخه امکان‌پذیر نیست.", 14, false)
        content.addView(engineStatus)
        content.addView(spacer(20))
        content.addView(text("نسخه 0.5.0 — نسخه پایه رابط کاربری", 12, false))
        root.addView(scroll, ViewGroup.LayoutParams(-1, -1))
        setContentView(root)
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
}
