package com.kryptos.android.keyboard

import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.Toast
import com.kryptos.android.R
import com.kryptos.android.core.StegoMode
import com.kryptos.android.core.TaskQueue
import com.kryptos.android.screen.ScreenDecryptService
import com.kryptos.android.screen.SendOutcome
import com.kryptos.android.security.AppLock
import com.kryptos.android.signal.AppSettingsStore
import com.kryptos.android.signal.DecryptCacheKey
import com.kryptos.android.signal.OwnCipherMarker
import com.kryptos.android.signal.SignalService
import com.kryptos.android.signal.SignalWire
import com.kryptos.android.store.SecureStore
import com.kryptos.android.ui.FileSendActivity
import com.kryptos.android.ui.MainActivity
import com.kryptos.android.ui.clipboardText
import com.kryptos.android.ui.copyCipher

/**
 * Encryption actions of the HeliBoard toolbar. This is the Kryptos keyboard logic (encrypt the text
 * field, decrypt a message, choose recipient / profile, steganography, send after encrypt, files)
 * detached from Kryptos' own keyboard view: the host keyboard (HeliBoard) only provides the
 * [Host] services and triggers the actions from its toolbar buttons.
 */
object KeyboardCrypto {

    /** Services the host keyboard has to provide. All methods are called on the main thread. */
    interface Host {
        /** themed context, used to build dialogs */
        val dialogContext: Context
        fun inputConnection(): InputConnection?
        fun editorInfo(): EditorInfo?
        /** window token of the keyboard window, dialogs are attached to it */
        fun windowToken(): IBinder?
        /** called before the field is modified from outside the keyboard's own input logic */
        fun prepareEdit()
        /** top of the keyboard on screen, used to find the host app's send button */
        fun keyboardTop(): Int
        /** re-read the state of toggle buttons in the toolbar */
        fun refreshToolbar()
        /** true while text is typed into the keyboard's own private compose field */
        fun composeActive(): Boolean = false
        fun composeText(): String = ""
        fun composeClear() {}
    }

    private const val FIELD_READ_MAX = 100_000
    private const val SEND_ASSIST_ATTEMPTS = 6
    private const val SEND_ASSIST_DELAY_MS = 200L

    private val handler = Handler(Looper.getMainLooper())
    private val crypto = TaskQueue("kryptos-toolbar")

    private var host: Host? = null
    private var session = 0
    private var busy = false
    private var dialog: AlertDialog? = null
    private var clipListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var clipContext: Context? = null

    // ---------------------------------------------------------------- lifecycle

    fun attach(h: Host) {
        host = h
        runCatching { crypto.execute { runCatching { SignalService.ensureInitialized() } } }
    }

    fun detach(h: Host) {
        if (host === h) {
            dismissDialog()
            unwatchClipboard()
            host = null
        }
    }

    /** a new text field got the focus */
    fun onInputStarted(info: EditorInfo?) {
        session++
        busy = false
        KeyboardField.started(info?.packageName, info?.inputType ?: 0)
        dismissDialog()
    }

    fun onInputViewShown(context: Context) {
        crypto.execute {
            runCatching { SignalService.ensureInitialized() }
            runCatching { SignalService.purgeExpiredMessages() }
        }
        watchClipboard(context)
        if (autoDecryptOn()) autoDecryptClipboard(freshCopy = false)
    }

    fun onInputFinished() {
        KeyboardField.finished()
        dismissDialog()
        unwatchClipboard()
    }

    // ---------------------------------------------------------------- toggles (toolbar button state)

    fun isStegoEnabled(): Boolean =
        runCatching { AppSettingsStore.settingsAvailable() && AppSettingsStore.chatStegoEnabled }.getOrDefault(false)

    fun isSendAfterEncryptEnabled(): Boolean =
        runCatching { AppSettingsStore.settingsAvailable() && AppSettingsStore.keyboardSendAfterEncrypt }.getOrDefault(false)

    private fun autoDecryptOn(): Boolean =
        runCatching { AppSettingsStore.settingsAvailable() && AppSettingsStore.keyboardAutoDecrypt }.getOrDefault(false)

    fun toggleStego() {
        if (!settingsReady()) return
        val on = !AppSettingsStore.chatStegoEnabled
        AppSettingsStore.chatStegoEnabled = on
        host?.refreshToolbar()
        flash(context().getString(R.string.settings_stego) + ": " + onOff(on))
    }

