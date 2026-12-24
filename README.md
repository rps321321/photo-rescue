# Photo Rescue

An Android app for scanning printed photo albums with a phone camera, built for the Redmi A3.

- Takes a burst of full-quality frames of each print and keeps every one unmodified.
- Stores everything in `Documents/PhotoRescue` on the phone. Photos are never uploaded.
- Copies to an SD card or USB drive and checks each copy.
- `pc-tools/Verify photos.bat` checks a folder copied to a PC (needs Python 3.11 or newer).
- The network is used only to download app updates from this repository's releases.

Build with `./gradlew assembleDebug`. To publish, raise `versionCode` and `versionName` in `app/build.gradle.kts`, commit, then run `./release.sh "What changed"`.
