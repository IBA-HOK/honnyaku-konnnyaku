package com.kazumaproject.markdownhelperkeyboard.translation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.kazumaproject.markdownhelperkeyboard.R
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Read-only companion to the editor: no selection, preedit or commit mutations. */
internal class TranslationBar(
    context: Context,
    private val scope: CoroutineScope,
    private val editor: () -> InputConnection?,
    private val revision: () -> Long,
    private val resize: (Int) -> Unit,
) : LinearLayout(context) {
    private val prefs = context.getSharedPreferences("microplamo", Context.MODE_PRIVATE)
    private val model = File(context.filesDir, "translation.p3q")
    private var engine: MicroPlamo? = null
    private var pending: Job? = null
    private var generation = 0L
    private var active = false
    private var enabledForInput = prefs.getBoolean("enabled", false)
    private fun dp(size: Int) = (size * resources.displayMetrics.density + .5f).toInt()
    private val source = line(Color.WHITE)
    private val result = line(0xff85ebdb.toInt())
    private val rows = LinearLayout(context).apply {
        orientation = VERTICAL
        for (label in listOf(source, result)) {
            val scroller = HorizontalScrollView(context).apply {
                isFillViewport = true
                addView(label)
            }
            addView(scroller, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }
    private val caption = line(0xffb9c9df.toInt()).apply {
        setText(R.string.translation_off)
        textSize = 13f
    }
    private val toggle = Switch(context).apply {
        setText(R.string.translation_direction)
        switchPadding = dp(6)
        setTextColor(Color.WHITE)
        textSize = 13f
        isChecked = enabledForInput
        setOnCheckedChangeListener { _, checked ->
            enabledForInput = checked
            prefs.edit().putBoolean("enabled", checked).apply()
            refresh()
            if (checked && !model.isFile) setup()
        }
    }

    init {
        visibility = GONE
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), 0, dp(8), 0)
        setBackgroundColor(0xff172335.toInt())
        addView(caption, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(rows, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
        addView(toggle, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        addView(line(Color.WHITE).apply {
            setText(R.string.translation_setup)
            textSize = 12f
            gravity = Gravity.CENTER
            setOnClickListener { setup() }
        }, LayoutParams(dp(56), LayoutParams.MATCH_PARENT))
    }

    private fun line(color: Int) = TextView(context).apply {
        setSingleLine()
        setTextColor(color)
        textSize = 15f
        gravity = Gravity.CENTER_VERTICAL
        isSaveEnabled = false
    }

    private fun setup() {
        context.startActivity(Intent(context, ModelImportActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun showForEditor(show: Boolean) {
        active = show
        visibility = if (show) VISIBLE else GONE
        refresh()
    }

    private fun refresh() {
        rows.visibility = if (enabledForInput) VISIBLE else GONE
        caption.visibility = if (enabledForInput) GONE else VISIBLE
        val height = if (!active) 0 else dp(if (enabledForInput) 72 else 40)
        (layoutParams as? FrameLayout.LayoutParams)?.let {
            it.height = height
            layoutParams = it
        }
        resize(height)
        if (!active || !enabledForInput) {
            clear()
            engine?.close()
            engine = null
        } else changed()
    }

    private fun clear() {
        generation++
        pending?.cancel()
        pending = null
        source.text = ""
        result.text = ""
        result.setOnClickListener(null)
        result.isClickable = false
    }

    fun changed() {
        if (!active || !enabledForInput) return
        clear()
        val token = generation
        val connection = editor() ?: return
        pending = scope.launch {
            // Coalesce selection echoes and read the actual rendered kanji, not the raw reading.
            delay(70)
            val version = revision()
            fun current() = generation == token && editor() === connection && version == revision()
            if (!current()) return@launch
            try {
                val input = withContext(Dispatchers.IO) {
                    translationSource(connection.getTextBeforeCursor(SOURCE_LIMIT, 0))
                }
                if (!current()) return@launch
                source.text = input.ifEmpty { context.getString(R.string.translation_hint) }
                val scroll = source.parent as HorizontalScrollView
                scroll.post { if (current()) scroll.fullScroll(View.FOCUS_RIGHT) }
                (result.parent as HorizontalScrollView).scrollTo(0, 0)
                val ready = model.isFile
                if (!ready || input.isEmpty()) {
                    result.setText(if (!ready) R.string.translation_missing else R.string.translation_copy_hint)
                    return@launch
                }
                result.setText(R.string.translation_working)
                delay(200)
                if (!current()) return@launch
                val translator = engine ?: MicroPlamo(context.applicationContext).also { engine = it }
                val output = translator.translate(input).trim()
                if (!current()) return@launch
                result.text = output.ifEmpty { context.getString(R.string.translation_empty) }
                if (output.isNotEmpty()) result.setOnClickListener {
                    if (current()) {
                        context.getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("Translation", output))
                        Toast.makeText(context, R.string.translation_copied, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current()) result.setText(R.string.translation_failed)
            }
        }
    }
}
