# App Dating Uninstaller

Swipe through the apps on your Android phone like a dating app: left to remove, right to keep. Then review the rejects and uninstall them one after another.

The app installs under the name **App Cull**.

## What it does

- Shows each user-installed app as a card with its icon, install and update dates, APK size and where it came from. System apps are left out.
- Swipe or use the buttons to keep or remove, with undo. Your choices are saved, so you can stop and carry on later.
- If you grant usage access, cards also show when each app was last used, and the least recently used apps come first.
- The summary lists everything marked for removal, and you can untick anything you want to keep after all.
- Can save each app's APK to `Download/AppCull` before removing it (on by default). If an APK can't be saved, that app is left alone.
- Android asks you to confirm every uninstall.

**Uninstalling an app deletes its data. The backup only saves the APK files, not the data.** Apps that are installed as split APKs are saved as several files in one folder.

## Permissions

| Permission | Why |
| --- | --- |
| `QUERY_ALL_PACKAGES` | List the installed apps |
| `REQUEST_DELETE_PACKAGES` | Ask Android to uninstall an app |
| `PACKAGE_USAGE_STATS` | Optional: show when each app was last used. You turn it on in Settings. |

The app has no internet permission, so your app list stays on the phone.

## Building

Needs Android 11 (API 30) or later on the phone, and JDK 17 and the Android SDK (platform 35, build tools 35.0.0) on the computer.

Set `ANDROID_HOME`, or put the SDK location in `local.properties`, then run:

```
./gradlew assembleRelease
```

On Windows, use `gradlew.bat assembleRelease`. The APK is written to `app/build/outputs/apk/release/`.

The release build is signed with your own computer's Android debug key, which is fine for sideloading. Set up your own signing key if you want to distribute it.
