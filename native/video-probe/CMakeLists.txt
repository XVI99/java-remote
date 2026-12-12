cmake_minimum_required(VERSION 3.25)
project(native_video_probe LANGUAGES CXX)

if(NOT WIN32 OR NOT MSVC OR NOT CMAKE_SIZEOF_VOID_P EQUAL 8 OR
   NOT (CMAKE_VS_PLATFORM_NAME STREQUAL "x64" OR CMAKE_CXX_COMPILER_ARCHITECTURE_ID STREQUAL "x64"))
    message(FATAL_ERROR "The native video senders require Windows x64 and MSVC")
endif()

# Use an existing x64-windows installation. There is no dependency acquisition.
find_package(LibDataChannel 0.24.6 EXACT CONFIG REQUIRED)

function(probe_target target)
    target_compile_features(${target} PRIVATE cxx_std_20)
    target_compile_definitions(${target} PRIVATE WIN32_LEAN_AND_MEAN NOMINMAX UNICODE _UNICODE)
    target_compile_options(${target} PRIVATE /W4 /permissive- /EHsc /utf-8)
endfunction()

add_library(synthetic-encoder STATIC h264_encoder.cpp)
probe_target(synthetic-encoder)
target_link_libraries(synthetic-encoder PUBLIC mfplat mfuuid ole32)

add_library(probe-sdp STATIC sdp_policy.cpp)
probe_target(probe-sdp)
target_link_libraries(probe-sdp PUBLIC LibDataChannel::LibDataChannel)

add_library(probe-transport STATIC sender_common.cpp)
probe_target(probe-transport)
target_link_libraries(probe-transport PUBLIC probe-sdp)

add_library(preview-pixels STATIC video_pixels.cpp)
probe_target(preview-pixels)

add_library(preview-args STATIC desktop_args.cpp)
probe_target(preview-args)
target_link_libraries(preview-args PUBLIC probe-sdp)

add_executable(rtc-synthetic rtc_synthetic.cpp)
probe_target(rtc-synthetic)
target_link_libraries(rtc-synthetic PRIVATE synthetic-encoder probe-transport)

set(HARDWARE_ENCODE_BUILD_PROBES OFF CACHE BOOL "Embed hardware encoder library without standalone probe targets" FORCE)
add_subdirectory(../hardware-encode "${CMAKE_CURRENT_BINARY_DIR}/hardware-encode")
add_library(desktop-encoder STATIC desktop_encoder.cpp)
probe_target(desktop-encoder)
target_link_libraries(desktop-encoder PUBLIC synthetic-encoder probe-sdp hardware_h264)

add_executable(rtc-desktop rtc_desktop.cpp desktop_source.cpp)
probe_target(rtc-desktop)
target_compile_definitions(rtc-desktop PRIVATE _WIN32_WINNT=0x0A00 WINVER=0x0A00)
target_link_libraries(rtc-desktop PRIVATE desktop-encoder probe-transport preview-pixels preview-args d3d11 dxgi user32)

# The imported DLL's private dependencies aren't exposed to TARGET_RUNTIME_DLLS.
# Copy only the five Release DLLs in the pinned x64-windows runtime closure.
get_target_property(rtc_dll LibDataChannel::LibDataChannel IMPORTED_LOCATION_RELEASE)
get_filename_component(rtc_bin "${rtc_dll}" DIRECTORY)
set(rtc_runtime)
foreach(dll datachannel.dll juice.dll libcrypto-3-x64.dll libssl-3-x64.dll srtp2.dll)
    if(NOT EXISTS "${rtc_bin}/${dll}")
        message(FATAL_ERROR "Missing pinned Release runtime dependency: ${dll}")
    endif()
    list(APPEND rtc_runtime "${rtc_bin}/${dll}")
endforeach()
add_custom_target(probe-rtc-runtime
    COMMAND ${CMAKE_COMMAND} -E make_directory $<TARGET_FILE_DIR:rtc-synthetic>
    COMMAND ${CMAKE_COMMAND} -E copy_if_different ${rtc_runtime} $<TARGET_FILE_DIR:rtc-synthetic>
    VERBATIM)
