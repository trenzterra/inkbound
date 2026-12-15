# On-device speech-to-text: whisper.cpp (vendored, MIT licence, see whisper.cpp/LICENSE).
#
# ggml's CPU code is built in several variants for different ARM generations
# (libggml-cpu-android_armv8.0_1.so, …_armv8.2_2.so, …); at run time the fastest one the
# device's processor supports is loaded, so newer chips get the speed-ups and older ones still work.
cmake_minimum_required(VERSION 3.22)
project(inkboundwhisper C CXX)

set(CMAKE_CXX_STANDARD 17)
set(W ${CMAKE_CURRENT_SOURCE_DIR}/whisper.cpp)

set(BUILD_SHARED_LIBS     ON  CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL       ON  CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS ON  CACHE BOOL "" FORCE)
set(GGML_NATIVE           OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP           OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES   OFF CACHE BOOL "" FORCE)
add_subdirectory(${W}/ggml ggml)

add_library(inkboundwhisper SHARED
    ${W}/src/whisper.cpp
    ${W}/src/aneforge/whisper-aneforge.cpp
    whisper_jni.cpp)
target_include_directories(inkboundwhisper PRIVATE ${W}/include ${W}/src)
target_compile_definitions(inkboundwhisper PRIVATE WHISPER_VERSION="1.9.5" WHISPER_BUILD WHISPER_SHARED)
target_compile_options(inkboundwhisper PRIVATE -O3 -fvisibility=hidden)
if (ANDROID)
    find_library(LOG_LIB log)
    target_link_libraries(inkboundwhisper ggml ${LOG_LIB})
else()
    # Desktop build, only used to test the engine on a computer.
    find_package(JNI REQUIRED)
    target_include_directories(inkboundwhisper PRIVATE ${JNI_INCLUDE_DIRS} ${CMAKE_CURRENT_SOURCE_DIR}/host)
    target_link_libraries(inkboundwhisper ggml)
endif()
