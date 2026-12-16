cmake_minimum_required(VERSION 3.22)
project(hive_bridge C)

# hive-abi is a sibling repository.
set(HIVE_ABI_INCLUDE "${CMAKE_CURRENT_LIST_DIR}/../../../../../hive-abi/include" CACHE PATH "hive-abi/include")

add_library(hive_bridge SHARED hive_bridge.c libretro_host.c)
target_include_directories(hive_bridge PRIVATE ${HIVE_ABI_INCLUDE})
target_link_libraries(hive_bridge PRIVATE android log aaudio)
