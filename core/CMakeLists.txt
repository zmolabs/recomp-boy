cmake_minimum_required(VERSION 3.20)

set(RECOMP_UPSTREAM_RUNTIME_DIR "${CMAKE_CURRENT_LIST_DIR}/../third_party/gb-recompiled/runtime")

# Apply runtime fixes to a build-tree copy, keeping the pinned checkout clean.
include(compiler/header_checks.cmake)
set(ppu_source "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/ppu.c")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${ppu_source}")
recomp_prepare_ppu("${ppu_source}" "${CMAKE_CURRENT_BINARY_DIR}/ppu.c")
find_program(RECOMP_PATCH_EXECUTABLE patch REQUIRED)
foreach(unit IN ITEMS gbrt audio)
    set(runtime_source "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/${unit}.c")
    set(runtime_patch "${CMAKE_CURRENT_LIST_DIR}/compiler/${unit}.patch")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${runtime_source}" "${runtime_patch}")
    execute_process(
        COMMAND "${RECOMP_PATCH_EXECUTABLE}" -f -F0 -o "${CMAKE_CURRENT_BINARY_DIR}/${unit}.c.tmp"
                "${runtime_source}" -i "${runtime_patch}"
        COMMAND_ERROR_IS_FATAL ANY
    )
    if(unit STREQUAL "gbrt")
        recomp_header_checks(gbrt "${CMAKE_CURRENT_BINARY_DIR}/gbrt.c.tmp" "${CMAKE_CURRENT_BINARY_DIR}/gbrt.c")
    else()
        configure_file("${CMAKE_CURRENT_BINARY_DIR}/${unit}.c.tmp" "${CMAKE_CURRENT_BINARY_DIR}/${unit}.c" COPYONLY)
    endif()
endforeach()

# Shared Game Boy runtime library (libgbrt.so) + Recomp Boy bridge & scaling core.
# Excludes upstream platform_sdl.cpp and Dear ImGui so it builds cleanly headless on Linux and Android.
add_library(gbrt SHARED
    "${CMAKE_CURRENT_BINARY_DIR}/gbrt.c"
    "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/gbrt_data_mod.c"
    "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/gbrt_hash.c"
    "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/gbrt_host_configuration.c"
    "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/gbrt_port.c"
    "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/gbrt_presentation.c"
    "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/gbrt_semantic.c"
    "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/interpreter.c"
    "${CMAKE_CURRENT_BINARY_DIR}/ppu.c"
    "${CMAKE_CURRENT_BINARY_DIR}/audio.c"
    "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/audio_stats.c"
    "${CMAKE_CURRENT_LIST_DIR}/src/recomp_gbrt_bridge.c"
    "${CMAKE_CURRENT_LIST_DIR}/src/recomp_scaling.c"
    "${CMAKE_CURRENT_LIST_DIR}/src/recomp_snapshot.c"
    "${CMAKE_CURRENT_LIST_DIR}/src/recomp_cheats.c"
    "${CMAKE_CURRENT_LIST_DIR}/src/recomp_rewind.c"
)

target_include_directories(gbrt
    PRIVATE "${CMAKE_CURRENT_LIST_DIR}/src" "${CMAKE_CURRENT_LIST_DIR}/compiler"
    PUBLIC
        "${CMAKE_CURRENT_LIST_DIR}/include"
        "${RECOMP_UPSTREAM_RUNTIME_DIR}/include"
)

target_compile_features(gbrt PUBLIC c_std_11)

set_target_properties(gbrt PROPERTIES
    C_STANDARD 11
    C_STANDARD_REQUIRED ON
    C_EXTENSIONS OFF
    POSITION_INDEPENDENT_CODE ON
    C_VISIBILITY_PRESET default
)

if(ANDROID)
    target_compile_definitions(gbrt PRIVATE GB_PLATFORM_LINUX _POSIX_C_SOURCE=200809L)
    # Run the per-cycle emulation code at real-time speed on handhelds.
    # Keep debug symbols and assertions, and leave the Android shell unoptimized.
    target_compile_options(gbrt PRIVATE "$<$<CONFIG:Debug>:-O2>")
elseif(APPLE)
    target_compile_definitions(gbrt PRIVATE GB_PLATFORM_MACOS _POSIX_C_SOURCE=200809L)
elseif(WIN32)
    target_compile_definitions(gbrt PRIVATE GB_PLATFORM_WINDOWS)
else()
    target_compile_definitions(gbrt PRIVATE GB_PLATFORM_LINUX _POSIX_C_SOURCE=200809L)
endif()

if(ANDROID)
    target_link_libraries(gbrt PRIVATE z)
else()
    find_package(ZLIB REQUIRED)
    target_link_libraries(gbrt PRIVATE ZLIB::ZLIB)
endif()

if(UNIX AND NOT APPLE)
    target_link_libraries(gbrt PRIVATE m)
    target_link_options(gbrt PRIVATE
        "-Wl,--version-script=${CMAKE_CURRENT_LIST_DIR}/libgbrt.map"
    )
    set_target_properties(gbrt PROPERTIES
        LINK_DEPENDS "${CMAKE_CURRENT_LIST_DIR}/libgbrt.map"
    )
endif()

if(ANDROID)
    target_link_options(gbrt PRIVATE "-Wl,-z,max-page-size=16384")
endif()

if(CMAKE_C_COMPILER_ID MATCHES "GNU|Clang")
    target_compile_options(gbrt PRIVATE -Wall -Wextra)
endif()

option(RECOMP_BUILD_COMPILER "Build Recomp Boy on-device compiler pipeline (gbrecomp_core + libtcc)" ON)

if(RECOMP_BUILD_COMPILER)
    if(NOT TARGET tcc)
        add_subdirectory(
            "${CMAKE_CURRENT_LIST_DIR}/../third_party/tinycc"
            "${CMAKE_CURRENT_BINARY_DIR}/tinycc"
        )
    endif()
    if(NOT TARGET gbrecomp_core)
        add_subdirectory(
            "${CMAKE_CURRENT_LIST_DIR}/../third_party/gb-recompiled/recompiler"
            "${CMAKE_CURRENT_BINARY_DIR}/gbrecomp"
            EXCLUDE_FROM_ALL
        )
    endif()

    add_library(recomp_compiler STATIC
        "${CMAKE_CURRENT_LIST_DIR}/src/recomp_compiler.cpp"
    )
    target_include_directories(recomp_compiler
        PUBLIC
            "${CMAKE_CURRENT_LIST_DIR}/include"
    )
    target_link_libraries(recomp_compiler
        PUBLIC
            gbrt
            tcc
        PRIVATE
            gbrecomp_core
    )
    set_target_properties(recomp_compiler PROPERTIES
        CXX_STANDARD 20
        CXX_STANDARD_REQUIRED ON
        CXX_EXTENSIONS OFF
        POSITION_INDEPENDENT_CODE ON
    )
    if(CMAKE_CXX_COMPILER_ID MATCHES "GNU|Clang")
        target_compile_options(recomp_compiler PRIVATE -Wall -Wextra)
    endif()
endif()

if(TARGET gbrecomp_core)
    include(compiler/emitter.cmake)
endif()

if(ANDROID)
    # Optimize the compiler front end in Android Debug builds while keeping
    # symbols, assertions, runtime, TinyCC and Release flags intact.
    if(TARGET gbrecomp_core)
        target_compile_options(gbrecomp_core PRIVATE "$<$<CONFIG:Debug>:-O2>")
    endif()
    if(TARGET recomp_compiler)
        target_compile_options(recomp_compiler PRIVATE "$<$<CONFIG:Debug>:-O2>")
    endif()
endif()
