cmake_minimum_required(VERSION 3.20)
project(numosshim LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

if(NOT CMAKE_CONFIGURATION_TYPES AND NOT CMAKE_BUILD_TYPE)
  set(CMAKE_BUILD_TYPE Release CACHE STRING "Build type" FORCE)
endif()

get_filename_component(NUMOSSHIM_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../.." ABSOLUTE)
set(NUMOSSHIM_OUTPUT_ROOT "${NUMOSSHIM_REPO_ROOT}/build/native/numos_shim"
    CACHE PATH "Directory for built NUMOS shim artifacts")
set(NUMOSSHIM_OUTPUT_DIR "${NUMOSSHIM_OUTPUT_ROOT}/$<LOWER_CASE:$<CONFIG>>")

set(NUMOS_DIR "${NUMOSSHIM_REPO_ROOT}/third_party/numos")
if(NOT EXISTS "${NUMOS_DIR}/CMakeLists.txt")
  message(FATAL_ERROR "NUMOS sources not found at ${NUMOS_DIR}; clone the repository into third_party/numos")
endif()

set(NUMOS_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(NUMOS_BUILD_VULKAN ON CACHE BOOL "" FORCE)
set(NUMOS_BUILD_VIEWER_UI OFF CACHE BOOL "" FORCE)
add_subdirectory("${NUMOS_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/numos" EXCLUDE_FROM_ALL)

find_package(Vulkan REQUIRED)

add_library(numosshim SHARED numos_shim.cpp)
target_include_directories(numosshim PRIVATE
    "${NUMOS_DIR}/include"
    "${NUMOS_DIR}/shaders"
    "${NUMOS_DIR}/backends/vulkan")
target_link_libraries(numosshim PRIVATE numos numos_vulkan Vulkan::Vulkan)
set_target_properties(numosshim PROPERTIES
    OUTPUT_NAME "numosshim"
    RUNTIME_OUTPUT_DIRECTORY "${NUMOSSHIM_OUTPUT_DIR}"
    LIBRARY_OUTPUT_DIRECTORY "${NUMOSSHIM_OUTPUT_DIR}")
if(MSVC)
  set_property(TARGET numosshim PROPERTY MSVC_RUNTIME_LIBRARY "MultiThreadedDLL")
  set_property(TARGET numos PROPERTY MSVC_RUNTIME_LIBRARY "MultiThreadedDLL")
  set_property(TARGET numos_vulkan PROPERTY MSVC_RUNTIME_LIBRARY "MultiThreadedDLL")
endif()
