# CarSpot — Standalone Native Spotify Client for Carlinkit Tbox S2

CarSpot is a fast, low-memory standalone Android Spotify player designed for landscape car AI boxes such as the **Carlinkit Tbox S2 (Android 13)**. It embeds a native Rust `librespot` audio engine (`arm64-v8a` and `armeabi-v7a`) streaming PCM directly to Android `AudioTrack`—no official Spotify app, WebView, or Widevine DRM required.

## Key Features
- **100% Standalone Native Playback**: Embedded Rust `librespot` (`Spirc` + `Symphonia` Vorbis/MP3/FLAC decoder) outputs directly via Android `AudioTrack`.
- **Instant Cold-Boot Steering Wheel Controls**: `BootReceiver` + `CarSpotifyService` + `MediaSessionCompat` prime audio focus/button priority right after boot so hardware steering-wheel keys work reliably.
- **Persistent Credentials & Crash-Safe Resume**: Caches `librespot` credentials, OAuth refresh tokens, and the last played playlist/track/position (`SharedPreferences.commit()` + atomic JSON backup).
- **Simple Device Pairing**: Uses Spotify's OAuth 2.0 Device Authorization flow (`spotify.com/pair`) with a 6-character pairing code—no Developer Dashboard Client ID setup required.
- **Fast Landscape Car UI + Spotify Connect Support**: Split-screen car layout with local playlist/track caching, plus optional external Spotify Connect device switching from Settings.

---

## 1. Install on Carlinkit Tbox S2
Build output APK path:
`app/build/outputs/apk/debug/app-debug.apk`

Install via either:
- **USB / SD Card**: Copy `app-debug.apk` to a microSD/USB drive, plug into the Tbox S2, and tap it in the File Manager.
- **ADB**:
  ```powershell
  adb install -r app\build\outputs\apk\debug\app-debug.apk
  ```

---

## 2. First-Run Pairing on Tbox S2
1. Open **CarSpot** and tap **Set Up Spotify Account** (gear icon).
2. Tap **Pair with Spotify** to generate a 6-character pairing code.
3. Visit `https://spotify.com/pair` on your phone (or tap **Open spotify.com/pair Here**) and approve using your **Spotify Premium** account.
4. Keep **Built-in CarSpot Native Engine (Standalone)** selected under **Playback Device**.
5. **Recommended for Cold-Boot Steering Wheel Play/Pause**:
   - In CarSpot Settings, tap **Disable Battery Optimization (Recommended)** and allow unrestricted background running.
   - In Carlinkit's system settings (if present), enable **Auto-Start / Allow background start** for **CarSpot**.
   - Optionally toggle **Auto-play last song on cold boot** to resume automatically as soon as internet connects.

---

## Building from Source

### Prerequisites
- JDK 17 (`JAVA_HOME`) and Android SDK (`ANDROID_HOME`)
- Prebuilt `libcarspot_native.so` libraries are already included under `app/src/main/jniLibs/` (`arm64-v8a`, `armeabi-v7a`).
- To rebuild the native Rust library (requires Rust with `aarch64-linux-android` & `armv7-linux-androideabi` targets and Android NDK):
  ```powershell
  .\native-librespot\build-android.ps1
  ```

### Build & Test APK
```powershell
.\gradlew.bat testDebugUnitTest assembleDebug
```
