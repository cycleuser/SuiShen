cmake_minimum_required(VERSION 3.22.1)

project(cycleuser_llm C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(LLAMA_SRC "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp")

if(NOT EXISTS "${LLAMA_SRC}/CMakeLists.txt")
    message(FATAL_ERROR
        "llama.cpp is missing at ${LLAMA_SRC}.\n"
        "Run: scripts/setup_llama.sh   (it pins the upstream tag recorded in LLAMA_VERSION)\n"
        "The vendored sources are intentionally NOT committed to keep this repo small.")
endif()

# ---------------------------------------------------------------------------
# llama.cpp build options: we only want the static core libraries.
# ---------------------------------------------------------------------------
set(BUILD_SHARED_LIBS       OFF CACHE BOOL "" FORCE)
set(LLAMA_STANDALONE        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON      OFF CACHE BOOL "" FORCE)

# libmtmd: the encoder side of multimodal input (audio and image straight into the
# model). It is built as a standalone library here, so llama-common and the CLI
# tools stay out of the APK. MTMD_VIDEO needs a subprocess plus ffmpeg, which we
# do not ship.
set(LLAMA_BUILD_MTMD        ON  CACHE BOOL "" FORCE)
set(MTMD_VIDEO              OFF CACHE BOOL "" FORCE)
set(LLAMA_CURL              OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP             OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE          OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE             OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS        OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES     OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_WEBUI        OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL         OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS   OFF CACHE BOOL "" FORCE)

# arm64 only
set(GGML_NATIVE            OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH      "armv8-a" CACHE STRING "" FORCE)

add_subdirectory("${LLAMA_SRC}" "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp" EXCLUDE_FROM_ALL)

# ---------------------------------------------------------------------------
# CycleUser JNI bridge
# ---------------------------------------------------------------------------
add_library(cycleuser_llm SHARED
    cycleuser_llm.cpp
)

target_include_directories(cycleuser_llm PRIVATE
    "${LLAMA_SRC}/include"
    "${LLAMA_SRC}/ggml/include"
    "${LLAMA_SRC}/tools/mtmd"
)

target_compile_options(cycleuser_llm PRIVATE -O3 -fexceptions -frtti)

target_link_libraries(cycleuser_llm
    llama
    ggml
    mtmd
    android
    log
)
