cmake_minimum_required(VERSION 3.22.1)
project(antigraviton_claude_native C)

# Native helpers for the Claude Code core (Phase 4). The stock
# Anthropic linux-arm64 glibc binary runs through the app's own
# glibc loader, exactly like agy; these four objects are what make
# that work on Android (mechanism adapted from the MIT-licensed
# gtbuchanan/claude-code-termux, verified 8 Dec 2026):
#
#   claude_launcher  bionic ELF the app execs instead of the stock
#                    binary. It sets LD_PRELOAD to the shims and
#                    execs the loader with the stock binary,
#                    preserving argv[0] verbatim so Claude's
#                    embedded-tool dispatch (exec -a ugrep ...) keeps
#                    working. A shell script cannot do this: the
#                    kernel drops the original argv[0] on shebang
#                    reinterpretation.
#   uname_shim       LD_PRELOAD interposer reporting kernel 5.10.0
#                    so Claude's bundled Bun skips its epoll_pwait2
#                    segfault path on kernels >= 5.11.
#   resolv_shim      LD_PRELOAD interposer redirecting
#                    /etc/resolv.conf opens to the app prefix, so
#                    Bun's c-ares resolver finds nameservers.
#   execpath_shim    LD_PRELOAD interposer pointing
#                    CLAUDE_CODE_EXECPATH and direct spawns of the
#                    stock binary back at the launcher (the bare
#                    binary's glibc PT_INTERP does not exist on
#                    Android, so a direct exec fails).
#
# The shims are freestanding (-nostdlib, no DT_NEEDED): dlsym is
# left undefined and resolved from the loading process's libc at
# load time, so the same object loads under the app's glibc loader
# and under bionic. AGP adds -Wl,--no-undefined to every native
# link, which would reject that intentional undefined dlsym at
# link time; -Wl,-z,undefs on each shim cancels it (lld: -z undefs
# is the inverse of -z defs/--no-undefined) without adding any
# DT_NEEDED entry. -fno-stack-protector keeps them free of TLS
# guard references. Paths the shims need are read from the
# environment at runtime (ANTIGRAVITON_CLAUDE_*); the compiled-in
# values below are fallbacks for the primary user profile only,
# for children whose environment was filtered by an intermediary.
#
# The launcher is packaged as libclaude_launcher.so: AGP only
# packages *.so files from the CMake output into the APK. The
# suffix is a packaging requirement, not a type claim — the file
# is a plain ELF executable. ClaudeInstaller copies it out of the
# native library directory at install time and chmods it +x.
# useLegacyPackaging (build.gradle.kts) keeps the .so files
# extracted on disk so that copy is possible.

add_library(uname_shim SHARED uname-shim.c)
target_compile_options(uname_shim PRIVATE -nostdlib -fPIC -fno-stack-protector)
target_link_options(uname_shim PRIVATE -nostdlib -Wl,-z,undefs)

add_library(resolv_shim SHARED resolv-shim.c)
target_compile_options(resolv_shim PRIVATE -nostdlib -fPIC -fno-stack-protector)
target_link_options(resolv_shim PRIVATE -nostdlib -Wl,-z,undefs)
target_compile_definitions(resolv_shim PRIVATE
    RESOLV_SRC="/etc/resolv.conf"
    RESOLV_DST="/data/data/id.vern.antigravity/files/usr/etc/resolv.conf")

add_library(execpath_shim SHARED execpath-shim.c)
target_compile_options(execpath_shim PRIVATE -nostdlib -fPIC -fno-stack-protector)
target_link_options(execpath_shim PRIVATE -nostdlib -Wl,-z,undefs)
target_compile_definitions(execpath_shim PRIVATE
    LAUNCHER_PATH="/data/data/id.vern.antigravity/files/claude/launcher/claude"
    BINARY_DIR="/data/data/id.vern.antigravity/files/claude/bin/")

add_executable(claude_launcher claude-launcher.c)
add_custom_command(TARGET claude_launcher POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E copy
        $<TARGET_FILE:claude_launcher>
        $<TARGET_FILE_DIR:claude_launcher>/libclaude_launcher.so)
