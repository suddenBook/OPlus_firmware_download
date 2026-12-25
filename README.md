# OPlus Firmware Download

Android app for checking and downloading full OTA firmware packages for OPPO,
realme, and OnePlus devices.

Minimum supported Android version: Android 13.

## Backends

The app queries up to three sources in parallel.

### realme-ota

Website: https://github.com/R0rt1z2/realme-ota

This backend talks to OPPO's OTA endpoint. The app ports the request logic from
`realme-ota` into Kotlin:

- build the OTA request from model, current OTA version, ColorOS version,
  region, and NV ID
- encrypt the request body using the protocol required by the ColorOS version
- send the request to OPPO's update endpoint
- decrypt the response
- read the download URL, size, and MD5 from the returned component packet

The app first asks as the installed build and marks the check as started by the user. OPPO then follows its upgrade path for that build. A phone that already has the newest build gets no package that way (OPPO's code `2004`). Only then does the app ask once more, as the lowest version of the phone's own branch, such as `PLK110_11.C.00_0001_100000000000`. What OPPO offers to that version is usually the installed build, but it can be an older one. Every other answer is final, so a check asks OPPO at most twice, and an offered build whose link fails is reported instead of being replaced by an older one.

OPPO's answer names the NV ID that its build is for, and the app offers the build only if that is the NV ID it asked with. If the phone has no NV ID, the app assumes the usual one for China, India, and the EU. For a phone sold elsewhere it then asks nothing; the same goes for a phone whose OTA version cannot be read.

### danielspringer.at

Website: https://roms.danielspringer.at/index.php?view=ota

Queried through the site's public JSON API:

```text
GET /api/ota.php?model=<MODEL>
```

The `model` filter takes the bare model code, such as `CPH2797`, without the region suffix that the product name of some phones carries. Only a release for the phone's own region is offered; if the catalog lists the model for other regions only, the app says so. Among those releases the highest version wins, and between equal versions the later build. The site's own `latest=1` filter is not used, because it keeps one build per device label and region, and a label can cover several models. An answer is reused for as long as the site's `Cache-Control` header allows, five minutes at present, and is then confirmed by its `ETag` with `If-None-Match`.

A timeout, a lost connection or a server error is retried once after a short pause. `403` and `429` are never retried, because the site answers persistence by blocking the address. After one of them the app does not ask the site again until the time in `Retry-After` has passed, or for five minutes if the site names no time, and for one hour at most. A check in the meantime repeats the refusal.

The API returns a `source_url` — an OPPO `/downloadCheck` gate URL, or for a few builds a direct link — and optional size and MD5 metadata. The app resolves and probes the link, checks its size and any CDN checksum against the catalog, and retains the catalog MD5 for final file verification even when the CDN has no checksum header.

### Mirror

An optional secondary source, configured through `local.properties` (or CI
secrets) and disabled entirely when unconfigured. Its catalog is largely
China-market models, so it complements rather than duplicates the other two.
When it is not configured, the app shows only two backends.

## Reading the device

The app reads firmware properties from the phone it runs on:

- `ro.product.name`
- `ro.build.version.ota`
- `ro.build.oplus_nv_id`
- `ro.build.version.realmeui`
- `ro.build.version.oplusrom`
- `ro.build.display.id`
- `ro.vendor.oplus.regionmark`
- `ro.oplus.image.my_region.type`

The region mark names the region the firmware was built for; if it is missing, the region type does, and then the NV ID. If none of them names a region, the app says that it could not read the device and offers nothing, because a guess could offer another region's build.

Android does not expose these through normal public SDK APIs, so the app reads
`android.os.SystemProperties` by reflection.

## Version selection

Display versions are compared by their numeric body, ignoring the model prefix
and the region suffix:

```text
PLK110_16.0.7.206(CN01)
PLK110_16.0.5.702(CN01)
```

Here `16.0.7.206` is newer than `16.0.5.702`.

The newest result wins. Because the sources usually agree, most checks are ties,
and ties fall to a fixed precedence:

```text
realme-ota  >  danielspringer.at  >  Mirror
```

So the Mirror is chosen only when it alone has something strictly newer. Two
versions that cannot be parsed are treated as a tie rather than compared as
strings, so precedence decides them instead of alphabetical accident.

## Download behavior

Downloads use Android's document picker, so the user chooses where the ZIP is
saved.

Firmware links are pre-signed and live only minutes, while a full package is
several GB. The downloader therefore holds a *re-resolvable source* rather than
a fixed URL — a gate URL for realme-ota and danielspringer, a device and build
pair for the Mirror — and mints a fresh link when the CDN reports the current
one has expired. Range workers keep bytes already written when refreshing links
or retrying a broken connection.

The CN manual CDN (`gauss-compota-c-cn.allawnfs.com`) sometimes returns `404
NoSuchKey` for a package still present on the official automatic CDN
(`gauss-compotaauto-c-cn.allawnfs.com`). On that specific 404, the shared resolver
tries the same signed object path on the automatic CDN and verifies its size
and checksum. Firmware checks, Copy URL, initial downloads, and in-flight URL
refreshes all use this resolver. A failed probe is reported before writing a
file; it is not interpreted as a server without range support.

If the CDN refuses a link that came from a gate, the resolver asks the gate once for a fresh one and checks that, unless the gate hands out the same link again. Firmware checks and Copy URL also repeat a check up to twice after a problem that may pass, such as a lost connection or a server error, unless it has already taken long. Downloads leave that to their own retries.

Foreground work starts as soon as a save location is selected, including the
Mirror token exchange. It stops when transfers and verification finish, even
when completed cards remain in the Downloads tab.

As long as the app is running, an interruption costs no progress. The downloader notes which parts of the file are on disk and asks only for the rest. Without a network it waits, however long that takes. With a network it tries again after growing pauses, follows `Retry-After`, and pauses the download when nothing has arrived for 10 minutes. A connection that has finished its part takes over half of what the slowest one still has to do.

A download that began on Wi-Fi does not continue on mobile data by itself; its card asks first. Android 15 and later limit background downloads to six hours. The download then keeps its data and waits until the user opens the app and taps Continue.

The free space is checked before the chosen document is touched, and an existing file that the user has chosen to overwrite stays as it is until the first new data arrives. If the app is killed during a download, the file has its final name and often its full size, but not all of its content. The next start therefore shows a card that warns about it and can delete it. Such a download cannot be continued.

The downloader supports:

- foreground-service download notification
- up to 64 HTTP range connections when supported by the server
- HTTP range downloads when the server supports `206 Partial Content`
- single-thread fallback when range requests are not supported
- MD5 verification when the backend provides an expected MD5
- one automatic repeat after an MD5 mismatch, except on mobile data

MD5 comes from the catalog when available, or from the checksum header of the CDN: `x-amz-meta-filemd5` in China, `x-oss-meta-filemd5` elsewhere. Older packages can lack it. If neither source supplies a checksum, the download completes unverified.

`Copy URL` resolves and verifies a link when pressed. The countdown shown afterwards belongs to that copied link. Gate and Mirror downloads renew their own links; the direct links that danielspringer.at lists for a few builds do not expire.

That countdown varies between runs, which is expected. OPPO's gate signs a link
for 10 minutes but caches and re-serves it for a few minutes before minting the
next one, so a link handed out mid-cache arrives with anywhere from a few
seconds to the full 10 minutes left. Measured on the CN edge:

```text
12:56:05  Expires=13:02:58  413s left   <- new signature
12:56:56  Expires=13:02:58  362s left   <- same URL re-served
12:58:42  Expires=13:08:01  559s left   <- next signature
```

Nothing on the client can change this; the countdown reports what the link
actually has left, which is why it is worth showing at all.

Canceling a download cancels the HTTP calls, removes the download item, removes
the notification, and deletes the partially written local file. An older file that the download has not touched yet is kept.

## Diagnostics

A failed download, or a check that found nothing, offers a copy-pasteable report
with the device, the firmware, every backend's result, and the error. It never
contains the Mirror's host, key, email, or tokens, and file paths are reduced to
the storage provider and file name.

## Building

`local.properties` (git-ignored) supplies the SDK location and, optionally, the
Mirror configuration:

```properties
sdk.dir=/path/to/Android/Sdk
mirror.baseUrl=
mirror.key=
mirror.ua=
mirror.email=
```

Leave the `mirror.*` values out to build without that source; everything else
works unchanged.

## Verification

The release workflow runs the unit/integration tests and Android lint before
building and signing the APK:

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
```

Tests replay the CN 404 and automatic-CDN response, token expiry, and download cancellation. Robolectric integration tests write and hash complete 100 MiB files to check fallback, refresh, and truncation.

Live checks are opt-in and require the normal Mirror build configuration:

```sh
# Query all three backends. Reads the first, middle, and last 64 KiB of the danielspringer and
# Mirror packages, and checks the links to ColorOS 17 that OPPO's four servers offer to five phones.
OFD_LIVE_SMOKE=1 ./gradlew :app:testDebugUnitTest --tests '*LiveBackendSmokeTest' --rerun-tasks

# Download the entire current PLK110 package and verify its MD5 (several GB).
# The test always deletes its temporary package afterwards.
OFD_LIVE_DOWNLOAD=1 ./gradlew :app:testDebugUnitTest --tests '*LiveDownloadTest' --rerun-tasks
```
