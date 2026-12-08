# Rahul Video editor

This repository packages the supplied HTML video editor as an Android app using Capacitor.

## Included
- Original HTML editor UI and timeline.
- Named project drafts stored in IndexedDB, including imported source media blobs.
- Auto-save draft restore on next launch.
- Android gallery export using `@capacitor-community/media`; browser download remains as fallback.
- GitHub Actions workflow to build a debug APK.

## Build on GitHub
1. Create a new GitHub repository named `rahul-video-editor`.
2. Upload the contents of this folder (not the outer folder itself) to the repository's `main` branch.
3. Open **Actions** and run **Build Rahul Video editor APK** (or push a commit to `main`).
4. Open the successful workflow run and download the `Rahul-Video-editor-debug-apk` artifact.
5. Extract it and install `app-debug.apk` on Android. Allow installation from the browser/files app if Android asks.

The workflow generates the native `android/` project in CI, installs the Capacitor Media plugin, and builds the APK. A debug APK is suitable for personal testing and sideloading; a signed release build is needed for Play Store distribution.

## Local build (optional)
Requires Node.js 20, Java 21, Android Studio and Android SDK:

```bash
npm install
npx cap add android
npx cap sync android
cd android && ./gradlew assembleDebug
```

## Notes
- Gallery saving is performed by the native Media plugin in the Android APK. In a normal browser, the existing download fallback is used.
- Draft media is stored locally in the app's WebView IndexedDB. Large source videos can consume significant app storage; keep enough free space on the phone.
- This is a first packaging build. Test importing, playback, export and draft restoration on the target Android phone before relying on it for important projects.
