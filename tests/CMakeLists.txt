# Headless host CTest suite (zero Android SDK required)

add_executable(test_scaling test_scaling.c)
target_link_libraries(test_scaling PRIVATE gbrt m)
add_test(NAME scaling_math COMMAND test_scaling)

find_package(Python3 REQUIRED COMPONENTS Interpreter)
add_test(NAME device_rom_sweep COMMAND ${Python3_EXECUTABLE} "${CMAKE_CURRENT_SOURCE_DIR}/test_device_rom_sweep.py")
add_test(
    NAME shader_presets
    COMMAND ${Python3_EXECUTABLE} "${CMAKE_CURRENT_SOURCE_DIR}/test_shader_presets.py"
)

add_executable(test_apu_envelope test_apu_envelope.c)
target_link_libraries(test_apu_envelope PRIVATE gbrt)
add_test(NAME apu_envelope COMMAND test_apu_envelope)

add_executable(test_compat_palettes test_compat_palettes.c)
target_link_libraries(test_compat_palettes PRIVATE gbrt)
add_test(NAME compat_palettes COMMAND test_compat_palettes)

add_executable(test_snapshot test_snapshot.c)
target_link_libraries(test_snapshot PRIVATE gbrt)
add_test(NAME snapshot_codec COMMAND test_snapshot)

add_executable(test_huc3 test_huc3.c)
target_link_libraries(test_huc3 PRIVATE gbrt)
add_test(NAME huc3_mapper COMMAND test_huc3)

add_executable(test_cheats test_cheats.c)
target_link_libraries(test_cheats PRIVATE gbrt)
add_test(NAME cheat_engine COMMAND test_cheats)

add_executable(test_rewind test_rewind.c)
target_link_libraries(test_rewind PRIVATE gbrt)
add_test(NAME rewind_ring COMMAND test_rewind)

add_executable(test_cart_dlopen test_cart_dlopen.c)
target_link_libraries(test_cart_dlopen PRIVATE gbrt ${CMAKE_DL_LIBS})
target_compile_definitions(test_cart_dlopen PRIVATE _POSIX_C_SOURCE=200809L)

# Generate synthetic legal smoke ROMs and compile host cart .so modules for CTest
find_package(Python3 REQUIRED COMPONENTS Interpreter)

set(SMOKE_ROM_DIR "${CMAKE_CURRENT_BINARY_DIR}/smoke_roms")
set(SMOKE_DMG_ROM "${SMOKE_ROM_DIR}/smoke_dmg.gb")
set(SMOKE_GBC_ROM "${SMOKE_ROM_DIR}/smoke_gbc.gbc")
set(SMOKE_MBC3_ROM "${SMOKE_ROM_DIR}/smoke_mbc3_rtc.gb")

add_custom_command(
    OUTPUT "${SMOKE_DMG_ROM}" "${SMOKE_GBC_ROM}" "${SMOKE_MBC3_ROM}"
    COMMAND ${Python3_EXECUTABLE} "${CMAKE_SOURCE_DIR}/tools/gen_smoke_roms.py"
            -o "${SMOKE_ROM_DIR}"
    DEPENDS "${CMAKE_SOURCE_DIR}/tools/gen_smoke_roms.py"
    COMMENT "Generating deterministic synthetic smoke test ROMs"
)

set(SMOKE_DMG_SO "${CMAKE_CURRENT_BINARY_DIR}/smoke_carts/dmg/cart.so")
set(SMOKE_GBC_SO "${CMAKE_CURRENT_BINARY_DIR}/smoke_carts/gbc/cart.so")

add_custom_command(
    OUTPUT "${SMOKE_DMG_SO}"
    COMMAND ${Python3_EXECUTABLE} "${CMAKE_SOURCE_DIR}/tools/build_cart_module.py"
            "${SMOKE_DMG_ROM}"
            -o "${CMAKE_CURRENT_BINARY_DIR}/smoke_carts/dmg"
            --target host
            --embed-rom
            --gbrecomp "$<TARGET_FILE:gbrecomp>"
            --libgbrt "$<TARGET_FILE:gbrt>"
    DEPENDS "${SMOKE_DMG_ROM}" gbrecomp gbrt "${CMAKE_SOURCE_DIR}/tools/build_cart_module.py"
    COMMENT "Building host DMG smoke cart module (embed-rom)"
)

