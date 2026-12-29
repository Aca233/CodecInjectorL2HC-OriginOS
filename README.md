# CodecInjector

An LSPosed module for Xiaomi phones running HyperOS 4 that injects vendor Bluetooth codecs into the
system Bluetooth stack as software encoders, with spatial audio rendered by the phone's own Dolby
Spatializer or Huawei HVS 1.5 and head tracking driven by the earbuds:

| Earbuds | Codec | Spatial audio | Head tracking |
|---|---|---|---|
| Samsung Galaxy Buds | SSC 48 kHz, SSC UHQ 96 kHz | Dolby Spatializer | turn and nod, from the Galaxy Buds manager's session |
| Apple AirPods | AAC-ELD 48 kHz | Dolby Spatializer | turn and nod, over HyperOS' own AirPods channel |
| Huawei FreeClip 2 | L2HC 2.0 48/96 kHz, up to 960 kbps (tiers above the earbud's declared 320) | Huawei HVS 1.5 (48 kHz, HD spatial audio) | follow/fixed, IMU over Huawei's MBB session |

Tested with Galaxy Buds4 Pro, AirPods Pro 3 and Huawei FreeClip 2.

## Features

### Samsung Seamless Codec (Galaxy Buds)

- **SSC 48 kHz and SSC UHQ 96 kHz.** Registered as vendor codec index 18 with codec ID
  `0x00000001030075ff`, negotiated the way Samsung's stack does it and encoded on the CPU. The
  bitrate adapts to the transmit queue, or is fixed from developer options.
- **Open SSC encoder.** SSC is CELT (the music codec of Opus) with a few changes: its own 22-band
  modes, a 24-bit range coder, no post-filter tapset, per-frame TF and allocation rules and a 4-byte
  frame header. The module encodes it with its own implementation on libopus (`third_party/opus`,
  `codec-ssc/src/main/cpp/open`); no Samsung code is included. Verified with Galaxy Buds4 Pro at
  every bitrate (UHQ 584/291/152 kbps, 48 kHz 192/128/88 kbps).
  [Coding loss benchmark](docs/ssc-benchmark.md): at 291–584 kbps every 1/3 octave from 25 Hz to
  48 kHz stays within 0.3 dB of the input, loudness unchanged; 152 kbps (the lowest adaptive step)
  is band-limited to 16 kHz by the format.
- **Galaxy Buds manager integration.** Its 360 audio, head tracking and UHQ ("advanced sound
  quality") switches drive this implementation; UHQ is stored per device.

### Apple AAC-ELD (AirPods)

- **AAC-ELD.** Apple's AAC-ELD (vendor `0x004c`, codec `0x8001`) is registered as vendor codec index
  17 with codec ID `0x0000008001004cff`, with the profile Apple sources send (48 kHz stereo,
  480-sample frames, 265 kbps CBR, Apple's AU framing). It is encoded with the FDK AAC encoder that
  the Bluetooth stack already contains.
- **HyperOS' AirPods page.** The system spatial audio switch is replaced by a drop-down for ours
  (off, fixed, head tracking; per device), and the AAC switch is removed (switching it with AAC-ELD
  active leaves the stream silent).

### Huawei L2HC 2.0 (FreeClip 2)

- **L2HC 2.0 at 48 kHz and 96 kHz.** Registered as vendor codec index 16 with codec ID
  `0x0000004c37027dff` (vendor `0x027d`, codec `0x4c37`), 24-bit, negotiated the way Huawei's
  stack does it. The sample rate follows the system "Bluetooth audio sample rate" developer option
  and is remembered across connections; switching it renegotiates and restarts the session
  automatically, with no need to reconnect.
- **Native stack encoding path.** Reuses the stack's own Huawei `libl2hcV2.so` encoder and sends
  packets through the stack's normal enqueue path — no offload and no separate direct channel. The
  encoder is loaded from `/data/misc/bluetooth/libl2hcV2.so` when present, otherwise from the copy
  bundled in the APK.
- **Bitrate steps.** A new "L2HC playback quality" setting in developer options, with the same
  wording as LDAC's:

| Setting | Bitrate | Relative to the earbud's declared capability |
|---|---|---|
| Adaptive bitrate | 960 → 640 → 320 → 192 kbps | starts at the top step, steps down on ACL congestion and recovers after a long clean run |
| Prefer audio quality (960) | 960 kbps | standard L2HC tier, above the earbud's declared 320 kbps |
| Prefer audio quality (640) | 640 kbps | standard L2HC tier, above the earbud's declared 320 kbps |
| Balanced | 320 kbps | highest step within the declared capability |
| Prefer connection | 192 kbps | within the declared capability |

- **Capability ceiling and tiers above the earbud's declaration.** L2HC 2.0 defines an eight-step
  bitrate ladder (960/640/528/320/256/192/144/96 kbps), so 640 and 960 are standard L2HC rates —
  not an overclock of the codec. The FreeClip 2's CIE declares only 320/192/144 kbps (mask `0x0160`)
  and 24-bit depth; it never declares 640 or 960, so selecting those tiers makes **the earbud** run
  above its declared capability. That proved stable in testing, but is not guaranteed on other
  earbuds. The early ABORT after roughly 32 frames was caused by the CIE advertising a sample-rate/
  bitrate combination (`0x0F70`) the earbud had never declared, not by the bitrate itself; 96 kHz and
  960 kbps are both verified stable now. According to third-party reviews, the FreeClip 2 can also
  reach 1500 kbps on HarmonyOS NEXT, but that tier needs earbud-side capability negotiation, a vendor
  property, UHD configuration and controller-specific firmware support that this phone does not
  provide — it is not reachable from the host alone. For a conservative setup, choose 320 kbps or the
  adaptive step.

### Huawei HVS 1.5 high-definition spatial audio (FreeClip 2)

- **Phone-side HVS 1.5 rendering.** Huawei's HVS 1.5 library is applied in the L2HC path before
  encoding, using Huawei's `libaudio_hvs_1_5.so`, HRTF/reverb data and room profiles. It works at
  48 kHz stereo; 96 kHz L2HC sessions bypass HVS. Modes are off, follow (head tracking) and fixed.
  Scene presets are default, audiobook, cinema and concert hall; they are mapped to Huawei's room
  profiles, including automatic wearing-mode selection for FreeClip 2 (half-in-ear, with 25 room
  entries across five wearing modes).
- **Head tracking over Huawei's MBB session.** The earbuds' IMU orientation is received through
  Huawei's MBB SPP protocol and applied as the HVS quaternion in follow mode. Follow/fixed switching,
  wearing detection (both earbuds required for tracking), pause/resume and origin reset are handled
  in the Bluetooth process.
- **Huawei SmartAudio integration.** The module hooks the Huawei SmartAudio app
  (`com.huawei.smartaudio`, tested with 2.0.7.321) via DexKit to expose the 高清空间音频 (HD spatial
  audio) card without requiring Huawei's AAM service: off / follow / fixed, the four scene presets,
  and the sound-quality preference (声音质量优先 / 连接质量优先) and dual-connection mutex follow the
  Bluetooth process's L2HC/HVS state. The Bluetooth process remains the single source of truth.
- **HVS assets and fallback.** A complete external HVS group is preferred:
  `/data/misc/bluetooth/libaudio_hvs_1_5.so` plus `/data/misc/bluetooth/hvs/` containing
  `hrtfConfig.bin`, `reverbConfig.bin`, `hvs_config.xml` and `room_00.bin`–`room_24.bin`. The group
  is validated as a whole and is never mixed across groups. On the `main` branch, if the external
  group is missing or incomplete, the built-in closed-source HVS library and assets from the APK are
  extracted to `/data/misc/bluetooth/hvs_builtin` and used instead. If neither group is usable, HVS
  is disabled fail-closed and the SmartAudio path falls back to ordinary/independent spatial audio
  when available. The `oss` branch has no built-in HVS assets.

### Spatial audio and head tracking

- **Rendering.** Before encoding, the PCM goes through the phone's Dolby Spatializer, used through
  the AIDL audio effect HAL as the system Spatializer uses it. Huawei L2HC sessions may instead use
  the HVS 1.5 stage described above when HVS is enabled.
- **Head pose.** The earbuds' orientation becomes a head yaw (turning) and pitch (nodding):
  - Galaxy Buds: read from the Galaxy Buds manager's own SPP session.
  - AirPods: the motion service is subscribed over the AACP channel HyperOS' Bluetooth service
    (`com.xiaomi.bluetooth`) already holds, so its own AirPods features keep working.
  - Huawei FreeClip 2: read from Huawei's MBB SPP session for HVS 1.5 head tracking.
- **Recentering** follows AOSP's head tracking processor: once the head has been still for 6 s
  (within 10.5 degrees), that direction becomes forward and the stage glides there at up to
  0.8 rad/s. Pitch is measured against gravity where the earbud's frame allows it, so the stage stays
  level in the room. HVS has its own follow/fixed mode and origin reset.
- **System Spatializer (optional `spatializer-zn` module).** With the KernelSU module in
  `spatializer-zn/` (Zygisk Next, audio HAL only), HyperOS' own Spatializer also renders to these
  software codecs. Multichannel content such as Dolby Atmos 7.1.4 from Apple Music is then rendered
  before any downmix, the earbuds' head pose drives it, and HyperOS' Dolby and MiSound effects
  apply. The module's own Dolby stage steps aside while the system Spatializer is active. The
  earbuds' spatial audio setting selects the matching HyperOS sound effect (on: Dolby, off:
  original sound): the Galaxy Buds manager's 360 audio switch, or the AirPods page's mode. See
  [docs/spatializer.md](docs/spatializer.md).
- **The Galaxy Buds manager owns the sound effect, as on One UI** (with `spatializer-zn`, while
  SSC is in use):
  - **Settings:** Sound → Sound quality and effects says "正在使用 Galaxy Buds 音效" and opens the
    Buds manager's Sound quality and effects page instead of MiSound.
  - **Security app, video toolbox floating window:** the Dolby button is hidden, and Sound
    enhancement (音效增强) shows the Buds' 360 audio and head tracking switches, set through the
    Buds manager.
  - Without `spatializer-zn`, HyperOS' own sound effect controls are left alone.

### Android Settings

- Developer options list SSC, AAC-ELD and L2HC as Bluetooth codecs, with playback quality settings
  for both SSC and L2HC.
- The device details page labels the codec in use.

## Branches, build variants and CI

- **`oss`** — source-only development branch for upstream PRs. It carries no closed-source Huawei
  HVS library or assets and sets `hvsBuiltinAssets=false` in `gradle.properties`. External HVS
  assets can still be supplied on the device.
- **`main`** — self-use/release branch. It is synced from `oss` by GitHub Actions and adds the
  closed-source HVS library/assets and `hvsBuiltinAssets=true`; it is built with the bundled HVS
  group.
- `build.gradle` accepts `-PhvsBuiltinAssets=true|false`; the branch default comes from
  `gradle.properties`.

GitHub Actions runs:
- `OSS CI` on pushes and PRs to `oss`: rejects tracked closed HVS assets, requires
  `hvsBuiltinAssets=false`, runs unit tests and builds a no-asset debug APK.
- `Sync OSS to Main` on pushes to `oss`: merges `oss` into `main`, restores the closed HVS assets
  and `hvsBuiltinAssets=true` from the previous `main`, then builds the bundled-asset debug APK.
- `Main Build` on `main` pushes/manual runs: builds the bundled-asset debug APK.

## Supported devices

**Only Xiaomi HyperOS 4 (Android 17, API 37) on arm64 is supported**, with LSPosed (libxposed API 102).
Other ROMs, including other Android 17 builds, are not supported: the module relies on HyperOS
specifics, such as the Dolby Spatializer in Xiaomi's audio HAL, the audio HAL's handling of A2DP
software sessions, HyperOS Settings' developer options, device and AirPods pages, HyperOS' AirPods
service, and the MiniDebugInfo in Xiaomi's Bluetooth stack.

Within HyperOS 4, nothing is tied to one build: Bluetooth stack targets (including the FDK encoder)
are resolved by symbol name at runtime from MiniDebugInfo, the Galaxy Buds manager's and Huawei
SmartAudio's obfuscated methods are located by DexKit, and the AirPods motion service is found by
name, so system and app updates do not need new offsets. Huawei SmartAudio hooks have been tested
against version 2.0.7.321; unresolved targets are skipped without affecting other features.

## Requirements

- Nothing beyond this repository for SSC and AAC-ELD: both encoders are built from source.
- L2HC uses Huawei's `libl2hcV2.so`, provided in this repository under
  `app/src/main/jniLibs/arm64-v8a/`. A device-local copy at
  `/data/misc/bluetooth/libl2hcV2.so` takes priority when present.
- High-definition spatial audio uses Huawei's closed-source HVS 1.5 library and data files. They are
  bundled only on `main` (under `app/src/main/jniLibs/arm64-v8a/` and
  `codec-l2hc/src/main/assets/hvs/`); `oss` deliberately does not include them. On `oss`, place the
  complete external group at `/data/misc/bluetooth/libaudio_hvs_1_5.so` and
  `/data/misc/bluetooth/hvs/` to use HVS, or let the module fall back to ordinary spatial audio.
- Android SDK platform 37, NDK `30.0.16138531`, CMake 4.1.2, JDK 25.

## Build and install

```sh
./gradlew assembleDebug                 # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest             # Java unit tests
scripts/host-tests.sh                   # native unit tests on the host (clang, ASan/UBSan)
```

Use `-PhvsBuiltinAssets=false` to build a no-bundled-HVS variant from `main`, or
`-PhvsBuiltinAssets=true` to force the bundled path when assets are present.

Enable the module in LSPosed with the scope:

| Package | For |
|---|---|
| `com.android.bluetooth` | the codecs, Dolby spatial audio, HVS 1.5 and L2HC/MBB |
| `com.android.settings` | codec list, quality setting, device label, AirPods page |
| `com.samsung.accessory.budsunitemgr` | Galaxy Buds4 / Buds4 Pro manager: head tracking and switches |
| `com.samsung.accessory.paranmgr` | Galaxy Buds3 Pro manager: head tracking and switches (not yet verified with the earbuds) |
| `com.xiaomi.bluetooth` | AirPods head tracking |
| `com.huawei.smartaudio` | Huawei SmartAudio app: HD spatial audio card, scene presets, quality preference and SPP proxy |
| `system` (System Framework) | the earbuds' spatial audio setting drives HyperOS' sound effect; the Settings sound effects entry may open the Buds manager's page |
| `com.miui.securitycenter` | the video toolbox floating window: Dolby hidden, the Buds' 360 audio and head tracking in Sound enhancement |

Then restart Bluetooth, the Galaxy Buds manager, `com.xiaomi.bluetooth` and Huawei SmartAudio
(or reboot). LSPosed does not add new scope entries to a module that is already enabled: after an
update that adds one, tick it by hand.

For a manual external HVS installation, the Bluetooth process must be able to read the complete
group at `/data/misc/bluetooth/libaudio_hvs_1_5.so` and `/data/misc/bluetooth/hvs/`:

```text
/data/misc/bluetooth/libaudio_hvs_1_5.so
/data/misc/bluetooth/hvs/hrtfConfig.bin
/data/misc/bluetooth/hvs/reverbConfig.bin
/data/misc/bluetooth/hvs/hvs_config.xml
/data/misc/bluetooth/hvs/room_00.bin ... room_24.bin
```

A complete group is required; the module does not mix files between external and built-in groups.

## Keep Galaxy Wearable and the Galaxy Buds manager running

Galaxy Buds head tracking, the 360 audio switch and the UHQ switch run inside the Galaxy Buds manager
(`com.samsung.accessory.budsunitemgr`), which needs Galaxy Wearable to stay alive. One UI keeps these
apps alive in the background; HyperOS does not, and kills them soon after they leave the foreground.
When the manager is killed, head tracking stops until it starts again. SSC audio itself, Dolby
spatial audio and the UHQ setting already applied keep working, since they run in the Bluetooth
process.

So, for **both Galaxy Wearable and Galaxy Buds**:

1. Settings → Apps → Manage apps → the app → turn **Autostart** on.
2. In the same page → Battery saver → **No restrictions**.
3. Optionally lock the app in the recent apps screen.

Or keep them alive by any other means you prefer (for example a background-keeping module). When
the manager does restart, the module restores the last 360 audio and head tracking switches and
re-attaches head tracking by itself.

AirPods need nothing like this: HyperOS' own AirPods service is a system app that stays running.
Huawei SmartAudio also needs to be installed for its UI integration; L2HC and HVS audio run in the
Bluetooth process.

## Layout

```
core/                     codec-independent core
  src/main/cpp/           Bluetooth stack hooks, codec plugin registry, Dolby HAL stage, HAL
                          session restart, runtime symbol resolution
  src/main/java/          PortRuntime, BluetoothHost, framework codec types, Settings codec list,
                          head tracking (HeadYaw, HeadTracker, PoseLink)
codec-ssc/                SSC with Galaxy Buds: codec plugin, encoder pipeline, Buds manager and
                          Settings quality bridges, Buds pose tap
codec-aeld/               AAC-ELD for AirPods: codec plugin, FDK encoder, AU/RTP packetizer, AACP
                          motion session, AirPods settings page
codec-l2hc/               L2HC 2.0 for Huawei earbuds: codec plugin, Huawei vendor encoder binding,
                          48/96 kHz negotiation, bitrate ladder and adaptation, HVS 1.5 stage,
                          MBB/SPP head-tracking client, Huawei SmartAudio bridge, Settings quality bridge
app/                      LSPosed entry and the native library linking the core and the codecs;
                          HVS closed-source library/assets are present only on main
spatializer-zn/           optional KernelSU module (Zygisk Next, audio HAL): system Spatializer on
                          software A2DP; see docs/spatializer.md
scripts/host-tests.sh     native host tests of all modules (src/test/cpp)
hidden-api/               compile-only stubs of hidden framework APIs (not packaged)
tools/                    probes (Dolby HAL client, FDK AAC-ELD encoder, SSC reference/trace,
                          SSC coding-loss benchmark)
third_party/              xz-embedded, AOSP audio effect AIDL NDK code (see third_party/README.md)
docs/                     architecture, HVS/SmartAudio port notes and verification
```

See [docs/architecture.md](docs/architecture.md), [docs/verification.md](docs/verification.md),
[docs/spatializer.md](docs/spatializer.md) (system Spatializer on software A2DP),
[docs/ssc-benchmark.md](docs/ssc-benchmark.md) (coding loss of the open SSC encoder),
[docs/hvs-port.md](docs/hvs-port.md) and [docs/smart-audio-port.md](docs/smart-audio-port.md).

## Acknowledgements

- The AirPods AACP and motion protocol facts come from the research of
  [LibrePods](https://github.com/librepods-org/librepods),
  [HyperPods-X](https://github.com/YeFeng233/HyperPods-X), aap-head-tracker and HeadTracker.
  This project's implementation is its own.
- The recentering logic follows AOSP's `libheadtracking` (Apache License 2.0); see
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

## License

Copyright (C) 2026 wxxsfxyzm

This program is free software: you can redistribute it and/or modify it under the terms of the GNU
General Public License as published by the Free Software Foundation, either version 3 of the License,
or (at your option) any later version. It is distributed in the hope that it will be useful, but
WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR
PURPOSE. See [LICENSE](LICENSE) for details, and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for
the third-party components.

The proprietary Huawei `libl2hcV2.so` and, on `main`, the closed-source HVS library/assets are not
covered by the GPL; they are not present in the `oss` branch.

### Additional permission under GNU GPL version 3 section 7

If you modify this Program, or any covered work, by linking or combining it with libraries, services
and applications that are part of the Android system or the device vendor's system image or that the Program runs inside of
(including the Bluetooth stack, the audio HAL and its audio effects such as the Dolby Spatializer,
Android Settings and the Galaxy Buds manager application), or with a modified version of any of
those, containing parts covered by the terms of their own licenses, the licensors of this Program
grant you additional permission to convey the resulting work. Corresponding Source for a non-source
form of such a combination need not include the source code of those libraries, services and
applications; it shall include the source code for the parts of this Program used as well as that of
the covered work.

## Disclaimer

This is an independent project for interoperability. It is not affiliated with, endorsed by or
supported by Samsung, Apple, Huawei, Xiaomi, Dolby or Google. Samsung, Galaxy Buds, Apple, AirPods,
Huawei, FreeClip, L2HC, Xiaomi, HyperOS, Dolby and Android are trademarks of their respective owners.
Use it at your own risk.