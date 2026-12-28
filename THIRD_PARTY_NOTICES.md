# Recomp Boy third-party notices

The root LICENSE covers original project work as described in BRANDING.md.
Third-party material retains its own terms, including portions adapted
inside other files. The texts below are in LICENSES and in the Android
app under Library → About → Open-source licenses.

## Game Boy recompiler and runtime

Recomp Boy builds on gb-recompiled by arcanite24, copyright 2026.
The submodule is pinned to
https://github.com/arcanite24/gb-recompiled/tree/9150f87d82fa98abcb6ea22329170463f9702eb8

The MIT notice in gb-recompiled.txt also covers upstream portions in
core/compiler/*.patch, core/src/recomp_compiler.cpp, recomp_cheats.c,
recomp_gbrt_bridge.c and recomp_snapshot.c. Recomp Boy changes the analyzer,
IR builder, emitter, audio and runtime in build copies and uses a header
digest for validation and multicart detection. The compiler also packages
gbrt.h and gbrt_host_configuration.h.

The upstream PPU credits SameBoy's cgb_boot.asm for its title-specific
compatibility colors. Recomp Boy excludes these tables and their lookup
code from the build. Custom compatibility-mode carts use the default
monochrome shades. We retain Lior Halphon's Expat notice in SameBoy.txt
for reference. The comparison revision is
https://github.com/LIJI32/SameBoy/tree/208ba4afabffab9edde416f2dbb8ae459e34adb8
The original port does not identify its exact source revision.

Technical references include Pan Docs for timing and HuC3 behavior
(https://gbdev.io/pandocs/) and evmatter's Wario Land 2 editor 1.4.2 for
the map format (https://retrohackers.net/utility-details.php?id=1098).
The map reader derives its tables from a locally supplied cartridge.

## Tiny C Compiler

third_party/tinycc builds as a separate libtcc.so. See TinyCC.txt for
the original notices including Fabrice Bellard, Frédéric Feret,
Shinichiro Hamaji and Edmund Grimley Evans. The latter's permissive
terms cover arm64-gen.c. See third_party/tinycc/UPSTREAM_VERSION.txt for
the revision and header generation instructions. Recomp Boy modified
allocator detection, section mapping and ARM64 calls and branches.
The modified files carry dates. Upstream sources are at
https://github.com/TinyCC/tinycc/tree/3d75aa81765c1231b00a54249e3febb3619f0fb0

We distribute the compiler library under LGPL 2.1 as supplied in COPYING.
Individual grants remain intact, including version 2 or later in several
core files. GNU C Library elf.h and stab.def carry LGPL 2.1 or later and
GNU Library GPL 2 or later respectively. See LGPL-2.txt and LGPL-2.1.txt.

The replacement dwarf.h contains numeric identifiers from FreeBSD's
elftoolchain (John Birrell, BSD two-clause terms) and pyelftools (Eli
Bendersky, public domain). See TinyCC.txt for both notices and
third_party/tinycc/UPSTREAM_VERSION.txt for source revisions.

Users may modify the library, rebuild and relink the application with
a compatible modified version and reverse engineer for debugging those
modifications. Use the matching source revision and the build instructions
in the README. Keep your signing key for updates of your own build.

## Shader engine

third_party/librashader/include carries chyyran's MIT license, reproduced
in librashader-headers.txt. For Ronny Chan's librashader runtime we select
MPL 2.0. See MPL-2.0.txt. The Android build compiles the OpenGL runtime
from the following unmodified source revision and locked dependencies.
The covered source can be obtained at these addresses.

- https://github.com/SnowflakePowered/librashader/tree/07ac790cdb9826f37cf8e1daf5011f03e3c4daa7
- https://crates.io/api/v1/crates/persy/1.7.1/download
- https://crates.io/api/v1/crates/smartstring/1.0.1/download

Shader-runtime.txt lists target packages and selected license options.
Rust-notices.txt includes separate permissive notices and the additional
WHATWG and Unicode terms for encoding_rs and unicode-ident. See also
Apache-2.0.txt, glslang.txt and SPIRV-Cross.txt for the native components
and their exceptions. The Rust standard library is used under Apache 2.0.

## Display effects

The project developed DMG Dot Matrix, GB Pocket LCD, GBC Color Grid and
LCD Ghosting with AI assistance. The color mix in GBC Color Grid is
also used in the LCD3x GBC and Simple LCD GBC variants. The coefficients
are visual settings. No hardware calibration is claimed.

- Pixellate by Fes, copyright 2011–2012. Pixellate.txt applies to the
  adapted pixellate.slang shader, related sampling in balance.inc and
  presets using that sampling.
- Sharp Shimmerless by zadpos, CC0. See CC0-1.0.txt. Recomp Boy adapts
  UV sampling in sharp_shimmerless.slang and the four balanced shaders.
  https://github.com/Woohyun-Kang/Sharp-Shimmerless-Shader/tree/2a74e7af599335c2ce5e493f823a757925c80db3
- Dot by Themaister and lcd3x by Gigaherz are marked public domain.
  Recomp Boy uses fractional-scale versions. The Simple LCD appearance
  was inspired by jdgleaver's simpletex_lcd, which credits Greg Hogan.
  Recomp Boy computes grid coverage by measuring pixel overlap with a
  gutter. No background texture or simpletex_lcd shader is included.
  Shader references and Pixellate source are at
  https://github.com/libretro/slang-shaders/tree/3f4b8a3570d77de3f954effe053f62e855350885

## Android and build tools

Android-runtime.txt lists the Android runtime artifacts. Their declared
license is Apache 2.0. The Gradle wrapper also uses Apache 2.0. See
Apache-2.0.txt and the wrapper script headers. Android-NDK.txt reproduces
the NDK r27c LLVM toolchain notices, including the LLVM exceptions for the
bundled C++ runtime. Build tools, test libraries and caches downloaded by
Gradle are separate from the application.

## Optional user files

Libretro Database contributors maintain a separate collection under
CC BY-SA 4.0 at https://github.com/libretro/libretro-database/tree/master/cht
(https://creativecommons.org/licenses/by-sa/4.0/). No collection is bundled.