add_dependencies(rtc-synthetic probe-rtc-runtime)
add_dependencies(rtc-desktop probe-rtc-runtime)

include(CTest)
if(BUILD_TESTING)
    add_executable(probe-encode-test encode_test.cpp)
    probe_target(probe-encode-test)
    target_link_libraries(probe-encode-test PRIVATE synthetic-encoder preview-pixels probe-sdp)
    add_test(NAME offline-encode COMMAND probe-encode-test)
    add_test(NAME desktop-offline-encode COMMAND probe-encode-test --hd)
    add_test(NAME desktop-profile-encode COMMAND probe-encode-test --profiles)
    set_tests_properties(offline-encode desktop-offline-encode desktop-profile-encode PROPERTIES TIMEOUT 90)

    add_executable(timing-pacing-test timing_pacing_test.cpp)
    probe_target(timing-pacing-test)
    target_link_libraries(timing-pacing-test PRIVATE synthetic-encoder probe-transport)
    add_dependencies(timing-pacing-test probe-rtc-runtime)
    add_test(NAME desktop-timing-pacing COMMAND timing-pacing-test)
    set_tests_properties(desktop-timing-pacing PROPERTIES TIMEOUT 15)

    add_executable(protocol-control-test protocol_test.cpp)
    probe_target(protocol-control-test)
    target_link_libraries(protocol-control-test PRIVATE probe-transport)
    add_dependencies(protocol-control-test probe-rtc-runtime)
    add_test(NAME desktop-control-protocol COMMAND protocol-control-test)
    set_tests_properties(desktop-control-protocol PROPERTIES TIMEOUT 10)
    add_test(NAME desktop-encode-budgets COMMAND probe-encode-test --budgets)
    set_tests_properties(desktop-encode-budgets PROPERTIES TIMEOUT 60)
    add_test(NAME desktop-capabilities COMMAND rtc-desktop --capabilities)
    add_test(NAME desktop-encode-selftest COMMAND rtc-desktop --encode-self-test --fps 144 --bitrate 30000000)

    add_executable(desktop-encoder-test desktop_encoder_test.cpp)
    probe_target(desktop-encoder-test)
    target_link_libraries(desktop-encoder-test PRIVATE desktop-encoder)
    add_dependencies(desktop-encoder-test probe-rtc-runtime)
    add_test(NAME desktop-encoder-facade COMMAND desktop-encoder-test)
    set_tests_properties(desktop-encoder-facade PROPERTIES TIMEOUT 15)
    set(PROBE_HARDWARE_TEST_LUID "" CACHE STRING "Explicit synthetic-only hardware adapter LUID for facade integration test")
    if(PROBE_HARDWARE_TEST_LUID)
        add_test(NAME desktop-hardware-facade COMMAND desktop-encoder-test ${PROBE_HARDWARE_TEST_LUID})
        set_tests_properties(desktop-hardware-facade PROPERTIES TIMEOUT 30)
    endif()

    add_executable(preview-policy-test preview_policy_test.cpp)
    probe_target(preview-policy-test)
    target_link_libraries(preview-policy-test PRIVATE preview-args preview-pixels)
    add_dependencies(preview-policy-test probe-rtc-runtime)
    add_test(NAME desktop-preview-policy COMMAND preview-policy-test)
    set_tests_properties(desktop-preview-policy PROPERTIES TIMEOUT 10)

    add_executable(probe-loopback-test loopback_test.cpp)
    probe_target(probe-loopback-test)
    target_link_libraries(probe-loopback-test PRIVATE probe-sdp synthetic-encoder iphlpapi)
    add_dependencies(probe-loopback-test rtc-synthetic)
    add_test(NAME loopback-rtp COMMAND probe-loopback-test $<TARGET_FILE:rtc-synthetic>)
    add_test(NAME desktop-loopback-rtp COMMAND probe-loopback-test $<TARGET_FILE:rtc-desktop> --hd)
    add_test(NAME desktop-profile-loopback COMMAND probe-loopback-test $<TARGET_FILE:rtc-desktop> --profiles)
    set_tests_properties(loopback-rtp desktop-loopback-rtp desktop-profile-loopback PROPERTIES TIMEOUT 90)
endif()
