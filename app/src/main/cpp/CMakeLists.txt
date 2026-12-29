cmake_minimum_required(VERSION 3.22.1)
project(pocketpc_native_stub LANGUAGES CXX)
add_library(pocketpc_native SHARED pocketpc_jni.cpp)