    fun cycleStegoMode() {
        if (!settingsReady()) return
        val modes = StegoMode.entries
        val next = modes[(modes.indexOf(AppSettingsStore.chatStegoMode) + 1) % modes.size]
        AppSettingsStore.chatStegoMode = next
        val name = when (next) {
            StegoMode.WORDS -> R.string.stego_mode_words
            StegoMode.SMART -> R.string.stego_mode_smart
            StegoMode.LETTERS -> R.string.stego_mode_letters
        }
        flash(context().getString(R.string.settings_stego_mode) + ": " + context().getString(name))
    }

    fun toggleSendAfterEncrypt() {
        if (!settingsReady()) return
        val on = !AppSettingsStore.keyboardSendAfterEncrypt
        AppSettingsStore.keyboardSendAfterEncrypt = on
        host?.refreshToolbar()
        flash(context().getString(R.string.settings_kb_sendafter) + ": " + onOff(on))
        if (on && !ScreenDecryptService.isSystemEnabled(context()) && !hostDeclaresSend()) {
            flash(context().getString(R.string.kb_send_needs_service))
        }
    }

    fun toggleAutoDecrypt() {
        if (!settingsReady()) return
        val on = !AppSettingsStore.keyboardAutoDecrypt
        AppSettingsStore.keyboardAutoDecrypt = on
        flash(context().getString(R.string.settings_kb_autodecrypt) + ": " + onOff(on))
    }

    private fun onOff(on: Boolean) = context().getString(if (on) R.string.kr_state_on else R.string.kr_state_off)

    // ---------------------------------------------------------------- recipient / profile

    private fun recipients(): List<SignalService.Recipient> = runCatching { SignalService.recipients() }.getOrDefault(emptyList())

    private fun currentRecipient(): SignalService.Recipient? {
        val list = recipients()
        val saved = runCatching { AppSettingsStore.storedKeyboardContact(SignalService.currentID.value) }.getOrNull()
        return list.firstOrNull { it.chat == saved } ?: list.firstOrNull { !it.group } ?: list.firstOrNull()
    }

    fun chooseContact() {
        if (cryptoLocked()) return
        val list = recipients()
        if (list.isEmpty()) { flash(context().getString(R.string.kb_no_contacts)); return }
        val current = currentRecipient()
        val names = list.map { (if (it.group) "\uD83D\uDC65 " else "") + it.name }.toTypedArray()
        showList(context().getString(R.string.kb_select_contact), names, list.indexOfFirst { it.chat == current?.chat }) { i ->
            val chosen = list[i]
            val profile = SignalService.currentID.value
            crypto.execute { runCatching { AppSettingsStore.setKeyboardContact(profile, chosen.chat) } }
            flash("\uD83D\uDD12 " + chosen.name)
        }
    }

    fun chooseProfile() {
        if (cryptoLocked()) return
        val profiles = SignalService.profiles.value
        if (profiles.size < 2) { flash(profiles.firstOrNull()?.name ?: context().getString(R.string.kb_no_contacts)); return }
        val currentId = SignalService.currentID.value
        showList(
            context().getString(R.string.kryptos_pick_profile), profiles.map { it.name }.toTypedArray(),
            profiles.indexOfFirst { it.id == currentId },
        ) { i ->
            val target = profiles[i].id
            crypto.execute {
                val ok = runCatching { SignalService.switchTo(target) }.getOrDefault(false)
                handler.post { if (ok) flash(profiles[i].name) else flash(context().getString(R.string.storage_unavailable)) }
            }
        }
    }

    // ---------------------------------------------------------------- encrypt

    private class FieldToken(val pkg: String?, val fieldId: Int, val session: Int)

    private fun fieldToken() = host?.editorInfo()?.let { FieldToken(it.packageName, it.fieldId, session) }

    private fun sameField(t: FieldToken?): Boolean {
        val now = fieldToken()
        return t != null && now != null && t.session == now.session && t.pkg == now.pkg && t.fieldId == now.fieldId
    }

