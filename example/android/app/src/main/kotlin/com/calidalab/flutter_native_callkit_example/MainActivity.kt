/**
 * @file        MainActivity.kt
 * @description Host activity of the flutter_native_callkit example: attachHost registers it as the host (design §7.4)
 *              and shows it over the keyguard only while the plugin's grant is not none (design §7.3).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-21 (1.1.0: NativeCallKit.attachHost replaces registerHost + the grant listener, whose
 *              setShowWhenLocked crashed on API 26)
 *
 * @functions
 *  - MainActivity.onCreate: attachHost
 */

package com.calidalab.flutter_native_callkit_example

import android.os.Bundle
import com.calidalab.nativecallkit.NativeCallKit
import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeCallKit.attachHost(this)
    }
}
