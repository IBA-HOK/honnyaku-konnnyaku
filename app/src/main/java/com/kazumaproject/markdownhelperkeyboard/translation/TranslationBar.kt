package com.kazumaproject.markdownhelperkeyboard.translation

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.kazumaproject.markdownhelperkeyboard.R
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * On-device microPLaMo translation bar.
 *
 * When translation is ON and a model is installed, Japanese input is composed inside
 * [sourceEditor] (with live conversion) and the translated English text is written
 * directly into the host editor's [InputConnection] as composing text, then committed
 * automatically on Enter or when closing.
 */
internal class TranslationBar(
    context: Context,
    private val scope: CoroutineScope,
    private val realEditor: () -> InputConnection?,
    private val revision: () -> Long,
    private val resize: (Int) -> Unit,
    private val onInputTargetChanged: (EditText?) -> Unit,
    private val onSourceWordTap: (EditText, Int, Int) -> Unit,
) : LinearLayout(context) {

    // A keyboard service does not necessarily have an AppCompat/Material activity
    // theme. Use a native EditText for this IME-local, non-activity field.
    private class SourceInputEditText(context: Context) : EditText(context) {
        var selectionChangedListener: ((EditText, Int, Int) -> Unit)? = null

        override fun onSelectionChanged(selStart: Int, selEnd: Int) {
            super.onSelectionChanged(selStart, selEnd)
            selectionChangedListener?.invoke(this, selStart, selEnd)
        }
    }

    private var suppressSelectionCallback = false

    private val prefs = context.getSharedPreferences("microplamo", Context.MODE_PRIVATE)
    private val model = File(context.filesDir, "translation.p3q")
    private var engine: MicroPlamo? = null
    private var pending: Job? = null
    private var generation = 0L
    private var active = false
    private var enabledForInput = prefs.getBoolean("enabled", false)
    private var lastTranslatedInput = ""
    private var lastTranslatedOutput = ""
    private var hasActiveComposingInRealEditor = false
    private var suppressTextWatcher = false

    val isDirectTranslationActive: Boolean
        get() = active && enabledForInput && model.isFile

    val isSourceEmpty: Boolean
        get() = sourceEditor.text?.isEmpty() != false

    private fun dp(size: Int) = (size * resources.displayMetrics.density + .5f).toInt()

    private val sourceEditor = SourceInputEditText(context).apply {
        selectionChangedListener = { editor, selStart, selEnd ->
            if (!suppressSelectionCallback && isDirectTranslationActive) {
                onSourceWordTap(editor, selStart, selEnd)
            }
        }
        setSingleLine(true)
        setTextColor(Color.WHITE)
        setHintTextColor(0xff94a3b8.toInt())
        setHint(R.string.translation_hint)
        textSize = 15f
        gravity = Gravity.CENTER_VERTICAL
        background = null
        setPadding(0, 0, dp(4), 0)
        isSaveEnabled = false
        showSoftInputOnFocus = false
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (suppressTextWatcher || !isDirectTranslationActive) return
                scheduleDirectTranslation(s?.toString().orEmpty())
            }
        })
    }

    private val result = line(0xff85ebdb.toInt())

    private val rows = LinearLayout(context).apply {
        orientation = VERTICAL
        addView(sourceEditor, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        val resultScroller = HorizontalScrollView(context).apply {
            isFillViewport = true
            isHorizontalScrollBarEnabled = false
            addView(result)
        }
        addView(resultScroller, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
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
        context.startActivity(
            Intent(context, ModelImportActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    fun showForEditor(show: Boolean) {
        active = show
        visibility = if (show) VISIBLE else GONE
        refresh()
    }

    private fun refresh() {
        val showRows = enabledForInput
        rows.visibility = if (showRows) VISIBLE else GONE
        caption.visibility = if (showRows) GONE else VISIBLE
        val height = if (!active) 0 else dp(if (showRows) 72 else 40)
        (layoutParams as? FrameLayout.LayoutParams)?.let {
            it.height = height
            layoutParams = it
        }
        resize(height)

        if (!active || !enabledForInput) {
            finalizeRealEditorComposing()
            clearSourceAndPending()
            onInputTargetChanged(null)
            engine?.close()
            engine = null
            return
        }

        if (!model.isFile) {
            finalizeRealEditorComposing()
            clearSourceAndPending()
            onInputTargetChanged(null)
            result.setText(R.string.translation_missing)
            return
        }

        onInputTargetChanged(sourceEditor)
        val currentText = sourceEditor.text?.toString().orEmpty()
        if (currentText.isEmpty()) {
            result.setText(R.string.translation_direct_hint)
        } else {
            scheduleDirectTranslation(currentText)
        }
    }

    /** Release optional resources if the service has to detach an unusable bar. */
    fun dispose() {
        active = false
        generation++
        pending?.cancel()
        pending = null
        runCatching { finalizeRealEditorComposing() }
        hasActiveComposingInRealEditor = false
        runCatching { engine?.close() }
        engine = null
    }

    private fun finalizeRealEditorComposing() {
        if (hasActiveComposingInRealEditor) {
            realEditor()?.finishComposingText()
            hasActiveComposingInRealEditor = false
        }
    }

    private fun clearSourceAndPending() {
        generation++
        pending?.cancel()
        pending = null
        lastTranslatedInput = ""
        lastTranslatedOutput = ""
        suppressTextWatcher = true
        suppressSelectionCallback = true
        try {
            sourceEditor.setText("")
        } finally {
            suppressSelectionCallback = false
            suppressTextWatcher = false
        }
        result.text = ""
    }

    fun changed() {
        // When direct translation is active, sourceEditor's TextWatcher drives translation.
        if (isDirectTranslationActive) return
        if (active && enabledForInput && !model.isFile) {
            result.setText(R.string.translation_missing)
        }
    }

    /**
     * Commits the current translated text into the host editor, clears the Japanese
     * buffer, and invokes [afterCommit] (e.g., to send Enter / editor action).
     */
    fun commitDirectTranslationAndRun(afterCommit: () -> Unit) {
        if (!isDirectTranslationActive) {
            afterCommit()
            return
        }
        val rawInput = sourceEditor.text?.toString().orEmpty()
        val source = directTranslationInput(rawInput)
        val input = source.text
        if (input.isEmpty()) {
            val whitespace = source.withTranslation("")
            if (whitespace.isNotEmpty()) {
                commitOutputToRealEditor(whitespace)
            } else {
                finalizeRealEditorComposing()
            }
            clearSourceAndPending()
            afterCommit()
            return
        }

        // If we already have the exact translation for this input, commit synchronously.
        if (input == lastTranslatedInput && lastTranslatedOutput.isNotEmpty()) {
            commitOutputToRealEditor(source.withTranslation(lastTranslatedOutput))
            clearSourceAndPending()
            result.setText(R.string.translation_direct_hint)
            afterCommit()
            return
        }

        // Otherwise translate immediately and commit before running afterCommit.
        generation++
        pending?.cancel()
        pending = null
        val token = generation
        result.setText(R.string.translation_working)
        pending = scope.launch {
            val output = try {
                val translator = engine ?: MicroPlamo(context.applicationContext).also { engine = it }
                translator.translate(input).trim()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (lastTranslatedInput == input) lastTranslatedOutput else ""
            }
            if (generation != token) return@launch
            val toCommit = source.withTranslation(output.ifEmpty { input })
            commitOutputToRealEditor(toCommit)
            clearSourceAndPending()
            result.setText(R.string.translation_direct_hint)
            afterCommit()
        }
    }

    private fun commitOutputToRealEditor(text: String) {
        val connection = realEditor() ?: return
        connection.beginBatchEdit()
        try {
            connection.commitText(text, 1)
        } finally {
            connection.endBatchEdit()
        }
        hasActiveComposingInRealEditor = false
    }

    private fun scheduleDirectTranslation(rawText: String) {
        generation++
        pending?.cancel()
        pending = null
        val token = generation
        val source = directTranslationInput(rawText)
        val input = source.text
        val connection = realEditor() ?: return

        if (input.isEmpty()) {
            lastTranslatedInput = ""
            lastTranslatedOutput = ""
            val whitespace = source.withTranslation("")
            if (whitespace.isNotEmpty()) {
                // Space-only input is real text; never send it to the translation model.
                result.text = whitespace
                if (connection.setComposingText(whitespace, 1)) {
                    hasActiveComposingInRealEditor = true
                }
            } else {
                if (hasActiveComposingInRealEditor) {
                    connection.setComposingText("", 1)
                    connection.finishComposingText()
                    hasActiveComposingInRealEditor = false
                }
                result.setText(R.string.translation_direct_hint)
            }
            return
        }

        // Adding/removing only surrounding whitespace needs no new model inference.
        if (input == lastTranslatedInput && lastTranslatedOutput.isNotEmpty()) {
            val formatted = source.withTranslation(lastTranslatedOutput)
            result.text = formatted
            if (connection.setComposingText(formatted, 1)) {
                hasActiveComposingInRealEditor = true
            }
            return
        }

        val version = revision()
        result.setText(R.string.translation_working)
        pending = scope.launch {
            delay(180)
            fun current() = generation == token && isDirectTranslationActive && realEditor() === connection
            if (!current()) return@launch
            try {
                val translator = engine ?: MicroPlamo(context.applicationContext).also { engine = it }
                val output = translator.translate(input).trim()
                if (!current()) return@launch
                lastTranslatedInput = input
                lastTranslatedOutput = output
                val formatted = source.withTranslation(output)
                result.text = if (output.isEmpty()) context.getString(R.string.translation_empty) else formatted
                if (output.isNotEmpty() && version <= revision() &&
                    connection.setComposingText(formatted, 1)
                ) {
                    hasActiveComposingInRealEditor = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (current()) result.setText(R.string.translation_failed)
            }
        }
    }
}
