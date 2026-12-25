# android-port

Shared Android packaging and device-verification plumbing for native game ports.

The shared Android framework owns the reusable Android runtime shell (SDL Activity, persistent package
storage, SAF ZIP staging, resumable copies, notifications, and raw touch contacts). A game owns its package identity, native entry point, game-file validation, touch
actions/layout, UI art, and release evidence. This repository owns the build/packaging seam between
them: pinned Gradle/NDK contract validation, the common cross-compiled native
dependency prefix, native-artifact staging, APK inspection, and the common Android
Virtual Device policy. The prefix holds the pinned SDL3 (from the `SomeoneIsWorking/SDL` fork, which
remakes a Vulkan surface or an audio stream Android lost while the app was away), SDL3_image, SDL3_ttf, FreeType,
fmt, bzip2, liblzma, OpenSSL 3, curl, libwebp, libogg/libvorbis, libpng, HarfBuzz, SQLite,
nlohmann/json, nanosvg and minimal static FFmpeg set
required by native ports; its manifest records
the ABI/API, every pinned revision and the FFmpeg configuration so a title never combines host libraries with
Android artifacts. FFmpeg retains MPEG-PS/MPEG-1/ADX and includes ASF with
WMA1/WMA2/WMA Pro/WMA Voice; this feature list participates in the cache contract.
`text` selects SDL3_ttf and `bzip2` selects the bounded-installer dependency.
`tls` is static OpenSSL (libssl, libcrypto), `http` static libcurl over it, `webp` libwebp with
sharpyuv/demux/mux, `vorbis` libogg/libvorbis/libvorbisfile, `png` static libpng (which SDL3_image
also decodes with), `shaping` static HarfBuzz without FreeType, `sqlite` the SQLite amalgamation,
`json` nlohmann/json and `svg` nanosvg's headers under `include/nanosvg`. Release tarballs are pinned by
SHA-256 in `android_port/native_deps/CMakeLists.txt`. zlib is the NDK's system `libz` (link `-lz`
through `find_package(ZLIB)`; a `libz.a` left in an older prefix by SDL_image's vendored build is unused); curl has
no compiled-in CA store, so a title passes its own CA bundle to each handle.

Native-prefix mechanics live in `tools/android_native_dependencies.py`, shared
input contracts in `android_native_contract.py`, media builds in `android_media.py`,
JDK selection in `android_java.py`, and Gradle/runtime staging and APK inspection in
`android_package.py`. The CLI remains the public package/profile/device interface.
The prefix also publishes SDL's pinned Gradle wrapper launcher/JAR; consuming titles
retain their version/checksum properties and Gradle project policy.

Every package with native C++ code stages the prefix's
`share/android-port/cxx/<abi>/libc++_shared.so` as
`jniLibs/<abi>/libc++_shared.so` and requires that same path in its APK
inspection. The prefix copies it from `ndk_cxx_shared_library(ndk, abi)`, so
title Gradle files never recreate NDK architecture lookup.

## Shared emulator

For an ARM64 guest on an x86-64 Linux host, the optional
[Cuttlefish launcher](docs/android-emulator.md) holds this same device lock.
It requires a provisioned host bundle, system images, and immutable container;
its current image qualification limitations are recorded in that contract.

`codex_shared_api35` is the workspace's persistent API 35 Pixel 7 AVD. It is one foreground device:
builds may run concurrently, but an APK install, launch, input, screenshot, logcat capture, or other
interactive device operation must hold the shared lock. Do not create a second AVD merely to avoid a
short wait. Add an isolated AVD only when two active tasks demonstrably need simultaneous interactive
device work.

```sh
./run.sh
uv run --frozen python tools/android_port.py emulator-status --require-running
uv run --frozen python tools/android_port.py with-emulator-lock \
  --lock <workspace>/coord/android-emulator.lock -- adb -s emulator-5554 install -r game.apk
```

The lock path is deliberately supplied by the workspace, rather than hidden in a user home, so every
participating project contends for the same resource. A device command must name its ADB serial.

When testing with user-supplied files in a Downloads directory, name the one-off directory
`*-emulator-test` and remove it through the bounded cleanup command, under the same lock:

```sh
uv run --frozen python tools/android_port.py with-emulator-lock \
  --lock <workspace>/coord/android-emulator.lock -- \
  uv run --frozen python tools/android_port.py remove-emulator-test-directory \
  --serial emulator-5554 --path /sdcard/Download/benefactor-emulator-test
```

## Setting a game up from the computer

