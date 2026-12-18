/**
 * @file        MainActivity.kt
 * @description Host activity of the flutter_native_callkit example: registers itself as the host (design
 *              §7.4) and shows over the keyguard only while the plugin's grant is not none (design §7.3).
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - MainActivity.onCreate: registerHost, follow the grant
 *  - MainActivity.applyGrant(state): setShowWhenLocked from the grant
 */

package com.calidalab.flutter_native_callkit_example

import android.os.Bundle
import com.calidalab.nativecallkit.AcceptGrant
import com.calidalab.nativecallkit.NativeCallKit
import io.flutter.embedding.android.FlutterActivity

class MainActivity : FlutterActivity() {
    private val grantListener = AcceptGrant.Listener { applyGrant(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeCallKit.registerHost(this)
        val grant = NativeCallKit.acceptGrant(this)
        grant.addListener(grantListener)
        applyGrant(grant.state)
    }

    private fun applyGrant(state: AcceptGrant.State) {
        setShowWhenLocked(state != AcceptGrant.State.NONE)
    }

    override fun onDestroy() {
        NativeCallKit.acceptGrant(this).removeListener(grantListener)
        super.onDestroy()
    }
}
