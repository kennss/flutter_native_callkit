# CONVENTIONS.md — code conventions for flutter_native_callkit

These apply to every source file in `lib/`, `ios/`, `android/`, `test/` and `example/`.
`probes/` follows them too, except that probe apps may log freely to the device console
(they never ship) — but never commit a log that holds an id, token or name.

## 1. File header (required)

Every source file starts with a header. Update `@lastUpdated` on **every** edit.
`@functions` lists the main types/functions with one line each; add notes for key
variables (units, ranges, gotchas). Generated and config files (pubspec, gradle, plist) are exempt.

Dart:
```dart
/// @file        call_event.dart
/// @description Sealed call events delivered from native code to Dart.
/// @author      Kennt Kim
/// @company     Calida Lab
/// @created     2026-12-18
/// @lastUpdated 2026-12-18
///
/// @functions
///  - CallEvent.fromMap(map): decodes one channel message; unknown kinds → null
```

Swift:
```swift
//
// @file        CallStore.swift
// @description Per-call records on one serial queue; the only owner of call state on iOS.
// @author      Kennt Kim
// @company     Calida Lab
// @created     2026-12-18
// @lastUpdated 2026-12-18
//
// @functions
//  - CallStore.report(id:extra:): adds a ringing record or returns busy / alreadyEnded
//
```

Kotlin:
```kotlin
/**
 * @file        CallStore.kt
 * @description Per-call records; the only owner of call state on Android.
 * @author      Kennt Kim
 * @company     Calida Lab
 * @created     2026-12-18
 * @lastUpdated 2026-12-18
 *
 * @functions
 *  - CallStore.report(id, extra): adds a ringing record or returns busy / alreadyEnded
 */
```

No per-file license notice: `LICENSE` and `NOTICE` cover the repository. Code taken from
another project keeps its copyright line in `NOTICE`.

## 2. Language and comments

- English only: comments, identifiers, strings, log lines, commit messages.
- Comments say **why** (the platform behaviour, the test that showed it: `// S-6 ③: …`,
  the design section: `// design §6.3`). Don't restate the code.
- `// TODO:` only with a matching file in `Docs/TO-DO/<source-file-name>.md`
  (Location, Current state, Why TODO, Future work). Prefer not to leave one.

## 3. Naming and layout

| | Dart | Swift | Kotlin |
|---|---|---|---|
| Files | `snake_case.dart` | `UpperCamel.swift`, one main type per file | `UpperCamel.kt`, one main type per file |
| Types | `UpperCamel` | `UpperCamel` | `UpperCamel` |
| Members | `lowerCamel` | `lowerCamel` | `lowerCamel` |
| Constants | `lowerCamel` | `static let lowerCamel` | `UPPER_SNAKE` in `companion object` / top-level `const val` |
| Package | `flutter_native_callkit` | module `flutter_native_callkit` | `com.calidalab.nativecallkit` |

- Channel names: `flutter_native_callkit/methods`, `flutter_native_callkit/events`.
  Method and event names are the Dart API names; event payloads are flat maps with a `kind` key.
- Dart public API lives in `lib/flutter_native_callkit.dart` (exports only); everything else in `lib/src/`.
- Units in names when a value has one: `ringTimeoutMs`, `tombstoneSeconds`.

## 4. Language versions and style

- Dart: SDK `^3.11.0`, `flutter_lints` plus `analysis_options.yaml` strict mode
  (`strict-casts`, `strict-inference`, `strict-raw-types`). `dart format` (line length 100). No `dynamic` in the public API.
  Events are a `sealed class` with `final class` subclasses; data classes are `@immutable` with `==`/`hashCode`.
- Swift: Swift 5 language mode, iOS 15.0 deployment target. `final class` by default, no force unwrap
  (`!`) or `try!` outside tests. Value types for snapshots.
