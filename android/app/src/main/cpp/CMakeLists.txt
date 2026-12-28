cmake_minimum_required(VERSION 3.22.1)
project(recomp_shell LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Build shared libgbrt.so, shared libtcc.so (see TinyCC notices), and static recomp_compiler directly from repo-root core/
set(RECOMP_REPO_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../..")
add_subdirectory("${RECOMP_REPO_ROOT}/core" "${CMAKE_CURRENT_BINARY_DIR}/core")

add_library(recomp_shell SHARED
    cart_loader.cpp
    audio_oboe.cpp
    gl_presenter.cpp
    jni_bridge.cpp
)

target_include_directories(recomp_shell PRIVATE
    "${CMAKE_CURRENT_LIST_DIR}"
    "${RECOMP_REPO_ROOT}/third_party/librashader/include"
)

target_compile_definitions(recomp_shell PRIVATE
    LIBRA_RUNTIME_OPENGL=1
)

target_link_libraries(recomp_shell PRIVATE
    recomp_compiler
    gbrt
    tcc
    android
    log
    EGL
    GLESv3
    aaudio
    dl
)

target_link_options(recomp_shell PRIVATE
    "-Wl,-z,max-page-size=16384"
)

# One process per ROM gives an isolated compiler RSS high-water mark.
# Build explicitly for adb profiling. This executable is not part of the APK.
add_executable(recomp_rom_runner EXCLUDE_FROM_ALL
    "${RECOMP_REPO_ROOT}/tests/recomp_rom_runner.c"
)
target_link_libraries(recomp_rom_runner PRIVATE recomp_compiler gbrt dl log)