`android_port.py set-up` installs an APK and hands the player's game files to the app, with nothing to tap on the device. The app's half is
one C++ header. [docs/remote-setup.md](docs/remote-setup.md) has the command and what an app must do.

## Consumer contract

A consumer invokes this tool to get the native prefix before its own CMake and Gradle build. All projects share the
prefixes, in `~/.local/share/android-port-deps` or `$ANDROID_PORT_DEPS_DIR`:
`ndk-<version>/android-<api>/<abi>-<digest>`, the digest taken from the pins, options and toolchain file here. A prefix
is built when nobody has asked for it yet; its sources and objects then go, and asking again only looks it up. One that
no project asked for in 30 days goes when another is built. Downloads stay in `downloads/`.

```sh
uv run --frozen python tools/android_port.py build-native-deps \
  --ndk "$ANDROID_HOME/ndk/$ANDROID_NDK_VERSION" --abi arm64-v8a --api 21
```

`--prefix` puts it elsewhere. From Python: `shared_prefix(version, abi, api)`.

## Toolchain file

`cmake/android.toolchain.cmake` is what a title gives CMake (`toolchain_arguments(ndk, abi, api)` lists the arguments).
It includes the NDK's own, which puts `-g` on every compile, and changes two things:

- Debug information holds functions and lines only, compressed: enough for `llvm-symbolizer` and `ndk-stack` to read a
  crash. `-DANDROID_PORT_DEBUG_INFO=full` keeps all of it for a debugger, as a Debug build does; `none` drops it.
- Static libraries are thin: they name their objects instead of holding them a second time. A library that leaves its
  build tree needs `-DANDROID_PORT_THIN_ARCHIVES=OFF`.

A build tree that moves to another shared prefix forgets the libraries it had found in the former one, as long as the
title passes the prefix as `CMAKE_FIND_ROOT_PATH`.

`stage-package-runtime` gives Gradle stripped libraries, which Gradle copies several times. The library in the title's
build tree keeps the lines; keep that file of each release to read its crashes. An app
bundle's crash symbols for Google Play are made from the staged library, so a Play build stages the unstripped one. A title with its own staging uses
`stage_stripped_library(library, destination, ndk)`.

It supplies title-specific Gradle source, assets, package ID, version and signing
credentials. Release signing is never synthesized here; the consuming title must
provide its maintainer key and validate the assembled artifact.

## Package profile

A title puts one portable `platform/android/android-port-profile.json` beside its Gradle project.
It declares only the shared build/package inputs; title identity, JNI, SAF wording, touch layout and
Gradle task selection stay in the title.

```json
{
  "schema": 1,
  "nativeDependencies": {
    "abi": "arm64-v8a",
    "api": 21,
    "ndk": "28.2.13676358",
    "capabilities": ["sdl3", "image", "font", "format", "media"]
  },
  "package": {
    "nativeLibrary": "../../build/android/arm64-v8a/libmain.so",
    "jniLibs": "../../build/android/native"
  },
  "sharedEmulator": {
    "lock": "../../../coord/android-emulator.lock",
    "serial": "emulator-5554"
  }
}
```

All paths are relative to the profile, so the file has no machine-specific path. `jniLibs` is a
title build output, not a source-tree directory. `ndk` is the NDK's version and selects the shared
prefix; `prefix`, a relative path, names one of the title's own instead. The title supplies its host NDK path once; ABI,
API and prefix then come only from the profile:

```sh
uv run --frozen python tools/android_port.py build-profile-native-deps \
  --profile platform/android/android-port-profile.json \
  --ndk "$ANDROID_HOME/ndk/$ANDROID_NDK_VERSION"
```

After the title builds `libmain.so`, stage the exact runtime set that its Gradle source set consumes:

```sh
uv run --frozen python tools/android_port.py stage-package-runtime \
  --profile platform/android/android-port-profile.json
```

The bounded capabilities are `sdl3`, `png`, `image`, `image_webp` (SDL3_image decoding WebP), `font`,
`format`, `text`, `shaping`, `sqlite`, `json`, `svg`, `bzip2`, `lzma`, `tls`, `http`, `webp`, `vorbis` and `media`. `sdl3` is required because
every package stages its SDL runtime; the other entries name the title's actual image, font/FreeType,
fmt, and FFmpeg needs. This refuses unknown or duplicate selections, a prefix whose manifest ABI/API, pinned
revisions (`native_deps/CMakeLists.txt`) or declared capabilities do not match, which a title rebuilds, an incomplete selected capability, or a setup-only
package without `libmain.so`. It stages exactly `libmain.so`, `libSDL3.so`, and the matching NDK
`libc++_shared.so` below `jniLibs/<abi>/`; the title's package inspection then verifies the resulting APK
and its own signing/asset policy.