add_custom_command(
    OUTPUT "${SMOKE_GBC_SO}"
    COMMAND ${Python3_EXECUTABLE} "${CMAKE_SOURCE_DIR}/tools/build_cart_module.py"
            "${SMOKE_GBC_ROM}"
            -o "${CMAKE_CURRENT_BINARY_DIR}/smoke_carts/gbc"
            --target host
            --romless
            --gbrecomp "$<TARGET_FILE:gbrecomp>"
            --libgbrt "$<TARGET_FILE:gbrt>"
    DEPENDS "${SMOKE_GBC_ROM}" gbrecomp gbrt "${CMAKE_SOURCE_DIR}/tools/build_cart_module.py"
    COMMENT "Building host GBC smoke cart module (romless)"
)

add_custom_target(smoke_test_carts ALL
    DEPENDS "${SMOKE_DMG_SO}" "${SMOKE_GBC_SO}"
)

add_test(
    NAME cart_dlopen_smoke
    COMMAND test_cart_dlopen "${SMOKE_DMG_SO}" "${SMOKE_GBC_SO}" "${SMOKE_GBC_ROM}"
)

if(TARGET recomp_compiler)
    add_executable(test_compiler test_compiler.c)
    target_link_libraries(test_compiler PRIVATE recomp_compiler gbrt ${CMAKE_DL_LIBS})
    target_compile_definitions(test_compiler PRIVATE _POSIX_C_SOURCE=200809L)
    add_test(
        NAME on_device_compiler
        COMMAND test_compiler
            "${SMOKE_DMG_ROM}"
            "${SMOKE_GBC_ROM}"
            "${CMAKE_SOURCE_DIR}/core/compiler/shim_include"
            "${CMAKE_SOURCE_DIR}/third_party/gb-recompiled/runtime/include"
            "${CMAKE_SOURCE_DIR}/core/include"
            "$<TARGET_FILE_DIR:gbrt>"
            "${CMAKE_CURRENT_BINARY_DIR}/compiler_test_work"
    )

    add_executable(recomp_rom_runner recomp_rom_runner.c)
    target_link_libraries(recomp_rom_runner PRIVATE recomp_compiler gbrt ${CMAKE_DL_LIBS})
    target_compile_definitions(recomp_rom_runner PRIVATE _POSIX_C_SOURCE=200809L)
    add_test(NAME dusk_relay COMMAND ${Python3_EXECUTABLE}
        "${CMAKE_CURRENT_SOURCE_DIR}/test_dusk_relay.py"
        "$<TARGET_FILE:recomp_rom_runner>" "$<TARGET_FILE_DIR:gbrt>")
    add_test(NAME runtime_compat COMMAND ${Python3_EXECUTABLE}
        "${CMAKE_CURRENT_SOURCE_DIR}/test_runtime_compat.py"
        "$<TARGET_FILE:recomp_rom_runner>" "$<TARGET_FILE_DIR:gbrt>")
endif()

if(TARGET gbrecomp_core)
    add_executable(test_analysis test_analysis.cpp)
    target_link_libraries(test_analysis PRIVATE gbrecomp_core)
    add_test(NAME cart_analysis COMMAND test_analysis)

    add_executable(test_emitter test_emitter.cpp)
    target_link_libraries(test_emitter PRIVATE gbrecomp_core)
    add_test(NAME emitter_function_targets COMMAND test_emitter)
endif()

add_executable(test_tcc_tail_calls test_tcc_tail_calls.cpp)
add_test(NAME tcc_tail_calls COMMAND test_tcc_tail_calls)

if(TARGET tcc AND CMAKE_SYSTEM_NAME STREQUAL "Linux")
    add_executable(test_link_sections test_link_sections.c)
    target_link_libraries(test_link_sections PRIVATE tcc ${CMAKE_DL_LIBS})
    add_test(NAME large_link_sections COMMAND test_link_sections)
endif()

find_package(Threads REQUIRED)
foreach(helper IN ITEMS runtime_metrics audio_state frame_pacer turbo_input fast_forward)
    add_executable(test_${helper} test_${helper}.cpp)
    target_include_directories(test_${helper} PRIVATE "${CMAKE_SOURCE_DIR}/android/app/src/main/cpp")
    add_test(NAME ${helper} COMMAND test_${helper})
endforeach()
target_link_libraries(test_audio_state PRIVATE Threads::Threads)
target_link_libraries(test_turbo_input PRIVATE Threads::Threads)
target_link_libraries(test_fast_forward PRIVATE Threads::Threads)

if(TARGET gbrecomp_core)
    add_executable(test_header_checks test_header_checks.cpp)
    target_link_libraries(test_header_checks PRIVATE gbrecomp_core gbrt)
    add_test(NAME header_checks COMMAND test_header_checks)
endif()
