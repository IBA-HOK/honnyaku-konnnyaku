cmake_minimum_required(VERSION 3.22.1)
project(kana_typo_neon LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_compile_options(-O3 -ffast-math -fvisibility=hidden -DNDEBUG)

add_library(kana_typo_neon SHARED
    kana_typo_neon.cpp
    kana_typo_jni.cpp
)

target_include_directories(kana_typo_neon PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

add_library(converter_native SHARED
    converter_native.cpp
    louds_native.cpp
    bundle_native.cpp
    session_native.cpp
    system_ngram_native.cpp
    zero_query_category.cpp
    converter_jni.cpp
)

target_include_directories(converter_native PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_options(converter_native PRIVATE
    -fno-fast-math
    -ffp-contract=off
    "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=."
    # LLD hashes debug information into the build ID before the APK is stripped (F-Droid reproducible builds).
    "$<$<NOT:$<CONFIG:Debug>>:-fdebug-compilation-dir=.>"
    "$<$<AND:$<BOOL:${ANDROID}>,$<NOT:$<CONFIG:Debug>>>:-fdebug-prefix-map=${CMAKE_ANDROID_NDK}=/ndk>"
)
if(ANDROID)
    target_link_options(converter_native PRIVATE -Wl,--build-id=sha1)
endif()
target_compile_definitions(converter_native PRIVATE _FILE_OFFSET_BITS=64)

add_library(sumire_glide SHARED
    glide/features.cpp
    glide/sgm_tcn.cpp
    glide/slm_decoder.cpp
    glide/english_decoder.cpp
    glide/jni_bridge.cpp
)

target_include_directories(sumire_glide PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/glide)
target_compile_options(sumire_glide PRIVATE
    -fno-fast-math
    "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=."
    # LLD hashes debug information into the build ID before the APK is stripped.
    "$<$<NOT:$<CONFIG:Debug>>:-fdebug-compilation-dir=.>"
    "$<$<NOT:$<CONFIG:Debug>>:-fdebug-prefix-map=${CMAKE_ANDROID_NDK}=/ndk>"
)
target_link_options(sumire_glide PRIVATE -Wl,--build-id=sha1)

# MicroPlamo (PLaMo 3 Translate 0.8B). arm64-v8a uses the ARMv8.2 dotprod +
# fp16 optimizations; x86_64 is the portable fallback for emulator
# verification. Other ABIs intentionally omit the library and MicroPlamo.kt
# reports an unsupported-ABI Exception instead of letting a JNI LinkageError
# escape.
if(ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    add_library(plamo3_nano SHARED
        plamo3_jni.cpp
        plamo3_nano.cpp
        plamo3_convert.cpp
    )

    target_include_directories(plamo3_nano PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_compile_definitions(plamo3_nano PRIVATE PLAMO3_TARGET_DEVICE=2)
    target_compile_options(plamo3_nano PRIVATE
        # Keep full optimization even for debug APKs so emulator benchmarks
        # measure the engine rather than a -O0 build.
        -O3
        -fno-fast-math
        -ffp-contract=fast
        -fno-exceptions
        -fno-rtti
        -fno-math-errno
        -ffunction-sections
        -fdata-sections
        "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=."
        "$<$<NOT:$<CONFIG:Debug>>:-fdebug-compilation-dir=.>"
        "$<$<AND:$<BOOL:${ANDROID}>,$<NOT:$<CONFIG:Debug>>>:-fdebug-prefix-map=${CMAKE_ANDROID_NDK}=/ndk>"
    )
    if(ANDROID_ABI STREQUAL "arm64-v8a")
        target_compile_options(plamo3_nano PRIVATE -march=armv8.2-a+dotprod+fp16)
    endif()
    target_link_options(plamo3_nano PRIVATE
        -Wl,--gc-sections
        -Wl,--build-id=sha1
    )
    target_link_libraries(plamo3_nano PRIVATE m)
endif()

find_library(log-lib log)
if(log-lib)
    target_link_libraries(kana_typo_neon PRIVATE ${log-lib})
    target_link_libraries(converter_native PRIVATE ${log-lib})
    target_link_libraries(sumire_glide PRIVATE ${log-lib})
endif()
