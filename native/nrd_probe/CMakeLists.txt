cmake_minimum_required(VERSION 3.20)
project(nrdprobe LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(NOT DEFINED ENV{NRD_SDK})
  message(FATAL_ERROR "NRD_SDK environment variable is not set")
endif()
set(NRD_SDK_DIR "$ENV{NRD_SDK}")

add_executable(nrdprobe probe.cpp)
target_include_directories(nrdprobe PRIVATE "${NRD_SDK_DIR}/Include")
if(WIN32)
  target_link_libraries(nrdprobe PRIVATE "${NRD_SDK_DIR}/_Bin/Release/NRD.lib")
else()
  target_link_libraries(nrdprobe PRIVATE "${NRD_SDK_DIR}/_Bin/Release/libNRD.so")
endif()
