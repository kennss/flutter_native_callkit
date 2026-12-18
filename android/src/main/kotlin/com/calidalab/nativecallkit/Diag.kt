/**
 * @file        Diag.kt
 * @description Diagnostics through android.util.Log with the tag NativeCallKit. Only fixed texts, state
 *              names, error codes, counts, durations and the random call tag may be passed — never an id,
 *              nonce, token, label, extra value or an endpoint name (I-6).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - Diag.info(text) / Diag.error(text): one line; silent under JVM unit tests
 */

package com.calidalab.nativecallkit

import android.util.Log

object Diag {
    private const val TAG = "NativeCallKit"

    fun info(text: String) {
        runCatching { Log.i(TAG, text) }
    }

    fun error(text: String) {
        runCatching { Log.e(TAG, text) }
    }
}
