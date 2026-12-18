# CLAUDE.md — flutter_native_callkit

@AGENTS.md
@CONVENTIONS.md

## Claude Code specifics

- Answer the owner (Kennt) in Korean; everything written into the repository is English.
- Before touching a native file, read the matching design section (§6 iOS, §7 Android) and the
  confirmation test it cites in §15.4. Quote the section in the change description.
- Device logs: iPhone logs come from `sudo log collect` (ask the owner to run it with `!`);
  read Swift diagnostics with `os_log("%{public}@")` — `NSLog` interpolation is redacted.
  Android: `adb logcat -s NativeCallKit`. Never paste ids, tokens or names from a log into a file or a message.
- Locked-iPhone PushKit tests need a production-push build (Ad Hoc / TestFlight): a development-signed
  build gets a sandbox VoIP token, and the SnowChat server sends to production APNs only.
- Reviews: run a static reviewer and a dynamic (flow-simulation) reviewer as separate agents (Opus).
- Keep the probe apps in `probes/` out of every plugin build and test run.
