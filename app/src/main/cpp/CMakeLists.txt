cmake_minimum_required(VERSION 3.22.1)
project(mmdchat CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# ---------------------------------------------------------------------------
# Host-only unit tests for the pure blend logic (Blend.h). When ON, ONLY the
# BlendTest executable is configured -- none of the Android/GL/Saba targets --
# so it builds with any host C++17 compiler. See test/BlendTest.cpp for the
# exact command line used on the dev machine.
# ---------------------------------------------------------------------------
option(BUILD_HOST_TESTS "Build host-side unit tests only (no Android targets)" OFF)
if(BUILD_HOST_TESTS)
    add_executable(BlendTest test/BlendTest.cpp)
    target_include_directories(BlendTest PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    return()
endif()

# Force optimization for ALL native code (ours + Bullet + Saba), even in the
# Android "debug" variant. The default debug build is -O0, which makes Bullet
# physics + Saba CPU skinning of a full MMD model run at only a few fps (choppy).
# -O2 here wins over the build-type's -O0 (last -O flag applies) and applies to
# the add_subdirectory() libraries too since it's set before they're added.
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O2")
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -O2")

set(THIRD_PARTY ${CMAKE_CURRENT_SOURCE_DIR}/third_party)

# Reproducible builds: the build ID changes with the checkout directory, and it
# was the only difference between APKs built from two different paths.
add_link_options("LINKER:--build-id=none")

# ---------------------------------------------------------------------------
# glm (header-only math library used by Saba)
# ---------------------------------------------------------------------------
add_library(glm INTERFACE)
target_include_directories(glm INTERFACE ${THIRD_PARTY}/glm)

# ---------------------------------------------------------------------------
# spdlog (header-only logging used by Saba/Base). Pinned to v0.16.3 to match
# the (old) spdlog API Saba's Log.cpp/Log.h was written against
# (log_msg::raw, stdout_color_mt(name), sinks::sink::log(log_msg&)).
# ---------------------------------------------------------------------------
add_library(spdlog INTERFACE)
target_include_directories(spdlog INTERFACE ${THIRD_PARTY}/spdlog/include)

# ---------------------------------------------------------------------------
# Bullet physics (static). We add only third_party/bullet3/src which builds
# just the library targets (LinearMath, BulletCollision, BulletDynamics, ...)
# and deliberately skips the top-level Bullet CMake that wires up
# demos/extras/tests/GLUT/OpenGL. Force static + no demos as defense in depth.
# ---------------------------------------------------------------------------
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(BUILD_BULLET2_DEMOS OFF CACHE BOOL "" FORCE)
set(BUILD_CPU_DEMOS OFF CACHE BOOL "" FORCE)
set(BUILD_OPENGL3_DEMOS OFF CACHE BOOL "" FORCE)
set(BUILD_UNIT_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_EXTRAS OFF CACHE BOOL "" FORCE)
set(BUILD_PYBULLET OFF CACHE BOOL "" FORCE)
set(BUILD_ENET OFF CACHE BOOL "" FORCE)
set(BUILD_CLSOCKET OFF CACHE BOOL "" FORCE)
set(BUILD_BULLET3 OFF CACHE BOOL "" FORCE)
set(USE_GLUT OFF CACHE BOOL "" FORCE)
set(USE_GRAPHICAL_BENCHMARK OFF CACHE BOOL "" FORCE)
set(INSTALL_LIBS OFF CACHE BOOL "" FORCE)
# The Bullet library CMakeLists (under src/) reference ${BULLET_VERSION} for
# the lib VERSION/SOVERSION. That variable is normally defined by Bullet's
# top-level CMakeLists (which we skip on purpose). Define it ourselves from the
# bundled VERSION file so the sub-CMakeLists configure cleanly.
file(STRINGS ${THIRD_PARTY}/bullet3/VERSION BULLET_VERSION)
# Bullet's library sources include headers relative to src/ (e.g.
# "BulletCollision/BroadphaseCollision/btCollisionAlgorithm.h"). The top-level
# Bullet CMakeLists normally adds this with INCLUDE_DIRECTORIES(src); we add it
# here since we skip that file.
include_directories(${THIRD_PARTY}/bullet3/src)
add_subdirectory(${THIRD_PARTY}/bullet3/src bullet3_build EXCLUDE_FROM_ALL)

# ---------------------------------------------------------------------------
# Saba MMD model core only (Base + Model/MMD). The example/viewer is NOT built
# (it needs GLFW/desktop GL). We compile the translation units directly to
# avoid Saba's desktop-oriented CMake.
# ---------------------------------------------------------------------------
file(GLOB SABA_MMD_SRC
    ${THIRD_PARTY}/saba/src/Saba/Model/MMD/*.cpp
    ${THIRD_PARTY}/saba/src/Saba/Base/*.cpp)
add_library(saba_mmd STATIC ${SABA_MMD_SRC})
target_include_directories(saba_mmd PUBLIC
    ${THIRD_PARTY}/saba/src
    ${THIRD_PARTY}/bullet3/src)
# Saba (and Bullet) use C++ exceptions and RTTI.
target_compile_options(saba_mmd PRIVATE -frtti -fexceptions)
target_link_libraries(saba_mmd PUBLIC
    glm spdlog
    BulletDynamics BulletCollision LinearMath)

# ---------------------------------------------------------------------------
# The JNI shared library. NativeBridge.cpp currently holds an empty JNI symbol
# set; the renderer/bridge are filled in later tasks (2.2 / 2.3).
# ---------------------------------------------------------------------------
add_library(mmdchat SHARED
    NativeBridge.cpp
    MmdRenderer.cpp
    BackgroundQuad.cpp)
target_compile_options(mmdchat PRIVATE -frtti -fexceptions)
# stb_image.h (single-header, public domain) used by MmdRenderer for texture decode.
target_include_directories(mmdchat PRIVATE ${THIRD_PARTY}/stb)

find_library(log-lib log)
find_library(gles-lib GLESv3)
find_library(egl-lib EGL)
find_library(android-lib android)
find_library(jnigraphics-lib jnigraphics)

target_link_libraries(mmdchat
    saba_mmd glm spdlog
    ${log-lib} ${gles-lib} ${egl-lib} ${android-lib} ${jnigraphics-lib})

# 16 KB page-size devices (Android 15+): align LOAD segments to 16384 bytes.
target_link_options(mmdchat PRIVATE -Wl,-z,max-page-size=16384)
