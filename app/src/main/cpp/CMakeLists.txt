cmake_minimum_required(VERSION 3.22.1)
project("perf_daemon")

add_executable(perf_daemon perf_daemon.cpp)

find_library(log-lib log)
target_link_libraries(perf_daemon ${log-lib})
