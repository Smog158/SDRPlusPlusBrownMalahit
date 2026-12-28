cmake_minimum_required(VERSION 3.22.1)
project(inspector_usbfs)
add_library(inspector_usbfs SHARED usbfs.cpp)
target_compile_features(inspector_usbfs PRIVATE cxx_std_17)
