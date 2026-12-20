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
            override fun inputConnection(): InputConnection? = ime.currentInputConnection
            override fun editorInfo(): EditorInfo? = ime.currentInputEditorInfo
            override fun windowToken(): IBinder? = ime.kryptosWindowToken()
            override fun prepareEdit() = ime.kryptosPrepareEdit()
            override fun keyboardTop(): Int = ime.kryptosKeyboardTop()
            override fun refreshToolbar() = ime.kryptosRefreshToolbar()
        }
        host = h
        KeyboardCrypto.attach(h)
    }

    @JvmStatic
    fun detach() {
        host?.let { KeyboardCrypto.detach(it) }
        host = null
    }

    @JvmStatic fun onStartInput(info: EditorInfo?) = KeyboardCrypto.onInputStarted(info)

    @JvmStatic fun onStartInputView(ime: LatinIME) = KeyboardCrypto.onInputViewShown(ime)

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
