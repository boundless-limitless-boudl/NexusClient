cmake_minimum_required(VERSION 3.22.1)
project(nexus_runtime LANGUAGES CXX)

add_library(nexus_runtime SHARED jvm_host.cpp)
target_compile_features(nexus_runtime PRIVATE cxx_std_17)
target_compile_options(nexus_runtime PRIVATE -Wall -Wextra -Wconversion -Wshadow)

find_library(android-log log)
target_link_libraries(nexus_runtime PRIVATE ${android-log} dl)
