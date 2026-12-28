# Harbor build of the LiveKit Android SDK

This fork exists for the first of the changes below. Harbor's Monitor connects one LiveKit `Room` per
camera in a single process, and from LiveKit 2.24.0 on (WebRTC m144) the remote audio crackles as
soon as two rooms play at once. The fork stops LiveKit from sharing one audio processing module (APM) between
rooms. It also carries crash fixes for closing a room. Everything else is upstream, unchanged.

Branches are named `harbor/v<upstream tag>`, each starting at that tag; the one in use is
`harbor/v2.29.0`, published from its head as `co.harbor:livekit-android:2.29.0-harbor.<n>` to
`https://maven.pkg.github.com/Harbor-Systems/android-shared`. Changes reach it through pull requests
from topic branches. The fork's `main` only mirrors upstream and is never published.

## The problem

`RTCModule.peerConnectionFactoryManager` installed `CustomAudioProcessingFactory`'s
`ExternalAudioProcessingFactory` in every `PeerConnectionFactory`. On the native side that factory
hands out one static, process-wide APM (`default_processor_ptr` in
`external_audio_processing_factory.cc`), so every room's factory gets the same instance.

Since WebRTC m144 the APM's `maximum_internal_processing_rate` defaults to 32 kHz, and its render
stream is processed and written back into what plays. With two rooms, two playout threads call the
same APM every 10 ms: a probe on the render path saw `numFrames=320, numBands=2` (32 kHz) from two
threads at about 100 calls a second each, and the audio crackled. With one room, or with the second
room disconnected, it is clean. LiveKit 2.23.1 (WebRTC m137) did not crackle.

Upstream reports: [livekit/libwebrtc#372](https://github.com/livekit/libwebrtc/issues/372) (the
native cause) and
[livekit/client-sdk-android#1105](https://github.com/livekit/client-sdk-android/issues/1105) (an
option to skip the shared factory).

## The change

`peerConnectionFactoryManager` no longer calls `setAudioProcessingFactory(...)`, so each
`PeerConnectionFactory` builds WebRTC's built-in APM of its own (echo cancellation, noise
suppression, gain control and the high-pass filter stay on). `RTCModuleAudioProcessingTest` in
`livekit-android-test` fails if the call comes back.

What it costs: `LiveKitOverrides.audioOptions.audioProcessorOptions` and custom audio processors
(`AudioProcessingController`) no longer have any effect, because the factory they plug into is no
longer installed. The Monitor uses neither. The providers stay, because `Room` and
`LocalAudioTrack` still inject the controller.

## Crash fixes when a room closes

These faults abort the whole app from native code, and upstream's `main` still has them (checked
2026-12-28, after 2.32.0).

- **`Room.release()` closes the peer connections before the factory.** `Room` reports `DISCONNECTED`
  before it closes its engine, and `RTCEngine` marks itself closed before it closes its peer
  connections. A `release()` that arrives in between found `disconnect()` returning at once and
  disposed the `PeerConnectionFactory`, and with it the worker thread the live audio streams post to:
  a SIGSEGV or SIGBUS in `AudioEncoder` or `AudioTrackJavaThread`. `release()` now calls
  `RTCEngine.closePeerConnections()` first. `RoomReleaseMockE2ETest` covers it.
- **The encryption state observers ignore a state that arrives after the track was cleared**, which
  closing the room does, instead of throwing on `publication.track!!`
  ([livekit/client-sdk-android#1108](https://github.com/livekit/client-sdk-android/issues/1108)).
  `E2EEManagerTest` covers it.
- **Closing the room disposes its frame cryptors, before the factory.** Each one has a thread that
  posts to the factory's signaling thread. Nothing disposed them, so they outlived the factory: a
  SIGSEGV in `FrameCryptorTransformer`, and a few threads leaked with every room. `E2EEManagerTest`
  and `RoomReleaseMockE2ETest` cover it.
- **The microphone stops after the peer connections close**, not before. WebRTC could be starting the
  recorder of a connection that was still open, and its `WebRtcAudioRecord` aborts with an
  `AssertionError` when the recorder is gone. `RoomReleaseMockE2ETest` covers it.

## Moving to a new upstream tag

1. `git fetch upstream --tags`, then `git switch -c harbor/v<tag> v<tag>`.
2. Cherry-pick the commits of the current `harbor/v…` branch that are not upstream (this file, the
   APM change and the crash fixes with their tests, and the publishing coordinates); bump
   `VERSION_NAME` to `<tag>-harbor.1`.
3. Run `./gradlew :livekit-android-test:testDebugUnitTest`; `RTCModuleAudioProcessingTest` must
   pass, and so must `RoomReleaseMockE2ETest` and `E2EEManagerTest`. Run
   `./gradlew :livekit-android-sdk:detektRelease`: the release baseline keys two findings on
   `peerConnectionFactoryManager`'s source text, so if the tag changed that function, update those
   two entries in `livekit-android-sdk/detekt-baseline-release.xml` (regenerate with
   `detektBaselineRelease` and keep only the `RTCModule` lines).
4. Check the WebRTC version the tag pulls (`io.github.webrtc-sdk:android-prefixed` in
   `gradle/libs.versions.toml`). LiveKit 2.29.1 and later are on WebRTC 150, where a remote video
   track recreated at join can lose its sink and stay black
   ([livekit/libwebrtc#330](https://github.com/livekit/libwebrtc/pull/330)); do not move past 2.29.0
   until that fix is in the WebRTC build the tag uses.

The `protocol` submodule's URL is relative (`../protocol.git`), which from this fork points at a
repository Harbor does not have. Clone with
`git config submodule.protocol.url https://github.com/livekit/protocol.git` before
`git submodule update --init`.

## When to drop the fork

When LiveKit ships either a per-factory APM (libwebrtc #372) or an SDK option to skip the shared
factory (client-sdk-android #1105), and the crash fixes are upstream too, move LiveKitViews back to
`io.livekit:livekit-android` and archive this fork.
