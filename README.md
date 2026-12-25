# Dialogue Cutter

[Download the latest APK](https://github.com/Dargeron/dialogue-cutter/releases/latest/download/Dialogue-Cutter.apk). Uninstall any earlier version first, because releases have different signatures.

An Android app (8.0 and newer) that takes a movie and its subtitles, removes the stretches in which nobody speaks, and saves a shorter MP4 with matching subtitles. Everything happens on the device.

## Using it

1. Choose a movie. MP4 and MKV work best. The file needs an index, which almost all have.
2. Add one or more SRT files. UTF-8, UTF-16, GB18030, Big5 and Windows-1252 are recognised. The lines of all files count.
3. Set the shortest silence to take out (10 s) and how much to keep before and after each line (2 s). The film on screen shows what stays; touch it to read a line.
4. Choose the sound tracks to keep, a folder and a method, and press **Cut and save**.

| Method | Picture | Cuts | Time |
| --- | --- | --- | --- |
| Exact cuts (default) | Encoded again as H.264, at any height | Accurate to the frame | Up to about as long as the new movie |
| Quick copy | The original H.264 or HEVC, untouched | Each scene starts at the keyframe before it, so some more silence stays | Minutes |

AAC sound is copied. Other kinds are converted to AAC, or kept as they are if the device cannot decode them (Dolby Digital and DTS); the app says so next to the track.

Results are named after the movie: `Movie (dialogue cut).mp4`, `Movie (dialogue cut).zh-Hans.srt`. Existing files are never overwritten.

An export runs in a foreground service. It goes on when the app is closed, the screen is off or the tablet is turned, and after an interruption it continues from its last finished piece of five minutes. Android 15 and newer limit such work to six hours a day unless the app is opened.

Exact cuts need free space for about twice the new movie, quick copy for once. The app checks before it starts.

## How it works

- `cut`: planning, subtitles, file names and the sound-cutting arithmetic. Plain Java.
- `media`: `SourceReader` reads movies with Media3's extractors; `VideoEncoder` encodes five-minute pieces with Media3 Transformer; `AudioConverter` converts sound; `QuickPlan` finds clean places to cut; `Assembler` and `Mp4Writer` write the result in one pass, directly into the chosen folder.
- `job`: the export, its stored state, its temporary files and the service.
- `ui`: one activity, the film view, and the stored choices.

Every output time is computed from the plan, not from the measured length of encoded pieces, so rounding cannot add up over hundreds of cuts.

## Building

JDK 17 or newer, Gradle 8.9 or newer and Android SDK 35:

    gradle testDebugUnitTest assembleRelease

The engine tests cut generated movies about 160 times each and measure the offset between picture and sound. They need `ffmpeg` and are skipped without it. Encoders and decoders exist only on a device and are not covered.

Builds are signed with the key named by `APPS_KEYSTORE` (PKCS12), `APPS_KEYSTORE_PASSWORD` and `APPS_KEY_ALIAS`, and with Android's debug key if these are not set. GitHub signs releases with the secret `APPS_SIGNING` if it is set, and with a throwaway key otherwise; see [AGENTS.md](AGENTS.md).

Releases with a throwaway signature cannot update each other: uninstall the old version first.

## Credits

The typeface is [Barlow](https://github.com/jpt/barlow), under the SIL Open Font License (`app/src/main/assets/barlow-license.txt`).
