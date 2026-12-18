//
// @file        Log.swift
// @description Diagnostics through os_log (subsystem com.calidalab.nativecallkit). Only fixed texts, state
//              names, error codes, counts, durations and the random call tag may be passed — never an id,
//              nonce, token, label, extra value or a port name (I-6). Values are logged as public so the
//              lines stay readable; that is why only allowed values may reach this type.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18
//
// @functions
//  - Log.info(_:) / Log.error(_:): one line, public
//

import os

enum Log {
    private static let logger = Logger(subsystem: "com.calidalab.nativecallkit", category: "callkit")

    static func info(_ text: String) {
        logger.log("\(text, privacy: .public)")
    }

    static func error(_ text: String) {
        logger.error("\(text, privacy: .public)")
    }
}
