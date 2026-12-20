package com.kryptos.android.security

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import com.kryptos.android.KryptosApp
import com.kryptos.android.core.CachePurge
import com.kryptos.android.keyboard.TypingMemory
import com.kryptos.android.pgp.PgpService
import com.kryptos.android.screen.ScreenDecryptService
import com.kryptos.android.signal.AppSettingsStore
import com.kryptos.android.signal.SignalService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

object DataWipe {
    // In the merged build the app data directory is shared with the keyboard (HeliBoard: dictionaries,
    // layouts, settings), so only the Kryptos data is wiped: its stores under files/, the legacy
    // Kryptos preferences, and the regenerable cache / no_backup directories.
    private val SWEPT_DIRS = listOf("cache", "no_backup")
    private val KRYPTOS_FILE_DIRS = listOf("kryptos", "kryptos-history", "kryptos-files")

    private val count = MutableStateFlow(0)
    val wipes: StateFlow<Int> = count.asStateFlow()

    fun wipe(context: Context) {
        val app = context.applicationContext
        count.update { it + 1 }
        CachePurge.purgeAll()
        TypingMemory.forgetAll()
        clearClipboard(app)
        ClipboardGuard.forget()
        ScreenDecryptService.turnOff()
        SignalService.eraseAndReinit {
            PgpService.eraseAllStorage()
            CachePurge.purgeAll()
            TypingMemory.forgetAll()
            sweep(app)
        }
        runCatching { PgpService.ensureInitialized() }
        runCatching { AppSettingsStore.resealCodes() }
        revokeRuntimePermissions(app)
        KryptosApp.scope.launch(Dispatchers.IO) { releaseKeyboard(app) }
    }

    /**
     * The standalone Kryptos app used to disable its own keyboard component during a panic wipe so
     * the system would switch away from it. In the merged build the keyboard is HeliBoard, the
     * user's everyday keyboard, so it is deliberately left untouched; everything that held
     * sensitive data (typing memory, caches, keys, clipboard) is wiped above.
     */
    fun restoreKeyboard(@Suppress("UNUSED_PARAMETER") context: Context) = Unit

    private fun releaseKeyboard(@Suppress("UNUSED_PARAMETER") context: Context) = Unit

    private fun revokeRuntimePermissions(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        runCatching {
            context.revokeSelfPermissionsOnKill(listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    private fun clearClipboard(context: Context) {
        runCatching {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("", ""))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) cm.clearPrimaryClip()
        }
    }

    private fun sweep(context: Context) {
        val data = runCatching { File(context.applicationInfo.dataDir) }.getOrNull() ?: return
        for (name in SWEPT_DIRS) {
            runCatching { File(data, name).listFiles()?.forEach { erase(it) } }
        }
        for (name in KRYPTOS_FILE_DIRS) {
            runCatching { File(data, "files/$name").listFiles()?.forEach { erase(it) } }
        }
        runCatching {
            File(data, "shared_prefs").listFiles()?.filter { it.name.startsWith("kryptos") }?.forEach { erase(it) }
        }
    }

    private fun erase(target: File) {
        if (target.isDirectory) {
            target.listFiles()?.forEach { erase(it) }
        }
        target.delete()
    }
}
