cmake_minimum_required(VERSION 3.13)
project(malachite_dsp3_source)

file(GLOB SRC "src/*.cpp")

include(${SDRPP_MODULE_CMAKE})

if (ANDROID)
    target_include_directories(malachite_dsp3_source PRIVATE "${CMAKE_SOURCE_DIR}/core/backends/android")
endif ()
