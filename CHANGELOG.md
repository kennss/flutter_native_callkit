# Changelog

## 0.1.0 (unreleased)

- First version: CallKit + PushKit on iOS, core-telecom on Android (design 6th revision).
- Design 7th revision (independent review X-01…X-10): Android collects a call's Telecom flows outside
  addCall's block so addCall returns when Telecom ends the call, runs adds one at a time, ends the record
  before Telecom is disconnected, ends a call it could not show as failed; requests waiting for a call's
  add share its result; iOS answers every CallKit request within 10 s, joins a mute already asked for,
  re-arms the audio fallback after a late didDeactivate, and reports nothing for a push that needs no
  report and names no call; reportConnected needs an answer; a label change bumps seq; plugin
  notification ids come from NOTIFICATION_ID_BASE; new error code invalidArgument; ActionTimedOut.action
  is an enum.
- Device tests (iPhone, Galaxy): iOS sends no MuteChanged for a CallKit mute perform that changes
  nothing — iOS performs an app-requested mute a second time.