    private fun isPasswordField(info: EditorInfo?): Boolean {
        val inputType = info?.inputType ?: return false
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT ->
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private class Harvest(val text: String, val selection: Boolean, val before: Int, val after: Int)

    /** reads what has to be encrypted: the selection, or else the whole field; null if the field can't be read completely */
    private fun harvest(ic: InputConnection): Harvest? {
        val selected = ic.getSelectedText(0)?.toString()
        if (!selected.isNullOrEmpty()) return Harvest(selected, true, 0, 0)
        val before = ic.getTextBeforeCursor(FIELD_READ_MAX, 0)?.toString() ?: ""
        val after = ic.getTextAfterCursor(FIELD_READ_MAX, 0)?.toString() ?: ""
        if (before.length >= FIELD_READ_MAX || after.length >= FIELD_READ_MAX) return null
        return Harvest(before + after, false, before.length, after.length)
    }

    private fun fieldIsEmpty(ic: InputConnection): Boolean {
        val before = ic.getTextBeforeCursor(1, 0)
        val after = ic.getTextAfterCursor(1, 0)
        return (before?.length ?: 0) == 0 && (after?.length ?: 0) == 0
    }

    fun encrypt() {
        val h = host ?: return
        if (busy) return
        val info = h.editorInfo()
        if (isPasswordField(info)) return
        if (cryptoLocked()) return
        val contact = currentRecipient()
        if (contact == null) { flash(context().getString(R.string.kb_no_contacts)); return }
        if (h.composeActive()) {
            val draft = h.composeText()
            if (draft.isBlank()) { flash(context().getString(R.string.kb_nothing_to_encrypt)); return }
            if (h.inputConnection() == null) return
            val stego = runCatching { AppSettingsStore.resolvedStegoLanguage() != null }.getOrDefault(false)
            busy = true
            encryptAndPlace(draft, contact, fieldToken(), stego, 0L, null, compose = true)
            return
        }
        val ic = h.inputConnection() ?: return
        h.prepareEdit()
        val harvested = harvest(ic)
        if (harvested == null) { flash(context().getString(R.string.kb_field_locked)); return }
        if (harvested.text.isBlank()) { flash(context().getString(R.string.kb_nothing_to_encrypt)); return }

        val plain = harvested.text
        val target = fieldToken()
        val stegoWanted = runCatching { AppSettingsStore.resolvedStegoLanguage() != null }.getOrDefault(false)
        busy = true

        if (harvested.selection) {
            ic.commitText("", 1)
            encryptAndPlace(plain, contact, target, stegoWanted, 0L, harvested)
            return
        }
        ic.beginBatchEdit()
        ic.finishComposingText()
        ic.deleteSurroundingText(harvested.before, harvested.after)
        ic.endBatchEdit()
        awaitFieldCleared(plain, target, SystemClock.uptimeMillis()) {
            encryptAndPlace(plain, contact, target, stegoWanted, 0L, harvested)
        }
    }

    private fun awaitFieldCleared(plain: String, target: FieldToken?, start: Long, done: () -> Unit) {
        val ic = host?.inputConnection()
        val waited = SystemClock.uptimeMillis() - start
        val outcome = FieldClear.outcome(
            sameField = ic != null && sameField(target),
            empty = ic != null && fieldIsEmpty(ic),
            waitedMs = waited,
            original = plain,
            current = { ic?.let { harvest(it)?.text }.orEmpty() },
        )
        when (outcome) {
            FieldClear.Outcome.CLEARED -> done()
            FieldClear.Outcome.PENDING -> handler.postDelayed({ awaitFieldCleared(plain, target, start, done) }, FieldClear.POLL_MS)
            FieldClear.Outcome.FIELD_CHANGED -> done() // still encrypt, the result goes to the clipboard
            FieldClear.Outcome.REFUSED -> {
                busy = false
                flash(context().getString(R.string.kb_field_locked))
            }
            FieldClear.Outcome.PARTIAL -> {
                // the host app removed only a part of the text: put everything back as it was
                busy = false
                ic?.let {
                    val rest = harvest(it)
                    if (rest != null) it.deleteSurroundingText(rest.before, rest.after)
                    it.commitText(plain, 1)
                }
                flash(context().getString(R.string.kb_field_locked))
            }
        }
    }

    private fun encryptAndPlace(
        plain: String,
        contact: SignalService.Recipient,
        target: FieldToken?,
        stegoWanted: Boolean,
        @Suppress("UNUSED_PARAMETER") unused: Long,
        @Suppress("UNUSED_PARAMETER") origin: Harvest?,
        compose: Boolean = false,
    ) {
        crypto.execute {
            val outcome = runCatching { SignalService.encryptTo(plain, contact.chat) }
            val plainToken = stegoWanted && outcome.getOrNull()?.hidden == false
            val keysLocked = outcome.isFailure && runCatching { SecureStore.keysLocked() }.getOrDefault(false)
            handler.post {
                busy = false
                val ic = host?.inputConnection()
                outcome.onSuccess { sealed ->
                    val armored = sealed.armored
                    if (compose) host?.composeClear()
                    if (ic != null && sameField(target) && (compose || fieldIsEmpty(ic))) {
                        ic.commitText(armored, 1)
                        flash(context().getString(if (plainToken) R.string.kb_stego_unavailable else R.string.kb_encrypted))
                        sendEncrypted(armored)
                    } else {
                        copyCipher(context(), armored)
                        flash(context().getString(R.string.kb_field_changed))
                    }
                }.onFailure {
                    // nothing was sent: give the user's text back
                    if (!compose && ic != null && sameField(target)) ic.commitText(plain, 1)
                    flash(context().getString(if (keysLocked) R.string.storage_unavailable else R.string.encrypt_failed))
                }
            }
        }
    }

    // ---------------------------------------------------------------- send after encrypt

    private fun hostDeclaresSend(): Boolean =
        ((host?.editorInfo()?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION) == EditorInfo.IME_ACTION_SEND

    private fun performSendAction(): Boolean {
        if (!hostDeclaresSend()) return false
        return runCatching { host?.inputConnection()?.performEditorAction(EditorInfo.IME_ACTION_SEND) }.getOrNull() == true
    }

    private fun sendEncrypted(sent: String) {
        if (!isSendAfterEncryptEnabled()) return
        val pkg = host?.editorInfo()?.packageName
        if (ScreenDecryptService.isBound() && !pkg.isNullOrEmpty()) {
            assistedSend(sent, pkg, 0)
            return
        }
        if (!performSendAction()) flash(context().getString(R.string.kb_send_needs_service))
    }

    private fun assistedSend(sent: String, pkg: String, attempt: Int) {
        val h = host ?: return
        if (h.editorInfo()?.packageName != pkg) return
        if (attempt >= SEND_ASSIST_ATTEMPTS) {
            if (!performSendAction()) flash(context().getString(R.string.kb_send_needs_service))
            return
        }
        val outcome = runCatching { ScreenDecryptService.sendInFocusedApp(sent, h.keyboardTop(), pkg) }.getOrDefault(SendOutcome.NOT_FOUND)
        if (outcome == SendOutcome.CLICKED) return
        handler.postDelayed({ assistedSend(sent, pkg, attempt + 1) }, SEND_ASSIST_DELAY_MS)
    }

    // ---------------------------------------------------------------- decrypt

    fun decrypt() {
        val h = host ?: return
        if (isPasswordField(h.editorInfo())) return
        if (cryptoLocked()) return
        val candidates = ArrayList<String>()
        val ic = h.inputConnection()
        if (ic != null) {
            ic.getSelectedText(0)?.toString()?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
            harvest(ic)?.text?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
        }
        clipboardText(context()).takeIf { it.isNotBlank() }?.let { candidates.add(it) }
        revealFrom(candidates.distinct()) { flash(context().getString(R.string.decrypt_failed)) }
    }

    private fun revealFrom(candidates: List<String>, onNothing: (() -> Unit)?) {
        crypto.execute {
            var shown = false
            for (candidate in candidates) {
                val opened = runCatching { SignalService.open(candidate) }.getOrNull() ?: continue
                shown = true
                handler.post {
                    when (opened) {
                        is SignalService.Opened.Text -> showReveal(opened.title, opened.text, opened.mine)
                        is SignalService.Opened.Event -> flash(context().getString(R.string.group_updated))
                    }
                }
                break
            }
            if (!shown && onNothing != null) handler.post { onNothing() }
        }
    }

    private fun showReveal(title: String, text: String, mine: Boolean) {
        val h = host ?: return
        dismissDialog()
        val header = (if (mine) context().getString(R.string.screen_you_to) + " " else "") + title
        val d = AlertDialog.Builder(h.dialogContext)
            .setTitle(header)
            .setMessage(text)
            .setPositiveButton(R.string.kr_copy) { _, _ ->
                com.kryptos.android.security.ClipboardGuard.copy(context(), text, null)
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        attachToKeyboardWindow(d)
        dialog = d
        runCatching { d.show() }
    }

    // ---------------------------------------------------------------- clipboard auto-decrypt

    private fun watchClipboard(context: Context) {
        if (clipListener != null) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val l = ClipboardManager.OnPrimaryClipChangedListener { if (autoDecryptOn()) autoDecryptClipboard(freshCopy = true) }
        cm.addPrimaryClipChangedListener(l)
        clipListener = l
        clipContext = context.applicationContext
    }

    private fun unwatchClipboard() {
        val l = clipListener ?: return
        (clipContext?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.removePrimaryClipChangedListener(l)
        clipListener = null
        clipContext = null
    }

    private fun autoDecryptClipboard(freshCopy: Boolean) {
        val h = host ?: return
        if (isPasswordField(h.editorInfo()) || dialog?.isShowing == true) return
        if (cryptoLocked(silent = true)) return
        val clip = clipboardText(context())
        if (clip.isBlank()) return
        crypto.execute {
            if (!SignalWire.mightHoldMessage(clip)) return@execute
            if (OwnCipherMarker.matches(clip)) return@execute
            val key = DecryptCacheKey.of(clip)
            if (!freshCopy && key == AppSettingsStore.keyboardHandledClip) return@execute
            if (SecureStore.keysLocked()) return@execute
            handler.post {
                if (dialog?.isShowing != true && !cryptoLocked(silent = true)) {
                    AppSettingsStore.keyboardHandledClip = key
                    revealFrom(listOf(clip), null)
                }
            }
        }
    }

    // ---------------------------------------------------------------- files / manager

    fun chooseFiles() {
        if (cryptoLocked()) return
        val contact = currentRecipient()
        if (contact == null) { flash(context().getString(R.string.kb_no_contacts)); return }
        val items = arrayOf(context().getString(R.string.files_gallery), context().getString(R.string.files_files))
        showList(context().getString(R.string.kr_toolbar_files), items, -1) { i ->
            val intent = FileSendActivity.intent(
                context(), gallery = i == 0, profile = SignalService.currentID.value,
                contact = contact.chat, host = host?.editorInfo()?.packageName,
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context().startActivity(intent) }
        }
    }

    fun openManager() {
        val intent = Intent(context(), MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context().startActivity(intent) }
    }

    // ---------------------------------------------------------------- helpers

    private fun context(): Context = host?.dialogContext?.applicationContext
        ?: throw IllegalStateException("keyboard host is not attached")

    private fun settingsReady(): Boolean {
        if (host == null) return false
        if (!AppSettingsStore.settingsAvailable()) { flash(context().getString(R.string.storage_unavailable)); return false }
        return true
    }

    private fun cryptoLocked(silent: Boolean = false): Boolean {
        val h = host ?: return true
        val locked = runCatching { AppLock.isCryptoSessionLocked(h.dialogContext) }.getOrDefault(true)
        if (locked && !silent) flash(context().getString(R.string.kb_locked))
        return locked
    }

    private fun flash(message: String) {
        val c = host?.dialogContext?.applicationContext ?: return
        Toast.makeText(c, message, Toast.LENGTH_SHORT).show()
    }

    private fun showList(title: String, items: Array<String>, checked: Int, onPick: (Int) -> Unit) {
        val h = host ?: return
        dismissDialog()
        val d = AlertDialog.Builder(h.dialogContext)
            .setTitle(title)
            .setSingleChoiceItems(items, checked) { di, i -> di.dismiss(); onPick(i) }
            .create()
        attachToKeyboardWindow(d)
        dialog = d
        runCatching { d.show() }
    }

    private fun attachToKeyboardWindow(d: AlertDialog) {
        val window = d.window ?: return
        val lp = window.attributes
        lp.token = host?.windowToken()
        lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
        window.attributes = lp
        window.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
    }

    private fun dismissDialog() {
        runCatching { dialog?.dismiss() }
        dialog = null
    }
}
