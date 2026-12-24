# CMake remembers where it found a library. When a build tree moves to another shared prefix, what it remembers of the
# former one is forgotten, so that it is looked for again. The prefix in use is the one CMAKE_FIND_ROOT_PATH names.
set(_android_port_shared "/ndk-[^/;]+/android-[0-9]+/[^/;]+-[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]")
if(CMAKE_FIND_ROOT_PATH MATCHES "${_android_port_shared}")
  set(_android_port_prefix "${CMAKE_MATCH_0}")
  get_cmake_property(_android_port_entries CACHE_VARIABLES)
  foreach(_android_port_entry IN LISTS _android_port_entries)
    set(_android_port_value "$CACHE{${_android_port_entry}}")
    if(_android_port_value MATCHES "${_android_port_shared}" AND NOT CMAKE_MATCH_0 STREQUAL _android_port_prefix)
      unset(${_android_port_entry} CACHE)
    endif()
  endforeach()
endif()