Interactive shared-emulator work always goes through the same profile instead of spelling a second
lock path or serial:

```sh
uv run --frozen python tools/android_port.py with-profile-emulator-lock \
  --profile platform/android/android-port-profile.json -- \
  adb -s emulator-5554 install -r build/android/project/app.apk
```

The command rejects a different ADB serial before it acquires the lock.

## Android application framework

`android_port/java/io/github/someoneisworking/android` is the shared Android
application framework. It owns Activity lifecycle helpers, SAF ZIP import,
persistent OBB-backed staging, resumable copies, the player's shared-storage folder, determinate import
notifications, and the process's standard streams. Consumers provide title
identity validation, package identity, and their UI wording. Lucent may be pinned
for logging, configuration, or focused
helpers; it does not own the Android application framework.

An Android application has no console, so `AndroidActivity.onCreate` routes
stdout and stderr into logcat (`AndroidStdioLog`): a duplicate pipe on descriptors
1 and 2, read on a daemon thread. Without it a port's own diagnostics disappear —
including a watchdog's fatal report, which a native signal handler writes with
`write(2)` and which stays async-signal-safe through a pipe. Line framing is the
platform-free half (`AndroidStdioFraming`), so a report written in several writes
is logged as whole lines.

`AndroidBackgroundDownload` downloads a title's list of files (`size\turl\tdestination`
lines) on worker threads of its own under the same foreground dataSync notification, with a
progress bar, so a paused Activity or game thread stops nothing and Android keeps the process.
Each file lands beside its destination with the title's partial suffix, resumes there with a
Range request on a later start, and is renamed into place at its listed size; checking contents
stays the title's. The transport is platform-free (`AndroidDownloadQueue`), polled as JSON.
It asks for `POST_NOTIFICATIONS` on Android 13+, so a title declares that permission,
`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC` and `AndroidImportService`.

A resumed document copy compares its staged prefix with the reopened SAF source
before appending. If the provider changed the document at the same URI, the
framework discards that partial copy and refuses the attempt; the next selection
starts clean.
Android removes package-specific OBB storage on uninstall, so package storage is
only import staging for a consumer whose files must survive one.

`AndroidDocumentTree` is that shared-storage contract: a folder the player picks with
`ACTION_OPEN_DOCUMENT_TREE` (`pick` suggests a primary-storage folder such as `Documents` on
Android 8+). `accept` takes the persistable read/write grant and remembers the tree URI under a
title key; `remembered` returns it while the grant persists. Files a previous install created there
are not readable by filesystem path after a reinstall under scoped storage, and the grant itself
dies with the package, so the folder is reached only through the document provider and a
reinstalled title asks the player to pick the same folder again. Nothing needs
`MANAGE_EXTERNAL_STORAGE`.

Native code reaches the folder through five methods meant for JNI from any thread, each answering a
negative errno on failure: `openDescriptor(path, mode, create, exclusive)` returns a detached
descriptor from `ContentResolver.openFileDescriptor` that the caller owns; `status` returns
`{directory, size, last-modified ms}` or null; `children`, `makeDirectory`, `delete(path,
directory)` and `replace(from, to)` (same directory only, target deleted first, not atomic).
Paths are tree-relative and case-exact. `AndroidDocumentTreeIndex` caches each directory's
listing after its first provider query and is forgotten by every mutation made through the tree;
nothing else may change a mounted tree.

`publish(source, name, listener, callback)` copies a validated private directory into the folder on
a worker thread, under `<name>.partial`, and replaces `<name>` only once the copy is complete.
While it runs `AndroidDocumentTree.publishing()` is true and `cleanStaleImports` leaves staging
alone; a marked staging whose resumable document was already discarded is reclaimed on the next
start. `AndroidDocumentImport.discardPublished` removes a selection an earlier release promoted into
package storage once the title keeps its install in the folder.

Run the platform-free Java contracts with a JDK capable of targeting Java 17:

```sh
uv run --frozen python tests/test_android_java.py
```

This compiles and runs touch, document-tree index, import lifetime, publication, picker-request, and
standard-stream framing tests in `build/java-tests/`; it needs no Android SDK. CI
is configured to run
the same command on Linux, macOS, and Windows with Java 17. Android-dependent
Activity and SAF behavior is verified through consuming APKs.

Built with AI assistance (Claude and other LLMs).
