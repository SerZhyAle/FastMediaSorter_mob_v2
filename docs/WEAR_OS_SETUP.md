---
layout: doc
title: "Wear OS Configuration Guide"
permalink: /docs/WEAR_OS_SETUP.html
---
<sub class="doc-stamp">26.12.15 10:54</sub>

# Wear OS Configuration Guide

## Overview

Fast Media Sorter & Organizer now includes a Wear OS companion app for browsing and playing media on smartwatches. This guide covers how to build and run the Wear OS app in Android Studio.

## Prerequisites

1. **Android Studio** (latest version recommended)
2. **Android SDK Tools** (API 30+ for Wear OS 3.0)
3. **Wear OS Emulator** or **Physical Wear Device**
4. **Gradle** (included in project)

## Building the Wear OS App

### Via PowerShell (Recommended)

Run the build scripts or `a.ps1` shortcuts from the project root:

```powershell
# Debug build (fastest, standard flavor)
.\scripts\builders\build-wear-debug.PS1   # or .\a.ps1 wd

# Release build (optimized, standard flavor)
.\scripts\builders\build-wear-release.PS1
```

### Via Gradle CLI (under Build.Wear lock)

```powershell
# Debug build (standard flavor)
.\gradlew.bat :wear:assembleStandardDebug

# Release build (standard flavor)
.\gradlew.bat :wear:assembleStandardRelease

# Both main app and wear
.\gradlew.bat assembleStandardDebug
```

### Via Android Studio

1. Open the project in Android Studio
2. Sync Gradle (`File` -> `Sync Now`) - the Run Configuration dropdown is empty until this completes
3. Select **wear** from the Run Configuration dropdown
4. Click the **Run** button (green play icon)
5. Select your target device/emulator

## Run Configurations

The repository ships none. `.idea/` is gitignored, so no run configuration, default module, or
startup setting travels with a clone - Android Studio generates the entries in the dropdown from
`settings.gradle.kts` after a sync, and whatever you pick stays on your machine. See
[MODULE_SELECTION.md](MODULE_SELECTION.md).

## Setting Up a Wear OS Emulator

### Using Android Studio

1. **Open Device Manager**
   - Tools → Device Manager
   - Click **Create Device**

2. **Select Wear OS Category**
   - Choose a Wear OS device template (e.g., "Wear OS Large Round")
   - Click **Next**

3. **Select System Image**
   - Choose API 30+ (Wear OS 3.0 or later recommended)
   - Click **Download** if needed
   - Click **Next**

4. **Configure Virtual Device**
   - Set Device Name (e.g., "Wear OS 3.0 Emulator")
   - Enable **Cold Boot**
   - Click **Finish**

### Starting the Emulator

```powershell
# List available emulators
& "C:\Users\[YourUsername]\AppData\Local\Android\Sdk\emulator\emulator" -list-avds

# Start emulator
& "C:\Users\[YourUsername]\AppData\Local\Android\Sdk\emulator\emulator" -avd "Wear OS 3.0 Emulator"
```

## Deploying to Device

### Away-from-workstation updates

For repeatable installation on a paired watch away from the development workstation, use a
**Play Console internal or closed testing track**. Upload the Wear artifact to the selected test
track, add the owner as a tester, then start the remote installation from the app's Play Store
listing on the paired phone. Play Store delivers the test artifact to the watch, so this route does
not depend on ADB or a shared home Wi-Fi network.

The `wearDebug` APK copied to Google Drive is useful for local developer delivery, but this path
does not grant remote package-install authority on the watch. The Wear Data Layer can move
application data between matching installed companions; the watch still owns its package installer,
unknown-source trust setting, and installation confirmation.

An owner may investigate a local-file sideload only as an OEM-dependent fallback: first confirm on
the actual watch that it accepts a file delivered by an already-installed companion, exposes its
own installer confirmation, and can update the matching debug package. Do not treat that result as
a supported distribution path or as a first-install bootstrap.

### Physical Wear Device (Samsung Galaxy Watch and any dockless watch)

Samsung Galaxy Watch charges on an inductive pad and exposes no USB data path, so a cable is not an
option: pairing happens over Wi-Fi. The same route works for every watch whose charger is a dock
rather than a USB port.

