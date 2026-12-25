# OPlus Firmware Download

Android app that finds and downloads the newest full OTA firmware package for the OPPO, realme, or OnePlus device it runs on.

Minimum supported Android version: Android 13.

## Backends

The app queries two sources in parallel. Each has 30 seconds, including the check of its download link. After that its row says that it took too long, so an unreachable server holds back the other result for 30 seconds at most. If the source has named a build by then and only its download server stays silent, the row names that build.

A running check can be canceled. When the app leaves the screen, the check stops, because Android 15 and later soon take the network away from an app in the background, and it starts again when the user returns. While a download is running the app keeps its network, and the check goes on.

### realme-ota

This backend asks OPPO's own update servers. The app ports the request logic of `realme-ota`, a Python tool by R0rt1z2, into Kotlin:

- build the request from the phone's product name, installed OTA version, ColorOS version, region, and NV ID
- encrypt it for the update server of the phone's region: China, India, the EU, or the global one for all others
- send it to that server
- decrypt the answer
- read the version, download links, size, and MD5 of the package

The app first asks as the installed build and marks the check as started by the user. OPPO then follows its upgrade path for that build. A phone that already has the newest build gets no package that way (OPPO's code `2004`). Only then does the app ask once more, as the lowest version of the phone's own branch, such as `PLK110_11.C.00_0001_100000000000`. What OPPO offers to that version is usually the installed build, but it can be an older one. Every other answer is final, so a check asks OPPO at most twice. If no link of the offered build works, the app reports that build instead of replacing it by an older one. After `429` (too many requests) the app, while it is running, does not ask OPPO again until the time in `Retry-After` has passed, or for five minutes if OPPO names no time, and for one hour at most. A check in the meantime repeats that answer with the wait that is left.

OPPO's answer names the NV ID that its build is for, and the app offers the build only if that is the NV ID it asked with. If the phone has no NV ID, the app assumes the usual one for China, India, and the EU. For a phone sold elsewhere it then asks nothing; the same goes for a phone whose OTA version cannot be read or whose NV ID has an unknown form. Some builds are served only to a phone that signs the request with a key from its hardware. The app cannot do that, and says so.

### danielspringer.at

Website: https://roms.danielspringer.at/index.php?view=ota

Queried through the site's public JSON API:

```text
GET /api/ota.php?model=<MODEL>
```

The `model` filter takes the bare model code, such as `CPH2797`, without the region suffix that the product name of some phones carries. Only a release for the phone's own region is offered; if the catalog lists the model for other regions only, the app says so. Among those releases the highest version wins, and between equal versions the later build. An optional fact that the app cannot read, such as the size, counts as missing. If it cannot read what an offer needs, such as the link, and the entry may be a newer build for the phone's region, the card says that the source lists something that the app cannot read. The site's own `latest=1` filter is not used, because it keeps one build per device label and region, and a label can cover several models. While the app is running, an answer is reused for as long as the site's `Cache-Control` header allows, five minutes at present, and is then confirmed by its `ETag` with `If-None-Match`.

A lost connection or a server error is retried once after a short pause, unless the site asks for more than 10 seconds. If the site does not answer within 15 seconds, the app does not ask again, because the result of the other source has to wait for this one. `403` and `429` are never retried, because the site answers persistence by blocking the address. After one of them the app, while it is running, does not ask the site again until the time in `Retry-After` has passed, or for five minutes if the site names no time, and for one hour at most. A check in the meantime repeats the refusal with the wait that is left.

The API returns a `source_url` — an OPPO `/downloadCheck` gate URL, or for a few builds a direct link — and optional size and MD5 metadata. The app resolves and probes the link, checks its size and any CDN checksum against the catalog, and retains the catalog MD5 for final file verification even when the CDN has no checksum header.

## Reading the device

The app reads these values from the phone it runs on:

- `ro.product.name`
- `ro.build.version.ota`
- `ro.build.oplus_nv_id`
- `ro.build.version.realmeui`
- `ro.build.version.oplusrom`
- `ro.build.display.id`
- `ro.vendor.oplus.regionmark`
- `ro.oplus.image.my_region.type`
- `ro.product.model` and the Android version, in case the others do not name the model code or the ColorOS version
- `ro.product.brand`, to recognize phones of other makers
- `ro.vendor.oplus.market.enname` or `ro.vendor.oplus.market.name`, for the screen, the report, and the suggested file name; without either, the Home screen shows `ro.product.manufacturer`

The region mark names the region the firmware was built for; if it is missing, the region type does, and then the NV ID. If none of them names a region, the app asks neither source and says so, because a guess could offer another region's build. The Home screen shows the installed version and the region.

A phone of another maker has no OTA version. On such a phone the app asks neither source and says which brands it supports.

Android does not expose most of these values through its public APIs, so the app reads `android.os.SystemProperties` by reflection and falls back to `getprop`.

## Version selection

A build counts only if its version name starts with the model code of the phone and an underscore, whichever source it comes from.

Display versions are compared by their numeric body, ignoring the model prefix and the region suffix:

```text
PLK110_16.0.7.206(CN01)
PLK110_16.0.5.702(CN01)
```

Here `16.0.7.206` is newer than `16.0.5.702`.

Builds up to Android 13 can have a name without such a body, for example `NE2213_11_C.01`. The app then compares the four-digit numbers in the OTA versions, which rise with every build of a model:

```text
NE2213_11.C.01_1010_202205052223
NE2213_11.A.13_0130_202204291651
```

Here `1010` is newer than `0130`. The letter does not count, because the catalog and the phone can give the same build different ones.

The newest result wins. If the two are equal or cannot be compared in either way, one whose name can be parsed wins over one whose name cannot, and a tie goes to realme-ota. Two names that cannot be parsed are a tie as well, because comparing them as strings would leave the choice to the alphabet. A result that is newer than the installed build wins over any other that is not.

The winner is then compared with the installed build, `ro.build.display.id` and `ro.build.version.ota`:

- A newer build is offered.
- The installed build is marked as installed and still offered.
- For an older build the app says that it found nothing newer. It offers neither a download nor a link, because an older build can leave a phone unusable.
- If the two cannot be compared in either way, the build is offered with a note that the user has to compare them.

The app does not call a phone up to date when it cannot know. If a source names a newer build that the app cannot offer, the card names that build too, unless its catalog entry cannot be read. If one source gave no answer, or listed something that the app cannot read, and there is nothing newer to offer, the card says that the result is incomplete. If neither gave an answer, it says that the check could not be carried out.

The row of the other source says whether its build is the same version, older, or not comparable. If both sources have the same version but different files, which shows in the size or the MD5, the row says that too.

## Download behavior

Downloads use Android's document picker, so the user chooses where the ZIP is saved.

Firmware links are pre-signed and live only minutes, while a full package is several GB. The downloader therefore keeps the address of OPPO's gate rather than a signed link, and asks the gate for a fresh link when the CDN refuses the current one. Range workers keep bytes already written when refreshing links or retrying a broken connection.

The CN manual CDN (`gauss-compota-c-cn.allawnfs.com`) sometimes returns `404 NoSuchKey` for a package still present on the official automatic CDN (`gauss-compotaauto-c-cn.allawnfs.com`). On that specific 404, the shared resolver tries the same signed object path on the automatic CDN and verifies its size and checksum. Firmware checks, Copy URL, initial downloads, and in-flight URL refreshes all use this resolver. A download writes nothing before a link has passed this check, and a failed check is not mistaken for a server without range support.

If the CDN refuses a link that came from a gate, the resolver asks the gate once for a fresh one and checks that, unless the gate hands out the same link again. Firmware checks and Copy URL also repeat a check up to twice after a problem that may pass, such as a lost connection or a server error, unless it has already taken long, the server did not answer in time, or it asks for a long wait. Downloads leave that to their own retries.

Foreground work starts as soon as a save location is selected, before the link is checked. It stops when no download can go on by itself, even when cards remain in the Downloads tab. Its notification appears at once, and a tap on it leads to the Downloads tab. The notification tells what the user does not know yet, so it leaves out a stopped download that the user has seen and left alone. When everything it tells about is over, the tap also clears it; as long as one of these downloads waits for the user, it stays.

If the server supports range requests, an interruption costs no progress. The downloader notes which parts of the file are on disk and asks only for the rest. Without a network it waits, and continues by itself when there is one again. With a network it tries again after growing pauses and follows `Retry-After`. When nothing has arrived for 10 minutes, it pauses until the user taps Continue; if nothing has arrived since the start, the download fails instead. On a network without internet access it waits as if there were none, and tries again every five minutes. A connection that has finished its part takes over half of what the slowest one still has to do.

A download uses a metered connection, such as mobile data or a hotspot, only if it began on one or if the user allows it on its card. As soon as Android switches to an unmetered network, a running download moves there with new connections, because the open ones could go on using mobile data for half a minute. The permission of the user ends at that moment, so the next loss of the network asks again. A network counts as unmetered in this sense only if Android has found the internet behind it. Android 15 and later limit background downloads to six hours in 24, waiting included. The download then keeps its data and waits until the user opens the app and taps Continue.

Whenever a download pauses or waits, and every 30 seconds while it runs, the app makes sure that the data has reached the storage. Then it saves what it takes to go on: the address of the source, the size, the checksums, the tag of the file, and the list of finished parts. If the app is killed or the phone restarts, the next start shows the download as paused, and Continue fetches only what is missing. The file has to be where it was, with its full size. If its memory card or USB drive is not there, the download appears as soon as it is. If the drive is missing when a waiting download goes on, the download pauses, asks for the drive, and keeps its progress. A link that may be signed is never saved, so the rare download that has nothing better cannot be continued by a later run of the app.

Without saved progress, a killed download leaves a file that has its final name and size, but not all of its content. The next start shows a card that warns about it and can delete it. A download that fails is over: the app deletes the incomplete file, and a new attempt starts from the beginning.

The free space is checked before the chosen document is touched, if the storage reports it. On the phone's own storage, 500 MiB have to stay free in addition to the package and to what other unfinished downloads still need there. That is the limit below which Android itself warns of low storage. Other apps may use up half of this reserve while a download runs; after that it ends for lack of space. Without a reserve, Android's own provider for downloads would crash when the storage is full, and would take the app with it. A memory card or a USB drive can be filled almost completely. If the rest of a waiting download no longer fits, because other apps or a download that went on before it need the room, it keeps its data and asks for more.

The file gets its final size before the first data is written. A drive that cannot hold such a file, like one with FAT32 and its limit of 4 GiB, refuses it at that moment and not after several GB. An existing file that the user has chosen to overwrite stays as it is until then. If the user deletes the file during the download, the app usually notices it within half a minute, and in any case before it goes on after a pause. If a file of another size has taken its place while the download was paused, that file is left alone.

The downloader supports:

- foreground-service download notification
- up to 64 HTTP range connections per download when the server supports `206 Partial Content`
- a single connection otherwise, where each break starts the file from the beginning and the third one ends the download
- MD5 verification when the backend or the CDN names a checksum
- one automatic repeat after an MD5 mismatch, except on a metered connection

The MD5 comes from the backend if it names one, or else from the checksum header of the CDN: `x-amz-meta-filemd5` in China, `x-oss-meta-filemd5` elsewhere. Older packages can lack that header. Without any checksum the download completes unverified.

`Copy URL` resolves and verifies a link when pressed. The countdown shown afterwards belongs to that copied link and goes by the server's clock, because the date of the phone can be wrong. A link without an expiry has none. Downloads from a gate renew their own links; the direct links that danielspringer.at lists for a few builds do not expire.

That countdown varies between runs, which is expected. OPPO's gate signs a link for 10 minutes in China and for 30 in Europe, India, and Singapore, and hands out the same link again for about 5 minutes before it signs the next one. So a copied link has about 5 to 10 minutes left in China and about 25 to 30 in the other regions. Measured on the CN edge:

```text
12:56:05  Expires=13:02:58  413s left   <- new signature
12:56:56  Expires=13:02:58  362s left   <- same URL re-served
12:58:42  Expires=13:08:01  559s left   <- next signature
```

Nothing on the client can change this; the countdown reports what the link actually has left, which is why it is worth showing at all.

Canceling a download cancels its HTTP calls, removes it from the Downloads tab and the notification, and deletes the partially written file. An older file that the download has not touched yet is kept, unless it is the incomplete file of an earlier download.

## Diagnostics

A failed download offers a copy-pasteable report, and so does a check in which a source failed or could not be read completely, even if there is a build. The report contains:

- the version of the app and the time of the check
- the product name, the marketing name, and the model code
- the installed build with its OTA, ColorOS, and Android versions
- the region, the raw values it was read from, and the NV ID
- for each source the version, OTA version, size, and MD5 of its build, or the reason why it has none
- which source won, and how its build compares with the installed one
- for a failed download also its source, its target, the expected size and MD5, and the error

If the app was restarted during the download, the report has only the version of the app, the model and Android version of the phone, and the last of these points.

Links are cut down to their host, because the rest can be a signature. The phone's own network address is left out, and file paths are reduced to the storage provider and file name.

## Building

The only configuration of a local build is the SDK location in `local.properties` (git-ignored):

```properties
sdk.dir=/path/to/Android/Sdk
```

## Verification

The release workflow runs the unit and integration tests and Android lint and builds the APK with this command:

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
```

The command leaves an unsigned APK. The workflow signs it afterwards, for which it needs the repository secrets `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, and `ANDROID_KEY_PASSWORD`.

The tests replay the CN 404 and automatic-CDN response, links that the CDN no longer accepts, lost networks, a full storage, a killed app, and cancellation. Integration tests download 100 MiB files from a fake CDN and compare every byte, to check fallback, refreshed links, interruptions, and truncation.

Live checks are opt-in:

```sh
# Query both backends. Looks up two phones at danielspringer, reads the first, middle, and last 64 KiB of
# the PLK110 package it lists, and checks the links to ColorOS 17 that OPPO's four servers offer to five phones.
OFD_LIVE_SMOKE=1 ./gradlew :app:testDebugUnitTest --tests '*LiveBackendSmokeTest' --rerun-tasks

# Download the entire PLK110 package that danielspringer lists and verify its MD5 (several GB).
# The test always deletes its temporary package afterwards.
OFD_LIVE_DOWNLOAD=1 ./gradlew :app:testDebugUnitTest --tests '*LiveDownloadTest' --rerun-tasks
```
