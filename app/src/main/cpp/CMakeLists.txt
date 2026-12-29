cmake_minimum_required(VERSION 3.22.1)
project(loglensreader C)

add_library(loglensreader SHARED loglens_liblog.c)

# 不链 liblog：reader 符号用 dlopen/dlsym 取，避免某个 ROM 缺符号时整个 .so 加载失败
target_link_libraries(loglensreader log)
