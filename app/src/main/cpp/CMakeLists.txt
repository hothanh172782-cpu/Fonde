cmake_minimum_required(VERSION 3.22.1)
project(termpty C)

add_library(termpty SHARED termpty.c)
target_link_libraries(termpty log)
