# Field navigation and communications preview

## What this change delivers

This is an independently implemented **Android preview**, inspired by the public NOCTVRN
documentation reviewed on 7 December 2026. It is not a NOCTVRN port, a complete feature clone,
or an interoperability certification. No NOCTVRN code, images, maps or relay are used.
The iPhone and watch apps have not gained these features.

| Capability | TrailMind implementation | Boundary |
|---|---|---|
| 2D map | Existing licensed maps, tracks, routes, GPS, group and offline layers remain intact | Existing map-provider restrictions still apply |
| 3D terrain and routes | Map **3D terrain**, **More > 3D terrain & route**, or a route's **View route in 3D**. **Expand 3D view** opens full-screen terrain. Actual DEM heights, perspective camera, drag rotation, tilt/zoom, 2/4/8 km patches, 1:1 height scale | Not a tilted screenshot. No building/tree model, terrain textures, viewshed or terrain-aware lighting. Route overlays are deliberately visible through terrain; they are not line-of-sight results |
| Missing/offline terrain | Saved terrain loaded first; explicit **Load / refresh terrain** for missing tiles. Holes stay holes | Uses the existing bounded Mapzen Terrarium cache and honours offline-only mode. Cache eviction can remove terrain. No guarantee that an entire region is saved |
| Red/black | Map **Night**, or **Settings > Appearance > Red / black night mode**; preference survives restart | Dark palette, red-only final rendering and inverted raster backgrounds. System bars, permission prompts, keyboards and other apps may remain bright. Brightness is not changed |
| Phone-to-phone PTT | Explicit unicast to 1-4 peer IPv4 addresses on the same LAN/hotspot; same trip code. Hold/release/cancel PTT, 30-second limit, one of four channels | Not Wi-Fi Direct, internet relay, mesh routing or triangulation. No voice over LoRa. No tested Bluetooth PTT-button or watch remote-control integration |
| Phone/headset audio | Android 12+ communication-device selection, microphone permission, audio focus, explicit foreground audio session, mute on device loss | Framework implementation and emulator tests do not certify physical microphones, Bluetooth accessories, audio latency or locked-screen reliability |
| Replay and chat | Received audio only, memory-only ten-minute/40-clip/8 MiB replay; bounded session chat with receipt states | No cloud history. Cleared when leaving. A receipt is not a read receipt or proof all peers received it |
| Meshtastic | Native Bluetooth GATT and local TCP client API, configuration handshake, channel/key status, text, received positions and one-shot explicit GPS sharing | Experimental, not field-tested. No automatic location/SOS bridge. No radio configuration changes, firmware updates, private direct messages, TAK objects, files or voice |
| No hardware yet | Explicit in-memory radio simulation; real TCP loopback fake-device smoke test using the same codec | Simulation cannot transmit over RF, share actual GPS or create real map contacts. It does not prove BLE pairing or radio interoperability |

### Setup: LAN PTT

1. Both phones join the same TrailMind trip group. Keep the code private.
2. Connect both phones to the same Wi-Fi or phone hotspot. Internet is not needed.
3. Open **Comms** on both. Each enters the other phone's displayed local IPv4 address.
   Up to four peers can be entered, comma separated. UDP port **45872** must be reachable.
   Guest/client-isolated networks may block this. The phone's own addresses and loopback
   are refused: the phone would hear its own heartbeats and look like a live peer.
4. Tap **Connect LAN** and wait for an authenticated live peer. Phone clocks must agree
   within ten seconds. A heartbeat older than six seconds is not live.
5. Tap **Enable audio session**, grant microphone permission, then choose the phone or
   a connected headset as the communication device. Android 12 or later is required.
6. Select the same voice channel and hold **Hold to talk**. Release/cancel, leave the
   page or the app, lose the peer/audio route or reach 30 seconds to stop transmitting.
   The microphone is only used while this page is on screen; with the screen off or
   another app open, the session keeps listening but cannot transmit.
7. **Mute audio** stops listening and capture. **Disconnect & clear session**, ending
   the trip group, or the notification's Disconnect ends the session and clears replay/chat.