Only Wear OS watches can run this APK. Galaxy Watch 4 and newer are Wear OS; Galaxy Watch 3, Active
and Active 2 run Tizen and cannot install it at all.

1. **Enable developer mode on the watch**
   - Settings -> About watch -> Software info -> tap **Build number** 7 times
   - Settings -> Developer options -> enable **ADB debugging** and **Wireless debugging**
   - Enable **Stay awake while charging** and leave the watch on its charger: the watch drops the
     Wi-Fi link when the screen sleeps, which is the most common cause of a mid-install disconnect

2. **Put the watch and the workstation on the same Wi-Fi network**
   - The workstation must reach the watch directly, so a guest or client-isolated SSID will not work
   - Confirm with `Test-Connection -TargetName <watch-ip> -Count 2` before touching adb

3. **Pair, then connect**

   Wireless debugging shows two different ports and they are not interchangeable. The **pairing**
   port appears under *Pair new device* together with a six-digit code and closes the moment that
   screen is dismissed; the **connection** port sits on the main wireless-debugging screen.

   ```powershell
   # One-time pairing - port and code both come from the "Pair new device" screen
   adb pair 192.168.1.219:41234 123456

   # Connect - port from the main wireless debugging screen
   adb connect 192.168.1.219:5555
   ```

   Approve the "Allow debugging?" prompt on the watch and choose **Always allow**.

   Reading the pairing port and passing it to `adb connect` produces a bare timeout with no
   explanation, because the pairing listener does not speak the adb transport protocol.

4. **Install the APK**

   ```powershell
   .\scripts\builders\build-wear-debug.PS1
   adb -s 192.168.1.219:5555 install -r .\DOWNLOADS\FastMediaSorter_wear_debug.apk
   adb -s 192.168.1.219:5555 shell am start -n com.sza.fastmediasorter.debug/com.sza.fastmediasorter.wear.MainActivity
   ```

   The debug build carries the `.debug` application-id suffix, so it installs alongside a release
   build instead of replacing it.

   The watch app's install identity is deliberately the **same** as the phone app's
   (`com.sza.fastmediasorter`), because Play Services only delivers Data Layer traffic between apps
   whose package name and signing certificate both match across the two devices (S1681). Only the
   code namespace keeps the `.wear` segment, which is why the activity above is still
   `com.sza.fastmediasorter.wear.MainActivity` while the package is not.

Reconnect troubleshooting, by the error adb prints:

- `actively refused` - wireless debugging is off, or the watch rebooted and dropped the listener
- `did not properly respond` (timeout) - the port is a stale pairing port, or the watch screen slept
- Device vanishes from `adb devices` after a while - DHCP handed the watch a new address; re-read the
  IP on the watch and connect again

### Physical Wear Device (watch with a USB dock)

Some non-Samsung watches dock over USB and accept the plain path:

1. Settings -> System -> About -> tap **Build number** 7 times
2. Settings -> Developer options -> enable **USB debugging**
3. Connect the dock, approve the prompt on the watch, then select the device in the Android Studio
   run-configuration dropdown and click **Run**

### Wear OS Emulator

- Follow the same process but select the emulator from the dropdown

## Project Structure

```
wear/
├── src/
│   ├── main/
│   │   ├── java/com/sza/fastmediasorter/wear/
│   │   │   ├── MainActivity.kt          # Entry point
│   │   │   ├── FastMediaSorterWearApp.kt    # Hilt Application
│   │   │   ├── ui/                      # UI screens (Compose)
│   │   │   ├── domain/                  # Business logic
│   │   │   ├── data/                    # Data sources & repositories
│   │   │   └── di/                      # Dependency Injection
│   │   ├── res/
│   │   │   ├── values/                  # Strings, colors, dimensions
│   │   │   └── values-sw480dp/          # Round watch optimization
│   │   └── AndroidManifest.xml          # Manifest
│   ├── debug/                           # Debug-only resources
│   └── test/                            # Unit tests
└── build.gradle.kts                     # Build configuration
```

## Architecture

### Clean Architecture + MVVM

- **UI Layer** (`ui/`): Composable screens, ViewModels
- **Domain Layer** (`domain/`): UseCases, interfaces, models
- **Data Layer** (`data/`): Repositories, network clients, local storage

### Key Dependencies

