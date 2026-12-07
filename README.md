# Navette for Android

Navette keeps folders on an Android phone in two-way sync with a WebDAV server (Nextcloud,
ownCloud and others) and reacts to every change, with the same rules as
[Navette for the desktop](https://git.disroot.org/souzaricardo/navette). Nothing is lost: an
edit on both sides is merged line by line, or both versions are kept.

It needs no Google services: it runs on LineageOS with or without microG, and uses only
Android and AndroidX libraries.

<img src="docs/screenshot.png" alt="Navette for Android" width="360">

## How it syncs

- Each pair links a folder on the phone with a folder on the server. A background service
  watches the folder and syncs a few seconds after changes settle; it also checks the server
  on the pair's interval (120 s by default), on start, and when the network comes back.
- Every file is compared by its SHA-256 hash here and its ETag on the server against the last
  sync, so only what changed moves, in the right direction.
- A text file changed on both sides is merged line by line. If both changed the same lines,
  the server's version is kept beside yours as `name (conflict DATE).ext`.
  A file that differs on both sides before Navette has ever synced it (a new pair or device)
  keeps the server's version, with yours beside it, so a stale copy never replaces a newer one.
- A file deleted on one side is deleted on the other. On the phone it goes to Navette's trash
  (`Android/data/local.navette.android/files/Trash`) and stays there for 30 days. If one run
  would delete more than a quarter of the files, it stops and waits for you to tap **Force**.
- Files of any size: transfers stream to and from storage (downloads land in a
  `.navette.part` file first), and on Nextcloud a quiet check is a single request.
- Hidden files and folders are left out unless the pair includes them; editor leftovers
  (`*~`, `*.swp`, `*.part`) always are, plus the pair's own patterns.

## Setting it up

1. Open Navette and sign in: the server (for Nextcloud just its address, such as
   `cloud.example.org`), your user and an app password made in the server's security settings.
   The password is encrypted with a key kept in the Android Keystore.
2. Allow what the home screen asks for: **All files access** (to read and write real folders
   such as `Documents`), **no battery restrictions** (to sync on every change) and
   **notifications** (for the status).
3. Add a folder with **+**: choose the folder on the phone and the folder on the server.

The home screen shows what Navette is doing (with a progress bar while it syncs), the pairs,
and the activity, file by file as it happens, grouped by day and coloured by kind. A pair's
screen syncs it now, pauses or resumes it, forces past the mass-delete guard, and shows its
history. The app follows Material 3 Expressive in the phone's own colours.

## Installing

Releases are signed APKs attached to the repository's releases. With
[Obtainium](https://github.com/ImranR98/Obtainium) or ObtainX, add
`https://codeberg.org/souzaricardo/navette-android` to install it and get updates.

## Building

The tools come from [mise](https://mise.jdx.dev) (`mise.toml`: Java 21 and Gradle) and the
Android SDK (platform 37, set in `local.properties` as `sdk.dir`).

```
gradle testDebugUnitTest   # the sync engine, in memory and against tests/webdav_server.py
gradle assembleDebug       # app/build/outputs/apk/debug, installs as local.navette.android.debug
```

`fish tools/release.fish` publishes the version set in `app/build.gradle.kts`: it runs the
tests, builds the APK signed with the release key from `~/.secrets`, tags it and attaches it to
a release on Disroot and Codeberg.

The sync engine (`app/src/main/java/local/navette/sync`) is a port of the desktop's
`src/sync.cpp`. A change to the sync rules is made in both projects.

## License

Navette for Android is free software: you can redistribute it and/or modify it under the terms
of the GNU General Public License, version 3 or (at your option) any later version. See
[LICENSE](LICENSE). Code from other projects keeps its original license; see Credits.

## Credits

Thanks to these open source projects:

- [Navette](https://git.disroot.org/souzaricardo/navette) (GPL-3.0-or-later): the sync engine and its rules, ported from C++, and the test WebDAV server.
- [Nextcloud desktop client](https://github.com/nextcloud/desktop) (GPL-2.0-or-later): the model for Navette's always-on two-way sync.
- [OkHttp](https://github.com/square/okhttp) (Apache-2.0): the HTTP client behind WebDAV.
- [Jetpack Compose and AndroidX](https://github.com/androidx/androidx) (Apache-2.0): the interface, with Material 3 Expressive.
- [Material Symbols](https://github.com/google/material-design-icons) (Apache-2.0): the icons, in their Rounded style.
- [Kotlin coroutines](https://github.com/Kotlin/kotlinx.coroutines) (Apache-2.0): the background work.