LAN packets use AES-256-GCM, random 96-bit nonces, a domain-separated HKDF key from the trip
code, authenticated timestamps and bounded replay rejection. This is shared-code group
authentication, **not individual identity authentication or a security audit**. Anyone
with the code can impersonate a peer. Voice is uncompressed 16 kHz, 16-bit mono PCM,
approximately 256 kbit/s plus overhead **per recipient**. It is intentionally LAN-only.
There is no claim of NOCTVRN's Opus, signed messages, key rotation or forward secrecy.

### Setup: Meshtastic

1. Obtain compatible radios and use the official Meshtastic app to set the legally
   appropriate region, radio settings and channel keys. Do not select frequencies/power
   on the basis of an emulator test.
2. Disconnect other clients from the radio. In **More > LoRa / Meshtastic**, choose a
   paired Bluetooth device or enter its Bluetooth MAC address. The GATT service must
   expose ToRadio, FromRadio and FromNum. TrailMind requests a 512-byte MTU but accepts
   smaller negotiated values; messages exceeding the actual write limit are explicitly
   refused rather than truncated, and the text stays in the box. Shorten it or use TCP.
3. Alternatively, connect to a radio's numeric local IPv4 address on TCP **4403**.
   The phone-to-radio TCP API is **not encrypted** and can carry radio configuration;
   use only a trusted LAN. Public IP addresses and DNS names are rejected.
4. Wait for the matching configuration-complete ID and local node information.
   Pick an enabled channel. Review the key warning before **every** broadcast. The
   confirmation covers the channel and settings it showed: if the radio disconnects or
   sends channel settings again before the packet goes out, the send is refused and you
   confirm again. This is checked again just before a queued send reaches the radio; a
   send dropped there stays on screen as `NOT SENT`.
5. Send at most **200 UTF-8 bytes**, not 200 characters. This conservative budget is
   below Meshtastic's application payload maximum. A five-second local send spacing
   reduces bursts but is **not** regional duty-cycle compliance; firmware enforces RF policy.
6. **Share current position once** requires a fix no older than one minute and explicit
   confirmation. No position is automatically forwarded from the Bluetooth trip group.
7. Received radio positions are separate map contacts, labelled `LoRa`, with fix age.
   A missing/future timestamp is unknown, not fresh. These contacts are not UWB peers.
8. Radio connections stop and session data clears when TrailMind is no longer visible.

`SUBMITTED TO RADIO`, `QUEUED BY RADIO`, `MESH ACK`, `UNCONFIRMED`, and radio errors
are distinct states. A broadcast acknowledgment can mean an observed rebroadcast,
not every recipient's delivery. It is never a person's read receipt.
Default and publicly known channel keys are labelled public. A secondary channel with no key
of its own is labelled as using the primary channel's key, as the firmware does. Even a custom key is
not proof that its holders keep it secret. Radio firmware/MQTT gateways can forward
messages independently of TrailMind. A malformed packet from the radio is skipped and
counted on the page rather than ending the connection.

## Public reference review

The review covered the homepage, every English help guide, FAQ, glossary, ATAK
capability table, privacy, terms, imprint, support and the milsim page.
These are **vendor claims**, not results of testing the unreleased NOCTVRN app.

