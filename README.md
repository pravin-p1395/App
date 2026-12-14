# ZYNDX Voice Recorder

## Build in Android Studio (Ladybug or newer)
1. Unzip, then File > Open the `ZyndxVoiceRecorder` folder.
2. Let Gradle sync (needs internet; install SDK 35 if asked; use JDK 17 or 21).
3. Build > Build APK(s). Output: `app/build/outputs/apk/debug/app-debug.apk`.

## Build without a computer
Upload the folder's contents (including `.github`) to a GitHub repository.
Open Actions > Build APK, then download `zyndx-debug-apk` from the finished run.

The Gradle wrapper script and jar are not included. With Gradle 8.9 installed, run `gradle assembleDebug`.

## Behavior and limits
- Files are in `Android/data/com.zyndx.voicerecorder/files/Music`. Uninstalling or clearing app data removes them.
- A segment is `.m4a.part` until finalized. After a crash or shutdown the unfinished one (up to 60 s) stays on disk,
  is not listed, and is usually not playable.
- There is a brief gap between segments while MediaRecorder restarts.
- Some phone makers stop background apps aggressively; set battery use to unrestricted.
- Recording never restarts by itself after reboot.

## Test on a phone
Deny permissions; record 3 minutes with the screen locked; swipe from Recents; pause and resume;
stop from the notification; record during a call; play, share and delete.
