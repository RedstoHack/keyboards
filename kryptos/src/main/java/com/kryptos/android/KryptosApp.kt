package com.kryptos.android

import android.app.Application
import com.kryptos.android.files.ImageDecodeService
import com.kryptos.android.keyboard.EmojiData
import com.kryptos.android.keyboard.SuggestionEngine
import com.kryptos.android.security.DataWipe
import com.kryptos.android.signal.AppSettingsStore
import com.kryptos.android.store.SecureStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

/**
 * Kryptos process-level initialisation.
 *
 * In the merged HeliBoard + Kryptos build the process' Application class is HeliBoard's `App`,
 * which calls [initialize] from its `onCreate`. The class still extends [Application] so the
 * standalone behaviour is unchanged if it is ever declared as an application class again.
 */
class KryptosApp : Application() {

    companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        @Volatile private var initialized = false

        fun initialize(app: Application) {
            if (initialized) return
            if (ImageDecodeService.inIsolatedProcess()) return
            initialized = true
            SecureStore.init(app)
            runCatching { AppLanguage.applyProcessLocale() }
            Security.removeProvider("BC")
            Security.addProvider(BouncyCastleProvider())
            purgeLegacyPlaintext(app)
        }

        private fun purgeLegacyPlaintext(app: Application) {
            Thread {
                runCatching { DataWipe.restoreKeyboard(app) }
                runCatching { AppSettingsStore.resealCodes() }
                runCatching { SuggestionEngine.migrateLegacyPlaintext() }
                runCatching { EmojiData.migrateLegacy() }
                runCatching { SecureStore.retireLegacyPrefs() }
                runCatching { SecureStore.purgeObsolete() }
                runCatching { AppSettingsStore.purgeObsolete() }
                runCatching { SecureStore.resealLegacy() }
                runCatching { SecureStore.migrateKeyPolicyIfNeeded() }
            }.apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        }
    }

    override fun onCreate() {
        super.onCreate()
        initialize(this)
    }
}
