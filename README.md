# OPlus Firmware Download

Android app that finds and downloads the newest full OTA firmware package for the OPPO, realme, or OnePlus device it runs on. It does not install the package.

The app needs Android 13 or later.

## Install

Download `app-release.apk` from the [latest release](https://github.com/suddenBook/OPlus_firmware_download/releases/latest) and open it on your device.

## Use

1. Tap **Check for firmware**. The app looks for the newest build for your model and region.
2. Tap **Download** and choose where to save the ZIP file, which is several GB. To download it in another way, tap **Copy URL** instead. Most copied links expire within half an hour, and the app shows the time that is left.
3. Follow the download in the **Downloads** tab or in the notification. If it is paused, tap **Continue** in the tab.

## Sources

The app asks two sources at the same time and offers the newer result:

- **realme-ota** asks OPPO's own update servers. It is based on the project of the same name by R0rt1z2.
- **[danielspringer.at](https://roms.danielspringer.at/index.php?view=ota)** is an unofficial catalog of OPPO, realme, and OnePlus firmware.

## Good to know

- The app does not offer a build that is older than the installed one, because an older build can leave a device unusable. If it cannot compare the two, it says so. Then make sure that the build is newer before you install it.
- OPPO gives some builds only to the device's own system update. The app cannot download these, and says so.
- A lost connection or a restart usually costs no progress.
- A download uses mobile data only if it began on mobile data or if you allow it.
- The app checks the finished file against its MD5 checksum if one is available.
- If something fails, the app offers a report that you can copy into an [issue](https://github.com/suddenBook/OPlus_firmware_download/issues).

## Building

Set the path of the Android SDK in `local.properties`:

```properties
sdk.dir=/path/to/Android/Sdk
```

This command runs the tests and Android lint and builds an unsigned APK:

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
```
