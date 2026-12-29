# Kaeni acceptance gate

Rule (2026-12-29): no Kaeni build is described as ready, stable, or
"100% tested", and no download is recommended, until every applicable
item below has current evidence for that exact APK. An item that cannot
be proven in the available environment stays **UNPROVEN**; it is never
silently treated as passed. The user is not the quality tester.

Evidence levels, strongest first:

1. **DEVICE** — executed on a real Android phone (install/upgrade,
   microphone, speaker, lock screen, OEM battery behaviour).
2. **EMULATOR** — executed in an Android emulator (UI, service,
   lifecycle, intents; not proof of microphone/speaker/OEM behaviour).
3. **ROBOLECTRIC** — Android framework shadows on the JVM.
4. **UNIT** — pure-logic tests, fuzz/property and golden tests.
5. **STATIC** — build, lint, manifest/APK inspection.

A lower level never substitutes for a higher one where the behaviour
depends on hardware, OEM policy, or a third-party app.

## Checklist

| # | Area | Acceptance behaviour | Minimum evidence |
|---|------|----------------------|------------------|
| A1 | Install / upgrade | Fresh install opens; upgrade over the previous release keeps settings, keys, memory, reminders, wake samples and downloaded models/voice (same applicationId, no data wipe). | DEVICE for data preservation; EMULATOR for install mechanics |
| A2 | Cold / warm open | Cold start reaches the face without crash/ANR; warm reopen and `singleTop` relaunch do not duplicate service or reset state. | EMULATOR |
| A3 | Settings | Settings open/close, every card renders in RTL, switches/sliders persist, no API key is shown over a secure lock. | EMULATOR + ROBOLECTRIC |
| A4 | Diagnostics | «افحص كائني» reports mic/service/models/voice/wake truthfully and «انسخ آخر أخطاء» copies a local, secret-free log. | EMULATOR for UI; DEVICE for truth of mic/models |
| A5 | Foreground service | Service starts within the foreground deadline, survives task removal per settings, stops only on explicit stop, restarts after process death/boot/update when enabled. | EMULATOR + DEVICE (MIUI) |
| A6 | Wake while locked | Enrolled wake phrase wakes over a secure lock, screen turns on, command is heard. | DEVICE |
| A7 | Wake while unlocked | Wake phrase works from another app without stealing the screen unnecessarily. | DEVICE |
| A8 | No self-opening | While the user holds/uses the unlocked phone, with no tap and no wake phrase, the face never opens by itself (TV speech, notifications, service restarts included). | DEVICE; UNIT/ROBOLECTRIC for the gate logic |
| A9 | Microphone / STT | Midad offline hearing transcribes Egyptian speech; Google hearing failure falls back to Midad; mic-busy/revoked permission fails spoken, never silent. | DEVICE for audio; UNIT for fallback routing |
| A10 | Brain, no key | With no API key and downloaded models, general questions are answered offline; with nothing downloaded, guidance is spoken, never silence. | DEVICE for model runtime; UNIT for routing |
| A11 | Brain, providers | With keys, provider exhaustion/errors fall back to offline brain; apologies are not saved as context; wrong key / no network produce clear spoken errors. | UNIT with fakes; DEVICE for live providers |
| A12 | Egyptian TTS | Downloaded Egyptian voice is preferred over non-Egyptian device TTS; pronunciation of common Egyptian words/numbers is acceptable to the user's ear. | DEVICE (ear); UNIT golden phoneme tests |
| A13 | No cut-off speech | No answer is cut mid-word/mid-sentence by sleep scheduling, actions, or fallback loops; failure messages are spoken in full. | UNIT/ROBOLECTRIC for sequencing; DEVICE for audible result |
| A14 | Open apps | «افتح ديدي» opens installed DiDi; other named apps open; a genuinely missing app gets a full spoken message, never a false "not installed". | EMULATOR with a stub target + DEVICE for DiDi |
| A15 | Reminders / alarm | Reminder is stored, fires at its time, is spoken, and is consumed only after confirmed delivery; phone alarm/timer intents are correct. | EMULATOR/ROBOLECTRIC + DEVICE for exact timing |
| A16 | Memory | Remember/recall/forget works, retrieval is relevant, secrets are refused, memory survives upgrade. | UNIT + EMULATOR persistence |
| A17 | Tasks / confirmation | Multi-step plans execute in order; send/delete/pay/buy steps require explicit confirmation and never run on a leaning or ambiguous reply. | UNIT + EMULATOR |
| A18 | Accessibility | Optional service reads screen, taps/scrolls/types only when enabled, dangerous labels are gated, stop is immediate, password/payment screens are not read or stored. | EMULATOR for mechanics; DEVICE for real apps |
| A19 | Stability | No crash/ANR in the acceptance run; memory stays bounded with models loaded; idle battery drain is acceptable on the user's phone. | EMULATOR soak + DEVICE battery |
| A20 | Lifecycle | Rotation, lock/unlock, screen off/on, permission revoke/grant, service kill/restart, and app update re-arm do not crash, self-open, or lose data. | EMULATOR + DEVICE |

## Automated gate (must all pass for the candidate)

- `assembleDebug` (phone ABI) and the emulator-flavour APK build.
- `lintDebug` with zero errors.
- All unit tests, including fuzz/property and golden tests for:
  wake gate, speech/action sequencing, app aliases (DiDi), Egyptian
  number words and phoneme goldens, memory/secrets, task confirmation,
  brain routing/fallback, reminder delivery policy.
- Robolectric tests for Activity/Service/receiver lifecycle where the
  shadows are faithful.
- Instrumentation tests compile (`assembleDebugAndroidTest`) and, when
  an emulator/device is available, run green there.
- APK inspection: applicationId, version, ABIs, signature, manifest
  queries/permissions, no Microsoft/cloud TTS code path.

## Release rule

- Any **FAIL** → fix, rebuild, rerun the whole gate.
- Any **UNPROVEN** item that needs a device/emulator → the build is a
  candidate only. Report the unproven items by name. Do not recommend
  downloading it and do not call it 100% tested.
- Only a candidate with every item proven at its minimum evidence
  level may be recommended to the user.
