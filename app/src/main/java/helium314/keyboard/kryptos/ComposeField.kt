package helium314.keyboard.kryptos

import android.text.Editable
import android.text.Selection
import android.text.SpannableStringBuilder
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.widget.LinearLayout
import android.widget.TextView
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.common.ColorType
import helium314.keyboard.latin.settings.Settings

/**
 * Private compose field: while it is on, the keyboard's input logic talks to an in-memory
 * [DraftConnection] instead of the host app's field, so the host app (and its draft saving)
 * never sees the unencrypted text. The encrypt action commits only the ciphertext to the host field.
 */
object ComposeField {
    @Volatile var on = false
        private set

    private val draft: Editable = SpannableStringBuilder()
    private var connection: DraftConnection? = null
    private var view: TextView? = null
    private var lastPackage: String? = null

    fun text(): String = draft.toString()

    fun clear() {
        draft.clear()
        Selection.setSelection(draft, 0)
        refresh()
    }

    fun connection(ime: LatinIME): InputConnection? {
        if (!on) return null
        return connection ?: DraftConnection(View(ime)).also { connection = it }
    }

    /** Called when a field gets focus: forget the draft when the target app changed. */
    fun onInputStarted(pkg: String?) {
        if (pkg != lastPackage) {
            lastPackage = pkg
            clear()
        }
    }

    /** Set state without restarting the input logic (used when input is about to start anyway). */
    fun setInitial(wanted: Boolean) {
        on = wanted
    }

    fun set(ime: LatinIME, wanted: Boolean) {
        if (on == wanted) return
        on = wanted
        refresh()
    }

    private fun ensureView(ime: LatinIME): TextView? {
        view?.let { if (it.parent != null) return it }
        val keyboardView = ime.kryptosKeyboardView() ?: return null
        val frame = keyboardView.parent?.parent as? LinearLayout ?: return null
        val colors = Settings.getValues().mColors
        val density = ime.resources.displayMetrics.density
        val tv = TextView(ime).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(colors.get(ColorType.KEY_TEXT))
            setBackgroundColor(colors.get(ColorType.STRIP_BACKGROUND))
            gravity = Gravity.TOP or Gravity.START
            val p = (10 * density).toInt()
            setPadding(p, p, p, p)
            minLines = 2
            maxLines = 5
            visibility = View.GONE
            isFocusable = false
            isClickable = false
        }
        frame.addView(tv, 0, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        view = tv
        return tv
    }

    /** Rebuild the visible text of the field. */
    fun refresh(ime: LatinIME? = KryptosBridge.currentIme()) {
        val ime = ime ?: return
        val tv = ensureView(ime) ?: return
        if (!on) {
            tv.visibility = View.GONE
            return
        }
        tv.visibility = View.VISIBLE
        if (draft.isEmpty()) {
            tv.setTextColor(Settings.getValues().mColors.get(ColorType.KEY_TEXT) and 0x00FFFFFF or 0x88000000.toInt())
            tv.text = ime.getString(com.kryptos.android.R.string.kr_compose_hint)
        } else {
            tv.setTextColor(Settings.getValues().mColors.get(ColorType.KEY_TEXT))
            val s = draft.toString()
            val c = Selection.getSelectionEnd(draft).coerceIn(0, s.length)
            tv.text = s.substring(0, c) + "\u258F" + s.substring(c)
        }
    }

    private class DraftConnection(target: View) : BaseInputConnection(target, true) {
        override fun getEditable(): Editable {
            if (Selection.getSelectionEnd(draft) < 0) Selection.setSelection(draft, draft.length)
            return draft
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
            super.commitText(text, newCursorPosition).also { refresh() }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
            super.setComposingText(text, newCursorPosition).also { refresh() }

        override fun finishComposingText(): Boolean = super.finishComposingText().also { refresh() }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
            super.deleteSurroundingText(beforeLength, afterLength).also { refresh() }

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
            super.deleteSurroundingTextInCodePoints(beforeLength, afterLength).also { refresh() }

        override fun setSelection(start: Int, end: Int): Boolean =
            super.setSelection(start, end).also { refresh() }

        override fun setComposingRegion(start: Int, end: Int): Boolean =
            super.setComposingRegion(start, end).also { refresh() }

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText {
            val et = ExtractedText()
            et.text = draft.toString()
            et.startOffset = 0
            et.selectionStart = Selection.getSelectionStart(draft).coerceAtLeast(0)
            et.selectionEnd = Selection.getSelectionEnd(draft).coerceAtLeast(0)
            return et
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            commitText("\n", 1)
            return true
        }

        override fun performContextMenuAction(id: Int): Boolean {
            if (id == android.R.id.selectAll) {
                Selection.setSelection(draft, 0, draft.length)
                refresh()
                return true
            }
            return super.performContextMenuAction(id)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action != KeyEvent.ACTION_DOWN) return true
            val start = Selection.getSelectionStart(draft).coerceAtLeast(0)
            val end = Selection.getSelectionEnd(draft).coerceAtLeast(0)
            val lo = minOf(start, end)
            val hi = maxOf(start, end)
            when (event.keyCode) {
                KeyEvent.KEYCODE_DEL -> {
                    if (hi > lo) draft.delete(lo, hi) else if (lo > 0) draft.delete(lo - 1, lo)
                }
                KeyEvent.KEYCODE_FORWARD_DEL -> {
                    if (hi > lo) draft.delete(lo, hi) else if (hi < draft.length) draft.delete(hi, hi + 1)
                }
                KeyEvent.KEYCODE_ENTER -> draft.replace(lo, hi, "\n")
                KeyEvent.KEYCODE_DPAD_LEFT -> Selection.setSelection(draft, (if (hi > lo) lo else lo - 1).coerceAtLeast(0))
                KeyEvent.KEYCODE_DPAD_RIGHT -> Selection.setSelection(draft, (if (hi > lo) hi else hi + 1).coerceAtMost(draft.length))
                KeyEvent.KEYCODE_MOVE_HOME -> Selection.setSelection(draft, 0)
                KeyEvent.KEYCODE_MOVE_END -> Selection.setSelection(draft, draft.length)
                else -> {
                    val c = event.unicodeChar
                    if (c > 0 && event.metaState and (KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON) == 0) {
                        draft.replace(lo, hi, String(Character.toChars(c)))
                    }
                }
            }
            refresh()
            return true
        }
    }
}
