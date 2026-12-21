# Security Policy

flutter_native_callkit handles call ids, push payloads and caller labels for messengers, some of them end-to-end
encrypted. A leak of those values, or a way to ring, answer or end someone else's call, is a security bug.

## Reporting a vulnerability

- **Email**: kennt@calidalab.ai
- **Do not** open a public GitHub issue for a vulnerability.
- **Response**: within 72 hours.
- **Disclosure**: 90 days after the report, or earlier once a fix is released.

Please include what you found, how to reproduce it (device, OS version, steps or code), and what an attacker
could do with it.

## In scope

- Call ids, push nonces, labels, tokens or extra values reaching a log, a notification, the system call log,
  Recents, or disk (rules I-5 … I-7 in [AGENTS.md](AGENTS.md)).
- Another app ringing, answering, declining or ending a call, or opening the host over the lock screen
  (the plugin's Activities are not exported; the lock-screen grant lives in memory).
- A call shown, answered or kept alive against the user's action.

## Supported versions

Fixes go to `main` and the next 1.x release. Older releases are not patched: update to the latest 1.x.
