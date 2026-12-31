cmake_minimum_required(VERSION 3.22.1)
project(shynivr_xr LANGUAGES CXX)

find_package(OpenXR REQUIRED CONFIG)

add_library(shynivr_xr SHARED
    openxr_player.cpp
)

target_include_directories(shynivr_xr PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

target_link_libraries(shynivr_xr
    OpenXR::openxr_loader
    EGL
    GLESv3
    android
    log
    jnigraphics
)