- Kotlin: Kotlin 2.2, JVM target 17. No `!!` outside tests. `sealed interface` for events/results,
  `data class` for snapshots. Coroutines through structured scopes only — no `GlobalScope`.

## 5. State and threading

- **One owner of call state per platform: `CallStore`.** Nothing else holds per-call state
  (no "current call" globals — that was the root of upstream bugs). The plumbing of a call's requests in
  flight (the Telecom control, timers, waiting replies) is not state: it lives in one `CallSession` per id,
  made with the record and cleared in one place when the call ends or its add fails (design §7.7). Android's
  flow collectors of a call are the Telecom adapter's: one job per call, made and cancelled inside that
  call's addCall coroutine. The call service's start queue is static because it exists before the service does.
- iOS: `CallStore` mutates only on its own serial `DispatchQueue`; `CXProvider` is created with that
  queue as its delegate queue. Method-channel replies and event sends hop to the main thread.
- Android: `CallStore` mutates only on the main thread (`Dispatchers.Main.immediate`); core-telecom
  callbacks (`onAnswer`, `onDisconnect`, …) post to it and return within Telecom's 5 s limit.
  A call's coroutine is never cancelled to end a call — always `disconnect` (design §7.1, A-10).
- Every method-channel call is answered **exactly once**, on every path (success, error, timeout,
  engine detached). Write the reply first-class: a `Reply` wrapper that asserts single use.

## 6. Errors

- All failures surface as `CallKitException(code, message)` with
  `code ∈ {invalidId, invalidArgument, busy, alreadyEnded, unknownCall, platformRefused, unsupported, failed}`.
  Native code sends these exact strings; Dart maps unknown codes to `failed`.
- Validate ids at the boundary (lowercase UUID) on both sides; a bad id is `invalidId`, never a crash.
- Don't swallow errors silently: either they become an error code, an event, or a diagnostic log line
  (code/number only).

## 7. Logging (I-6)

- iOS: `os_log` with subsystem `com.calidalab.nativecallkit`; mark only non-identifying values
  `%{public}`. Android: `Log` with tag `NativeCallKit`.
- Allowed in logs: state names, error codes, durations, counts, the random per-call tag
  (`CallTag`, 4 hex chars, made when the record is created).
- **Never** in logs (any build): call id, push nonce, VoIP/FCM token, label/name, `extra` values,
  phone-number-like handles, IP addresses.
- Debug-only diagnostics go behind a compile-time flag (`#if DEBUG` / `BuildConfig.DEBUG`) and follow the same rule.

## 8. Privacy and storage (I-4, I-5, I-7)

- No files, `UserDefaults`, `SharedPreferences`, databases or caches for call data. Configuration is read
  from `Info.plist` / manifest / resources only.
- Notifications and Telecom/CallKit handles are anonymous; `updateLabel` changes only in-memory display.
- Android: `IncomingCallActivity` sets `FLAG_SECURE` and is excluded from recents screenshots.
  `PendingIntent`s are `FLAG_IMMUTABLE`, explicit components, not exported unless the platform needs it.

## 9. Tests

- Each behaviour in the design has a test; each bug fix starts with a failing test.
- Dart: `test/`, the method channel replaced with `TestDefaultBinaryMessenger` handlers.
- iOS: XCTest with protocol-based fakes for `CXProvider`, `CXCallController`, `PKPushRegistry` and the
  audio session — production code depends on the protocols, not the concrete classes.
- Android: JUnit + Robolectric; Telecom behind an interface so `CallStore` is tested without a device.
- No real ids, tokens or names in test data: generate UUIDs in the test.
- What only a device can show goes into the device test table (`example/` + design §12) with its S-/REQ id.

## 10. Commits

- Commit only when the owner asks; push separately when asked. Branch: `main`.
- Message: `<area>: <what changed and why>` (areas: `dart`, `ios`, `android`, `example`, `docs`, `probes`),
  citing design sections and test ids. No `Co-Authored-By`, no AI attribution.
