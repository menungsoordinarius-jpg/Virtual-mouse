cmake_minimum_required(VERSION 3.22.1)
project("touchgrab" LANGUAGES C)

add_library(
    touchgrab
    SHARED
    touch_grab_jni.c
)

target_compile_options(touchgrab PRIVATE -Wall -Wextra -O2)

find_library(log-lib log)

target_link_libraries(
    touchgrab
    ${log-lib}
)
