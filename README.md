![Recomp Boy by zmolabs — a pixel handheld and glider over the city at dusk](branding/banner.png)

# Recomp Boy by zmolabs

Recomp Boy recompiles Game Boy and Game Boy Color games on ARM64 Android
devices. Bring your own compatible games and use files you have permission
to use. Recomp Boy is an independent project with no affiliation with or
endorsement by Nintendo, Libretro or RetroArch.

Recomp Boy builds on [gb-recompiled](https://github.com/arcanite24/gb-recompiled)
by arcanite24. Its recompiler and runtime make on-device compilation and
play possible.

| Cartridge shelf | Dusk Relay | Companion screen |
| --- | --- | --- |
| ![Dusk Relay selected on the shelf](branding/shelf.png) | ![Glider approaching a beacon at sunset](branding/gameplay.png) | ![Second-screen touch menu](branding/companion.png) |

The game image comes from Recomp Boy's host runtime. The shelf,
[controls](branding/controls.png) and companion previews use the Android
views with sample data. Night Shift is a fictional cover.

## Download

[**Download Recomp Boy v0.1.1 for Android ARM64**](https://github.com/zmolabs/recomp-boy/releases/download/v0.1.1/recomp-boy-0.1.1-arm64-v8a.apk)

Requires Android 8.0 (API 26) or newer on 64-bit ARM (`arm64-v8a`).
[Release notes and checksums](https://github.com/zmolabs/recomp-boy/releases/tag/v0.1.1) ·
[Matching source](https://github.com/zmolabs/recomp-boy/releases/download/v0.1.1/recomp-boy-0.1.1-source.tar.gz) ·
[Optional Dusk Relay demo](https://github.com/zmolabs/recomp-boy/releases/download/v0.1.1/Dusk-Relay.zip)

- **APK SHA-256** `0ca01335787d78fdc46d897e4233da382792bc90ec00451af96a2f6e92464511`
- **Signing certificate SHA-256** `cd1d6cd78439d68913a3c15790a095f95a0e2196df0fc78a5cd1436754d6808a`
- **Verify before installing:** Compare the APK digest with `SHA256SUMS`
  and check the signing certificate SHA-256 fingerprint published in the
  release notes (`apksigner verify --print-certs`).
- **Updates:** Official releases share one long-lived signing key and
  update in place. Moving from a debug or self-signed build requires a
  fresh install — back up your saves and Data folder first.
- **Matching source and notices:** Each release includes a matching source
  archive and third-party notices. Follow [Building from source](#building-from-source)
  to fetch the pinned `gb-recompiled` submodule when building from an archive.
- **Optional playable demo:** Download `Dusk-Relay.zip` separately from
  the release page and see [Try Dusk Relay](#try-dusk-relay) to import and
  play it without commercial game files.

## Playing on Android

Use an ARM64 Android device running Android 8.0 (API 26) or newer. On
first launch, follow the folder setup prompts. Choose **Library → Compile
ROM** to import a local `.gb`, `.gbc` or ZIP containing one game. Pick a
name and optional cover, compile, then choose the cartridge and **Play**.
Compilation runs on the device and can take time. The app works offline.

Use a gamepad or touch controls. The pause menu includes rewind, save
states, display settings and controls. You can attach a local text or
HTML guide in Game settings. To use a second screen, turn on **Dual
screen** in the Library on a device with a separate presentation display.

### Touch controls

Choose **Menu → Edit touch layout** during play or **Library → Edit touch
layout** on the shelf, even with controls hidden. Drag any control—including
**Menu**—in the preview to move it. Tap its name and use the slider or − and +
to resize it. The D-pad moves as one piece. Move, drag or hide the toolbar to
reach controls underneath; on wide landscape screens it floats over the center
game area.

Choose **Select multiple**, then tap controls or their names. Tap again
to deselect. The first selection sets the reference for **Align row**,
**Align column** and **Match size**. Matching uses the nearest available
height in 5% steps and keeps each shape’s proportions. With at least three
controls, **Space across** or **Space down** makes the gaps equal between
the two outer controls. **Undo** reverses the last arrangement. Choose
**Done selecting** to drag individual controls again.

Rotate to switch between **Portrait** and **Landscape / square**. **Save**
applies both drafts across games on this device. **Cancel**, Back or
gamepad B discards them. **Reset this layout** restores just the current
orientation. Resetting controller mappings leaves touch settings alone.

**FF** toggles fast forward even in Hold mode. Enable **Rewind** in the
editor to open the timeline with **RW**. Confirm a frame to restore it.
Both actions remain in the pause menu when their buttons are hidden.
Use **Show controls** there after using a gamepad.

**Controls → Touch controls → Touch haptics** follows Android’s touch feedback setting by default.
Switch it off to silence game controls. New presses and directions can
give a light tick on supported devices. Holding, releasing and editing
stay quiet.

### Compatibility and limits

- Games can vary in compatibility, performance and memory use. The importer
  accepts up to 16 MiB of uncompressed ROM data and reads the first GB or
  GBC file in a ZIP. Back up saves before changing installations.
- Open **Map** on the companion screen to explore as you play. Repeated
  scenery and scrolling effects can confuse the map. Full stage maps
  are generated locally for the supported USA/Europe Game Boy Color
  revision of Wario Land II. Other revisions can use exploration or a
  compatible user-supplied profile. The format reference was evmatter's
  [Wario Land 2 editor 1.4.2](https://retrohackers.net/utility-details.php?id=1098).
- No commercial games, BIOS, game guides, precomputed maps or cheat
  collection are included. Compiled cartridges contain executable code.
  Use only trusted inputs and keep generated files private.

Development testing covered the Anbernic RG Cube and RG Rotate and two
Samsung phones in portrait and landscape. Both phones had **19.5:9**
screens at 1080×2340. The Galaxy S24 also ran a **simulated 16:9**
window at 1080×1920. The SM-S156V ran a **simulated 21:9** window at
1080×2520. Companion menu testing on the RG Cube used a virtual display.
These checks describe earlier development builds.

## Try Dusk Relay

Fly above the city and collect five beacons. Steer with **Up** and
**Down**. A missed beacon comes around again. Press **A** after landing
to fly again.

Build the optional demo ZIP with Python 3 from the repository root.
It uses the standard library and needs no game files or BIOS.

```sh
python3 tools/gen_dusk_relay.py build/Dusk-Relay.zip
```

Copy the ZIP to Android. Choose **Library → Compile ROM** and select
the ZIP directly. To use the [illustrated cover](branding/dusk-relay.png),
save the PNG or extract it from the ZIP and select **Choose artwork**
before compiling. The demo omits the boot logo and targets Recomp Boy.

## Licensing

The [MIT license](LICENSE) covers our original code, documentation,
artwork and demo. See the [artwork and branding policy](BRANDING.md)
for scope, AI-generated elements and guidance for forks.
See [third-party notices](THIRD_PARTY_NOTICES.md) and the [license texts](LICENSES/)
for the compiler, runtime, display effects and other dependencies. In the app,
choose **Library → About → Open-source licenses** to read them offline.

## Building from source

Use x86-64 Linux with Git, Bash, Python 3.10 or newer, a C11 and C++20
toolchain, CMake 3.20 or newer, Ninja and GNU patch. The host tests also
use a system C compiler named `cc`. Start with a recursive clone.

```sh
git clone --recurse-submodules https://github.com/zmolabs/recomp-boy.git
cd recomp-boy
git submodule update --init --recursive
```

GitHub source archives omit the contents of the gb-recompiled submodule.
If you unpacked an archive instead, run these commands from its root.
The submodule directory should be empty or absent.

```sh
git clone https://github.com/arcanite24/gb-recompiled.git third_party/gb-recompiled
git -C third_party/gb-recompiled checkout --detach 9150f87d82fa98abcb6ea22329170463f9702eb8
git -C third_party/gb-recompiled submodule update --init --recursive
```

### Host tests

No Android SDK, personal games or BIOS files are needed for these checks.

```sh
cmake -S . -B build/host -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build/host -j4
ctest --test-dir build/host --output-on-failure --no-tests=error
python3 tools/gen_smoke_roms.py -o build/smoke
```

The tests build and run synthetic cartridges and compare recompiled
execution with the interpreter. For a quick Android check, copy
`build/smoke/smoke_dmg.gb` and `build/smoke/smoke_gbc.gbc` to the device
and compile each from the Library. Expect a test pattern. To exercise
the flight controls, use [Dusk Relay](#try-dusk-relay).

### Building the Android app

Install JDK 21, Android SDK command-line tools, rustup and a stable Rust
toolchain. Set `JAVA_HOME` to the JDK and adjust `ANDROID_HOME` below if
necessary. Run from the repository root. The first build needs network
access for dependencies. Accept the SDK licenses when prompted.

```sh
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"
export PATH="$JAVA_HOME/bin:$HOME/.cargo/bin:$ANDROID_HOME/platform-tools:$PATH"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" \
  "platform-tools" "platforms;android-35" "build-tools;35.0.0" \
  "ndk;27.2.12479018" "cmake;3.22.1"
rustup target add aarch64-linux-android
cargo install cargo-ndk --version 4.1.2 --locked
./tools/build_librashader_android.sh
(cd android && ./gradlew -PrequireLibrashader=true \
  :app:testDebugUnitTest :app:lintDebug :app:assembleDebug)
```

The shader script fetches the pinned librashader source, verifies its
lockfile and headers and rebuilds the ARM64 library. Rerun it when rebuilding
that dependency. The Gradle wrapper uses Gradle 8.11.1. One optional map
comparison test skips when no local reference cartridge is configured.

To install the locally signed debug APK on a connected test device, enable
USB debugging and run `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`.
Only installs with the same signing identity can update each other.

To modify and relink TinyCC, change the sources in `third_party/tinycc`
or substitute an interface-compatible version using its CMake target.
Repeat the Gradle build with `:app:clean` before `:app:assembleDebug`.
The app packages the rebuilt shared library. To build a release variant, run
`(cd android && ./gradlew :app:assembleRelease)` and sign the unsigned
APK under `android/app/build/outputs/apk/release/` with your own key
using Android SDK Build Tools `apksigner`. A different signing key requires
a separate installation. Back up your data before removing an installation.

## Optional cheat database

Recomp Boy works offline without a cheat database. To use one file for a
game, open its settings and choose **Cheats (.cht) → Import .cht file**.

To search a collection, open **Library → Cheat database**.

- **Use existing folder** lets you select a RetroArch cheats folder, a
  `cht` folder or either supported system folder. If Android restricts
  access to that location, use a ZIP instead.
- **Import ZIP** reads a local collection without extracting the archive
  into your folders. Recomp Boy looks for `.cht` files directly inside
  `Nintendo - Game Boy` and `Nintendo - Game Boy Color`.
- **Get cheats** opens [Libretro's download page](https://buildbot.libretro.com/assets/frontend/)
  in your browser. To use that collection, download `cheats.zip`, return
  to Recomp Boy and choose **Import ZIP**.

Recomp Boy indexes compatible GameShark and Game Genie files in private
app storage. It leaves the source untouched. Import again to refresh the
local copy. Replacing or removing the database keeps existing game cheats.

New games can pick up an unambiguous match automatically. For games
already in your library, choose **Cheats (.cht) → Find cheats** in game
settings. Check the game, region and revision before assigning a file.
All codes assigned from the database start disabled. Enable individual
codes from the pause menu.

The optional [Libretro Database](https://github.com/libretro/libretro-database/tree/master/cht)
is maintained by libretro-database contributors. Its [repository license](https://github.com/libretro/libretro-database/blob/master/LICENSE)
is [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/).
Recomp Boy ships without a cheat collection.

## Reporting bugs and contributing

Include your device model, Android version, Recomp Boy version or commit,
steps to reproduce, and expected and actual behavior. If possible, reproduce
the issue with Dusk Relay or a synthetic test cartridge. For a game-specific
issue, give the title, region and revision in text.

Keep games, BIOS files, saves, generated C, native cartridges, personal guides,
commercial artwork and private logs out of issues and pull requests. Remove
names, local paths, device identifiers and secrets from diagnostic excerpts.

For changes, describe the behavior and add a focused test. Run the host
checks and the relevant Android tests above. List any checks you could
not run. Credit external work with its source, version and license and
include required notices. Contribute only material you have permission
to share under the applicable terms.
