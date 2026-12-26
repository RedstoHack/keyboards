// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.kryptos

import android.content.Context
import android.os.IBinder
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.kryptos.android.keyboard.KeyboardCrypto
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.utils.getPlatformDialogThemeContext

/**
 * Connects the HeliBoard toolbar with the Kryptos encryption logic ([KeyboardCrypto]).
 * Toolbar buttons send the KeyCode.KRYPTOS_* codes, [handle] runs the matching action.
 */
object KryptosBridge {
    private var host: KeyboardCrypto.Host? = null

    @JvmStatic
    fun attach(ime: LatinIME) {
        val h = object : KeyboardCrypto.Host {
            override val dialogContext: Context get() = getPlatformDialogThemeContext(ime)
            override fun inputConnection(): InputConnection? = ime.kryptosRealInputConnection()
            override fun editorInfo(): EditorInfo? = ime.currentInputEditorInfo
            override fun windowToken(): IBinder? = ime.kryptosWindowToken()
            override fun prepareEdit() = ime.kryptosPrepareEdit()
            override fun keyboardTop(): Int = ime.kryptosKeyboardTop()
            override fun refreshToolbar() = ime.kryptosRefreshToolbar()
            override fun composeActive(): Boolean = ComposeField.on
            override fun composeText(): String = ComposeField.text()
            override fun composeClear() = ComposeField.clear()
        }
        host = h
        ime_ = ime
        KeyboardCrypto.attach(h)
    }

    private var ime_: LatinIME? = null
    private var switching = false

    fun currentIme(): LatinIME? = ime_

    @JvmStatic fun composeConnection(ime: LatinIME): InputConnection? = ComposeField.connection(ime)

    @JvmStatic fun composeActive(): Boolean = ComposeField.on

    fun isComposeOn(): Boolean = ComposeField.on

    fun toggleCompose() {
        val ime = ime_ ?: return
        if (isPasswordField(ime.currentInputEditorInfo)) return
        val want = !ComposeField.on
        runCatching { com.kryptos.android.signal.AppSettingsStore.keyboardCompose = want }
        switching = true
        try {
            ime.kryptosPrepareEdit()
            ComposeField.set(ime, want)
            ime.kryptosRestartInput()
        } finally {
            switching = false
        }
        ime.kryptosRefreshToolbar()
    }

    private fun isPasswordField(info: EditorInfo?): Boolean {
        val t = info?.inputType ?: return false
        val cls = t and android.text.InputType.TYPE_MASK_CLASS
        val v = t and android.text.InputType.TYPE_MASK_VARIATION
        return (cls == android.text.InputType.TYPE_CLASS_TEXT && (v == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            v == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || v == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) ||
            (cls == android.text.InputType.TYPE_CLASS_NUMBER && v == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    @JvmStatic
    fun detach() {
        ime_ = null
        host?.let { KeyboardCrypto.detach(it) }
        host = null
    }

    @JvmStatic fun onStartInput(info: EditorInfo?) {
        KeyboardCrypto.onInputStarted(info)
        if (!switching) ComposeField.onInputStarted(info?.packageName)
    }

    @JvmStatic fun onStartInputView(ime: LatinIME) {
        KeyboardCrypto.onInputViewShown(ime)
        if (switching) return
        val wanted = runCatching { com.kryptos.android.signal.AppSettingsStore.keyboardCompose }.getOrDefault(false) &&
            !isPasswordField(ime.currentInputEditorInfo)
        ComposeField.setInitial(wanted)
        ime.window?.window?.decorView?.post { ComposeField.refresh(ime) }
    }

    @JvmStatic fun onFinishInputView() = KeyboardCrypto.onInputFinished()

    fun isStegoEnabled() = runCatching { KeyboardCrypto.isStegoEnabled() }.getOrDefault(false)

    fun isSendAfterEncryptEnabled() = runCatching { KeyboardCrypto.isSendAfterEncryptEnabled() }.getOrDefault(false)

    /** @return true if [code] was a Kryptos action (and has been handled) */
    @JvmStatic
    fun handle(code: Int): Boolean {
        if (!KeyCode.isKryptos(code)) return false
        if (host == null) return true
        runCatching {
            when (code) {
                KeyCode.KRYPTOS_COMPOSE -> toggleCompose()
                KeyCode.KRYPTOS_ENCRYPT -> KeyboardCrypto.encrypt()
                KeyCode.KRYPTOS_DECRYPT -> KeyboardCrypto.decrypt()
                KeyCode.KRYPTOS_CONTACT -> KeyboardCrypto.chooseContact()
                KeyCode.KRYPTOS_PROFILE -> KeyboardCrypto.chooseProfile()
                KeyCode.KRYPTOS_STEGO -> KeyboardCrypto.toggleStego()
                KeyCode.KRYPTOS_STEGO_MODE -> KeyboardCrypto.cycleStegoMode()
                KeyCode.KRYPTOS_SEND -> KeyboardCrypto.toggleSendAfterEncrypt()
                KeyCode.KRYPTOS_FILES -> KeyboardCrypto.chooseFiles()
                KeyCode.KRYPTOS_APP -> KeyboardCrypto.openManager()
                KeyCode.KRYPTOS_AUTO_DECRYPT -> KeyboardCrypto.toggleAutoDecrypt()
            }
        }
        return true
    }
}
