cmake_minimum_required(VERSION 3.22.1)
project(vspace_native CXX)

set(CMAKE_CXX_STANDARD 17)

find_package(shadowhook REQUIRED CONFIG)

add_library(vspace_native SHARED io_redirect.cpp)
target_link_libraries(vspace_native shadowhook::shadowhook log)
