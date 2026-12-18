/**
 * @file        ProbeApplication.kt
 * @description Application of the Telecom probe: starts ProbeCore before any component runs, so
 *              a process started by a broadcast, the service or an activity has one call store.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - ProbeApplication.onCreate(): ProbeCore.init
 */

package com.calidalab.nativecallkit.telecom_probe

import android.app.Application

class ProbeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ProbeCore.init(this)
    }
}
