# The NDK's toolchain file with small debug information and thin archives.
#
#   ANDROID_PORT_NDK            the NDK (needed)
#   ANDROID_PORT_DEBUG_INFO     lines (default): functions and lines, enough to read a crash; full; none
#   ANDROID_PORT_THIN_ARCHIVES  ON (default): a static library names its objects instead of holding them again.
#                               OFF for a library that is installed or moved away from its build tree.
#
# A Debug build keeps full debug information unless ANDROID_PORT_DEBUG_INFO says otherwise.
if(NOT ANDROID_PORT_NDK)
  message(FATAL_ERROR "android.toolchain.cmake needs -DANDROID_PORT_NDK=<path of the NDK>")
endif()
include("${CMAKE_CURRENT_LIST_DIR}/forget_other_prefix.cmake")
include("${ANDROID_PORT_NDK}/build/cmake/android.toolchain.cmake")
list(APPEND CMAKE_TRY_COMPILE_PLATFORM_VARIABLES ANDROID_PORT_NDK ANDROID_PORT_DEBUG_INFO ANDROID_PORT_THIN_ARCHIVES)

if(ANDROID_PORT_DEBUG_INFO)
  set(_android_port_debug "${ANDROID_PORT_DEBUG_INFO}")
elseif(CMAKE_BUILD_TYPE STREQUAL "Debug")
  set(_android_port_debug full)
else()
  set(_android_port_debug lines)
endif()
# The NDK puts -g on every compile; the last -g option counts.
if(_android_port_debug STREQUAL "lines")
  set(_android_port_debug " -gline-tables-only -gz=zstd")
elseif(_android_port_debug STREQUAL "full")
  set(_android_port_debug " -gz=zstd")
elseif(_android_port_debug STREQUAL "none")
  set(_android_port_debug " -g0")
else()
  message(FATAL_ERROR "ANDROID_PORT_DEBUG_INFO is lines, full or none, not ${_android_port_debug}")
endif()
# CMake reads this file twice in a first configure and once in a later one; flags added twice would differ between the
# two, and the second build would compile everything again.
macro(_android_port_add_flags variable flags)
  string(FIND "${${variable}}" "${flags}" _android_port_found)
  if(_android_port_found EQUAL -1)
    string(APPEND ${variable} "${flags}")
  endif()
endmacro()
foreach(_android_port_language C CXX ASM)
  _android_port_add_flags(CMAKE_${_android_port_language}_FLAGS "${_android_port_debug}")
endforeach()
foreach(_android_port_kind SHARED MODULE EXE)
  _android_port_add_flags(CMAKE_${_android_port_kind}_LINKER_FLAGS " -Wl,--compress-debug-sections=zstd")
endforeach()

if(NOT DEFINED ANDROID_PORT_THIN_ARCHIVES OR ANDROID_PORT_THIN_ARCHIVES)
  foreach(_android_port_language C CXX ASM)
    set(CMAKE_${_android_port_language}_ARCHIVE_CREATE "<CMAKE_AR> --thin qc <TARGET> <LINK_FLAGS> <OBJECTS>")
    set(CMAKE_${_android_port_language}_ARCHIVE_APPEND "<CMAKE_AR> --thin q <TARGET> <LINK_FLAGS> <OBJECTS>")
  endforeach()
endif()
