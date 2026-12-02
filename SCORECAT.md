# ScoreCat fork of flutter_compress

This fork exists because ScoreCat's FlutterFlow app (`project-balance-rfs8cs`) installs it as a **git dependency pinned to a
commit** on the `scorecat/2.0.1-hdr` branch / `scorecat-2.0.1-hdr.N` tags. FlutterFlow builds fetch that commit on every export
and store build. **Do not delete this repository, make it private, or force-push/delete the `scorecat/*` branch or tags** —
any of those breaks every FlutterFlow build of the app.

Changes on top of upstream 2.0.1 (`446659d`), Android only (`android/src/main/kotlin/com/compress/all/flutter_compress/`):
1. Output video is always H.264 (`MimeTypes.VIDEO_H264`), and the export runs as a `Composition` with
   `HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL`. Upstream relies on Media3's default `KEEP_HDR`, which silently switches an
   H.264 request to HEVC-HDR on phones with an HEVC HDR encoder (e.g. Galaxy S26 10-bit HLG recordings).
2. `SizeMath` sizes on display axes (rotation-aware), so portrait clips get a 720-pixel short side.
3. The pre-cancel latch is re-checked after the job registers and before `transformer.start`.
4. Media3 is pinned to **1.9.2**, the version the app resolves through `video_player_android` 2.12.2 (app 17.12.75 and
   later). Media3 1.9 removed the `EditedMediaItemSequence` constructor the 1.4.1 build called, so every Android compress
   in those builds crashed with `NoSuchMethodError` (`CompressionEngine.kt:318`). The engine now uses the deprecated
   `EditedMediaItemSequence.Builder(item)`, the only 1.9 replacement that keeps the source's own tracks (the
   non-deprecated builders force track types and add generated silence), reads `ExportResult.approximateDurationMs`,
   and keeps the no-argument `DefaultMuxer.Factory()`, which since 1.9 writes through `InAppMp4Muxer` instead of the
   platform `MediaMuxer`. **Whenever the app's resolved Media3 changes, move this pin to match and re-run the device
   output checks**: Gradle resolves Media3 upward, so the app can run this plugin against a Media3 it was never
   compiled or tested against.
5. `supportsCbr` asks the encoders Media3 will choose from (`EncoderSelector.DEFAULT`: hardware ones, when the phone has
   any) instead of every encoder on the phone. The app always passes `targetSizeMB`, so upstream requests constant bitrate
   as soon as any H.264 encoder offers it, and the export fails with code 4003 when the hardware encoder doesn't. On the
   Galaxy A14, A15 and A16 5G and the Moto G (2025) only the software encoder has constant bitrate, and only since
   Android 15, so on those phones no video could be prepared at all.

Context: ScoreCatTeam/scorecat-app#463 (Android score-video uploads). Upstream: https://github.com/chenkaiHere/flutter_compress (MIT).
