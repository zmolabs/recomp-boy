# Keep the pinned submodule clean. Both the host CLI and Android compiler
# link gbrecomp_core, which can be defined in either parent project.
find_program(RECOMP_PATCH_EXECUTABLE patch REQUIRED)

function(recomp_patch_source source)
    get_target_property(recompiler_dir gbrecomp_core SOURCE_DIR)
    get_filename_component(stem "${source}" NAME_WE)
    set(patch_file "${CMAKE_CURRENT_LIST_DIR}/${stem}.patch")
    set(patched "${CMAKE_CURRENT_BINARY_DIR}/${stem}.cpp")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
        "${recompiler_dir}/${source}" "${patch_file}")
    execute_process(
        COMMAND "${RECOMP_PATCH_EXECUTABLE}" -f -F0 -o "${patched}.tmp"
                "${recompiler_dir}/${source}" -i "${patch_file}"
        COMMAND_ERROR_IS_FATAL ANY
    )
    if(stem STREQUAL "analyzer")
        recomp_header_checks(analyzer "${patched}.tmp" "${patched}")
    else()
        configure_file("${patched}.tmp" "${patched}" COPYONLY)
    endif()
    get_target_property(recompiler_sources gbrecomp_core SOURCES)
    list(REMOVE_ITEM recompiler_sources "${source}")
    set_property(TARGET gbrecomp_core PROPERTY SOURCES "${recompiler_sources};${patched}")
endfunction()

target_include_directories(gbrecomp_core PRIVATE "${CMAKE_CURRENT_LIST_DIR}")
recomp_patch_source(src/codegen/c_emitter.cpp)
recomp_patch_source(src/ir/ir_builder.cpp)
recomp_patch_source(src/analyzer.cpp)

# The standalone host CLI also needs the upstream hash implementation.
get_target_property(recompiler_dir gbrecomp_core SOURCE_DIR)
set(rom_source "${recompiler_dir}/src/rom.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${rom_source}")
recomp_header_checks(rom "${rom_source}" "${CMAKE_CURRENT_BINARY_DIR}/rom.cpp")
get_target_property(sources gbrecomp_core SOURCES)
list(REMOVE_ITEM sources src/rom.cpp)
set_property(TARGET gbrecomp_core PROPERTY SOURCES "${sources};${CMAKE_CURRENT_BINARY_DIR}/rom.cpp")
target_sources(gbrecomp_core PRIVATE "${RECOMP_UPSTREAM_RUNTIME_DIR}/src/gbrt_hash.c")
target_include_directories(gbrecomp_core PRIVATE "${RECOMP_UPSTREAM_RUNTIME_DIR}/include")
