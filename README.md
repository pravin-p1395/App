# Snap

## Build in Android Studio (Ladybug or newer)
1. Unzip, then File > Open the `ZyndxVoiceRecorder` folder.
2. Let Gradle sync (needs internet; install SDK 35 if asked; use JDK 17 or 21).
3. Build > Build APK(s). Output: `app/build/outputs/apk/debug/app-debug.apk`.

## Build without a computer
Upload the folder's contents (including `.github`) to a GitHub repository.
Open Actions > Build APK, then download `zyndx-debug-apk` from the finished run.

The Gradle wrapper script and jar are not included. With Gradle 8.9 installed, run `gradle assembleDebug`.

## Behavior and limits
- One continuous recording with no parts. It is written as .ts (video) or .aac (voice), then converted to .mp4/.m4a
  and the raw file removed.
- At about 3.75 GB, or when the chosen folder's storage is nearly full, recording continues in a new file in
  phone storage, and then splits every 3.75 GB. There is a short gap at each switch. It stops when the phone is
  nearly full. A file without room to convert stays .ts/.aac.
- Without a chosen folder, files are in `Android/data/com.zyndx.voicerecorder/files/Music`. With one, they are in its
  ZYNDX subfolder, hidden from galleries by .nomedia (file managers can still see them).
- No live camera preview. Quality sizes are estimates.
- Some phone makers stop background apps aggressively; set battery use to unrestricted.
- Recording never restarts by itself after reboot.

## Test on a phone
Deny permissions; record voice and video for 3 minutes with the screen locked; swipe from Recents; pause and resume;
stop from the notification; record during a call; play, share and delete.
