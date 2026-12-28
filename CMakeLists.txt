cmake_minimum_required(VERSION 3.20)
project(recomp-boy VERSION 0.1.0 LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

set(CMAKE_RUNTIME_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/bin")
set(CMAKE_LIBRARY_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib")
set(CMAKE_ARCHIVE_OUTPUT_DIRECTORY "${CMAKE_BINARY_DIR}/lib")

option(RECOMP_BUILD_TESTS "Build Recomp Boy host CTest suite" ON)
option(RECOMP_BUILD_GBRECOMP "Build host gbrecomp compiler binary" ON)

if(RECOMP_BUILD_GBRECOMP AND NOT ANDROID)
    add_subdirectory(third_party/gb-recompiled/recompiler)
endif()

add_subdirectory(core)

if(RECOMP_BUILD_TESTS AND NOT ANDROID)
    enable_testing()
    add_subdirectory(tests)
endif()
