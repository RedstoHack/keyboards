package com.kryptos.android.keyboard

import android.content.Context

/**
 * True when the keyboard of this package (HeliBoard, which hosts the Kryptos toolbar) is the
 * currently selected system keyboard. In the merged build the keyboard and Kryptos share one
 * package, so the check is the same as it was for the standalone Kryptos keyboard.
 */
internal fun kryptosKeyboardSelected(context: Context): Boolean = runCatching {
    val current = android.provider.Settings.Secure.getString(
        context.contentResolver,
        android.provider.Settings.Secure.DEFAULT_INPUT_METHOD,
    ) ?: return false
    android.content.ComponentName.unflattenFromString(current)?.packageName == context.packageName
}.getOrDefault(false)