| Component | Library | Version |
|-----------|---------|---------|
| **UI Framework** | Jetpack Compose (Wear) | 1.3.0 |
| **Media Playback** | ExoPlayer (media3) | 1.2.1 |
| **DI Container** | Hilt | 2.50 |
| **Networking** | Retrofit + OkHttp | 2.9.0 + 4.12.0 |
| **Network Protocols** | SMBJ, JSch, Apache Commons FTP | Latest |
| **Image Loading** | Coil | 2.5.0 |

## Debugging Tips

### Logs in Logcat

```kotlin
Timber.d("Debug message")
Timber.e(exception, "Error message")
```

### Hot Reload

- **Ctrl+M** (Windows) - Stop and restart app
- **Ctrl+Shift+R** (Windows) - Rebuild and redeploy

### Layout Inspector

- Tools → Layout Inspector → Select device
- Inspect Compose hierarchy in real-time

## Common Issues

### Issue: "Wear module not found"

**Solution**: Sync project with Gradle

- File → Sync Now (Ctrl+Shift+Y)

### Issue: APK too large

**Solution**: Use minification in Release build

- Already enabled in `wear/build.gradle.kts`

### Issue: Network connectivity on emulator

**Solution**: Check network configuration

- Emulator Settings → Advanced → DNS Servers
- Use `8.8.8.8` if needed

### Issue: "Execution failed for task ':wear:kspDebugKotlin'"

**Solution**: This project uses KSP (Kotlin Symbol Processing) instead of KAPT

- Make sure Gradle is synced properly
- Run `.\gradlew.bat --stop` then rebuild

## Performance Optimization

### For Wear OS 3.0 (Round Watches)

- Dimension overrides in `values-sw480dp/dimens.xml`
- Layout optimization for 480x480 screens
- Battery-conscious animations (disabled during playback)

### Memory Constraints

- ExoPlayer buffer size reduced (smaller playlists)
- Image caching limited (only album art needed)
- No persistent cache for network shares

## Testing

### Run Unit Tests

```powershell
# Via launcher (recommended)
.\a.ps1 fwu

# Or via Gradle directly (under Build.Wear lock)
.\gradlew.bat :wear:testStandardDebugUnitTest
```

### Run Instrumented Tests

```powershell
.\gradlew.bat :wear:connectedStandardDebugAndroidTest
```

## Building Release APK

### Prerequisites

1. **Keystore file** (see `$HOME/.sza/secrets/FastMediaSorter_mob_v2/keystore.properties`, `SZA_SECRETS_ROOT`)
2. **Keystore password** set in `~/.gradle/gradle.properties`

### Build Release APK

```powershell
# Via build script
.\scripts\builders\build-wear-release.PS1

# Or via Gradle directly (under Build.Wear lock)
.\gradlew.bat :wear:assembleStandardRelease
```

APK will be available at: `wear/build/outputs/apk/standard/release/wear-standard-release.apk` - the watch module carries `standard` and `noLegal` flavors since S2090, and `standard` is what ships.

## Deployment to Play Store

**Note**: Wear OS app requires separate listing on Google Play Store

1. **Generate Release APK / AAB** (see above, or `build-wear-release.PS1 -Artifact Both`)
2. **Sign APK** (automatic if keystore configured)
3. **Upload to Google Play Console**
   - Create new app
   - Select category: "Wearables"
   - Upload APK / AAB
   - Fill metadata (screenshots, description)
   - Submit for review

## Quick Reference

| Command | Action |
|---------|--------|
| `.\a.ps1 wd` | Build Wear OS debug APK (standard) |
| `.\a.ps1 fw` | Fast Kotlin compile check (standard) |
| `.\a.ps1 fwr` | Fast resources/manifest check (standard) |
| `.\a.ps1 fwu` | Fast unit test suite (wear module) |
| `.\scripts\builders\build-wear-debug.PS1` | Build debug APK |
| `.\scripts\builders\build-wear-release.PS1` | Build release APK |
| `.\gradlew.bat :wear:clean` | Clean build outputs |
| `.\gradlew.bat :wear:dependencies` | Show dependency tree |

## Support & Documentation

- [Wear OS Docs](https://developer.android.com/wear)
- [Jetpack Compose for Wear OS](https://developer.android.com/wear/compose)
- [ExoPlayer Documentation](https://exoplayer.dev)