| Sources | Findings and disposition |
|---|---|
| [Homepage](https://noctvrn.com/), [first steps](https://noctvrn.com/help/first-steps), [FAQ](https://noctvrn.com/help/faq), [glossary](https://noctvrn.com/help/glossary) | Accountless team codes, clear state labels and on-demand explanations informed this integration. Simulation is explicitly distinguished from real connectivity |
| [Map and markers](https://noctvrn.com/help/map) | 2D/3D, routes, markers, grids, offline maps, file imports and terrain tools. TrailMind already has GPX, routes, offline maps, grids, GPS and terrain; this preview adds elevation-based 3D without replacing those |
| [Light discipline](https://noctvrn.com/help/light-discipline) | Red, white-phosphor and green-phosphor modes, blackout/IR discipline. This preview adds only optional red/black, with no emission-control claim |
| [Push to talk](https://noctvrn.com/help/push-to-talk) | Nearby and relay voice, channels, memory-only replay, headset-loss silence and dedicated PTT controls. This preview implements the bounded LAN subset; relay/Wi-Fi Direct/hardware buttons are separate work |
| [Team](https://noctvrn.com/help/team) | Roles, freshness, direct messages, team boundaries and urgent status. TrailMind's existing trip groups/fall alerts/UWB remain; no new emergency-dispatch or individual-identity promise |
| [TAK server](https://noctvrn.com/help/tak-server), [ATAK](https://noctvrn.com/atak) | Mutual-TLS enrollment, CoT objects/chat, mission feeds, packages/files. **Not implemented**: needs a separately configured server, certificate lifecycle and interoperability fixtures, not a connection-shaped placeholder |
| [TAK without a server](https://noctvrn.com/help/tak-without-server) | Same-LAN TAK traffic and Meshtastic are distinct links. The direct-radio position/chat subset informed this preview; no ATAK mesh compatibility is claimed |
| [Light and terrain](https://noctvrn.com/help/light) | Nautical twilight, moon/terrain horizon, terrain lighting, viewshed and modelled radio coverage. Existing TrailMind daylight/weather remains; moon-horizon, viewshed and RF predictions are **not implemented** |
| [Mission](https://noctvrn.com/help/mission) | Plan/readiness/clock/track/review and desktop pairing. TrailMind already has routes, readiness, recording, return-time reminders and GPX export. Phase timelines, encrypted desktop pairing and mission feeds are **not implemented** |
| [Watches](https://noctvrn.com/help/watches) | Separate native Apple/Garmin applications and remote controls. Existing Wear OS/iPhone companions are unchanged; no new watch PTT claim |
| [Privacy](https://noctvrn.com/privacy), [terms](https://noctvrn.com/terms), [imprint](https://noctvrn.com/imprint), [support](https://noctvrn.com/support), [milsim](https://noctvrn.com/milsim) | Proprietary service access and diverse upstream data licences. No NOCTVRN service access, map harvesting, branding or assets. Hiking functionality, not military-specific workflows, is the focus |

The reference has inconsistencies worth preserving rather than silently resolving:
the glossary describes voice bridging differently from the PTT guide; LoRa feature
scope differs between direct-radio guides and app-mediated/firmware-specific descriptions;
marker sharing defaults differ; website analytics claims differ between FAQ and privacy.
None of these is used as evidence that TrailMind has the feature.

### Existing positioning is not Wi-Fi triangulation

The repository's Android trip-group implementation uses encrypted **Bluetooth LE
position sharing**, plus **UWB ranging** where supported. iPhone nearby sharing uses
Multipeer Connectivity. No Wi-Fi RTT multilateration implementation was found.
Shared GPS positions, BLE relaying, UWB ranging and LAN data transport are distinct.
Wi-Fi RTT would require compatible ranging responders and known reference positions.

### Meshtastic protocol and licensing references

- [Official client API](https://meshtastic.org/docs/development/device/client-api/):
  BLE service/characteristics, configuration exchange and 0x94/0xC3 stream framing.
- [Message schema](https://github.com/meshtastic/protobufs/blob/master/meshtastic/mesh.proto)
  and [channel schema](https://github.com/meshtastic/protobufs/blob/master/meshtastic/channel.proto):
  field-number/wire-format interoperability facts.
- [Encryption](https://meshtastic.org/docs/overview/encryption/) and
  [experimental audio](https://meshtastic.org/docs/configuration/module/audio/):
  common sub-GHz hiking radios are not the LAN voice transport.

TrailMind implements a small wire-format subset independently, without copying generated
protobuf classes, firmware source or schemas into the project. This is not a legal opinion;
review distribution/trademark/licensing requirements before a public release.

## Validation and release boundary

The repository tests cover:

- encrypted packet tampering, wrong keys, duplicate/expired packets and audio frame bounds;
- two real loopback UDP endpoints exchanging PCM payloads in both directions, chat and receipts;
- replay age/count/memory limits, clearing, and wiping expired audio that nothing reads;
- independently specified protobuf bytes, signed coordinates, public/default key warnings,
  Unicode byte limits, malformed/truncated/oversized frames and local-address restrictions,
  including refusing this phone's own address as a voice peer;
- a radio send waiting behind another operation is dropped, not sent, if its confirmation
  stops applying while it waits;
- real-height projection, interpolation, dateline wrapping and missing-terrain holes;
- Android red-mode preference/pixel checks and actual Canvas terrain rendering;
- Android TCP fake-radio configuration, refusal of a stale broadcast confirmation, outgoing
  text, acknowledgment and explicit simulation cleanup;
- the existing domain, Android unit and device regression tests.

Run from the repository root in PowerShell:

```powershell
.\gradlew.bat :core:test :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest :app:lintDebug
adb -s emulator-5580 install -r .\app\build\outputs\apk\debug\app-debug.apk
adb -s emulator-5580 install -r .\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb -s emulator-5580 shell am instrument -w com.trailmind.app.test/com.trailmind.app.RedesignInstrumentation
```

Use an isolated test emulator. Read `PASS:`/`FAIL:` from the instrumentation runner:
adb's exit code alone is not a test result. The fake radio uses emulator loopback TCP
4403 only; it does not transmit to hardware.

### Testing on a phone that has the Google Play app

A debug build can't update an app installed from Google Play, because Play App Signing uses a
different key. Replacing it would mean uninstalling, which deletes the hikes and routes on the
phone. Build a copy that installs next to it instead (quote the `-P` argument in PowerShell):

```powershell
.\gradlew.bat '-Ptrailmind.sideBySide=true' :app:assembleDebug :app:assembleDebugAndroidTest
adb -s <serial> install -r .\app\build\outputs\apk\debug\app-debug.apk
adb -s <serial> install -r .\app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb -s <serial> shell am instrument -w com.trailmind.app.fieldtest.test/com.trailmind.app.RedesignInstrumentation
```

It appears as **TrailMind Test** (`com.trailmind.app.fieldtest`), starts with empty data and
never reads the Play app's. The debug receiver is
`com.trailmind.app.fieldtest/com.trailmind.app.debug.DebugReceiver`. While both are installed:

- Trip-group invite links and the Strava sign-in return can open either app, so Android asks
  which one. Connect Strava in the Play app.
- Leave *Watch companion* off in TrailMind Test: both apps would compete for the watch's
  Bluetooth link.
- `scripts\e2e.ps1` and `scripts\e2e-features.ps1` refuse a side-by-side APK; rebuild without
  the property before running them.
- Remove it with `adb uninstall com.trailmind.app.fieldtest.test` and
  `adb uninstall com.trailmind.app.fieldtest`. The Play app is not touched.

To test the update itself on the Play install, with its data kept, release to the Play
**internal testing** track ([Publishing on Google Play](google-play.md#6-release-path)).

### Recorded verification

- Core and Android unit suites: **246 tests (core 228, app 18), zero failures/errors/skips**.
- Debug app and instrumentation APKs built successfully. Android lint completed with no
  errors and six warnings: five in unchanged code/configuration and a momentary PTT
  touch-control accessibility warning. Assistive-technology PTT operation still needs
  device validation; it is not included in the emulator approval.
- Signed release bundle (versionCode 4, 0.3.0) built and `jarsigner`-verified. Its merged
  manifest declares no microphone foreground-service type; `CommsService` is `mediaPlayback`.
- Release-build emulator end-to-end script: **49 passed, 0 failed, 3 skipped** (two
  release-only cache checks and the watch, by design). The Environment Agency LiDAR service
  sometimes fails squares; the corridor check waits out the 30-second retry and taps Resume.
- Galaxy Z Fold 7 (TrailMind Test build): red/black mode, 3D terrain, Comms page,
  radio simulation and audio-output labels. With a trip group and LAN link, *Enable audio
  session* asked for the microphone, started `CommsService` in the foreground as
  `mediaPlayback`, kept it running after Home, and the notification's *Disconnect* stopped
  it with no crash. Reopening showed the session ended with replay and chat cleared.
- Emulator: in-app *Disconnect & clear session* stopped the service; the simulated radio
  showed its channel and key labels; the fall-alarm screen opened in red/black after an
  SOS text to a fictional number. After the second QA review's fixes: entering the
  emulator's own address showed "10.0.2.16 is this phone. Enter the other phone's address.",
  a genuine peer address still opened the LAN session, and a simulated broadcast through the
  confirmation cleared the text and showed the simulated mesh acknowledgment.
- API 36 read-only emulator: the framework runner printed `PASS:` for existing regressions,
  red-mode preference/pixels (including nested raster contrast), real Canvas terrain,
  loopback TCP radio handshake/text/ack and simulation cleanup.
- Native UI: checked red/black after process restart and full-screen real DEM/route
  rendering. The tested 4 km patch reported 100% terrain available after explicit loading,
  then reopened from cache with offline-only enabled, including after process restart.
  This is evidence for that patch only, not guaranteed regional/offline coverage.
- Phone-width UI: checked scrolling communications controls, explicit simulation consent,
  the `SIMULATION - no radio or RF transmission` status and public-key warning. Leaving
  the app cleared the simulated channel configuration. Full-screen terrain rotation and
  system-bar-safe credits were also checked on the larger display.
- Independent QA reviewed the public reference and implementation, identified six issues
  that were corrected, independently passed **18 targeted tests**, and gave bounded
  approval for the documented experimental Android preview, not hardware certification.

**Still required before relying on this outdoors:** two-phone acoustic PTT tests,
microphone/output route verification, wired/USB/Bluetooth accessory loss/reconnection,
calls/audio-focus interruptions, background/screen-lock/battery-saver tests, two-radio
BLE pairing/configuration, RF send/receive, congestion/duty-cycle and realistic range
tests. Simulation cannot certify any of those. Carry independent navigation and
emergency communication. No “100% reliable” or full NOCTVRN-parity claim is made.

A three-model panel review (Fusion harness) followed the QA review. Fixed from it:

- one malformed radio packet no longer ends the session; it is skipped and counted;
- a secondary channel with no key uses the primary key, as the firmware does;
- the communications service always enters the foreground before it stops, and the unused
  microphone foreground-service type was removed (capture only happens on screen);
- a denied Bluetooth permission no longer blocks choosing the audio output;
- the fall-alarm screen follows red/black mode;
- the documentation now notes that radio TCP on port 4403 is not encrypted.

A second QA review of those fixes found four more issues, now fixed:

- a broadcast confirmation is tied to the radio link and channel settings it showed, so a
  reconnect or new channel key in between refuses the send instead of using the new key;
- expired replay audio is wiped every second while connected, not only when replay is read;
- the phone's own addresses and loopback are refused as voice peers, so the phone can't hear
  its own heartbeats and report a false live peer;
- a radio send that Bluetooth refuses (too large or queue full) keeps the text in the box
  and adds no message line.

The follow-up QA check found that a send could still wait in the radio queue after its
confirmation stopped applying. Now fixed: Bluetooth and TCP sends go through one queue with
one operation at a time. Each queued send is checked again on the main thread immediately
before the radio receives it. Settings the radio sends are applied before the next queued
operation starts. A send that no longer matches is dropped and marked `NOT SENT`.

Known limitations still open from that review:

- While an audio session is listening, Android treats the phone as in a call. Notification
  sounds, including the fall alarm and trip-group alerts, may be replaced by a short tone
  without vibration. Test this first on a real phone before relying on both together.
- Any audio-focus loss (for example a phone call) mutes the session until you re-enable it.
- A Bluetooth headset can be reported as unavailable while its call link starts, which mutes
  the session.
- Two people talking at once share one playback queue and will sound garbled.
- A second finger on the PTT button can keep it transmitting until all fingers lift, up to
  the 30-second limit.
- The radio's 10-second timeout can expire during a Bluetooth PIN prompt: pair the radio in
  Android settings first.
- The launch splash and toasts keep system colours in red/black mode.
