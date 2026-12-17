cmake_minimum_required(VERSION 3.22.1)
project("perf_daemon")

add_library(perf_daemon SHARED perf_daemon.cpp)

target_link_options(perf_daemon PRIVATE "-Wl,-e,main")

find_library(log-lib log)
target_link_libraries(perf_daemon ${log-lib})
