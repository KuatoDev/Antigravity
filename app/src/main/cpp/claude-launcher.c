/*
 * claude-launcher — bionic ELF that starts the stock Anthropic
 * linux-arm64 Claude Code binary through the app's own glibc
 * loader, with the LD_PRELOAD shims armed.
 *
 * Why a compiled launcher at all: Claude's shell snapshot re-execs
 * its embedded tools through CLAUDE_CODE_EXECPATH with a custom
 * argv[0] (`exec -a ugrep "$_cc_bin" -G ...`), and the binary
 * dispatches on that argv[0]. A shell-script wrapper loses the
 * original argv[0] to shebang reinterpretation (the kernel passes
 * the interpreter path instead), so the dispatch dies. execv()
 * preserves argv verbatim, so this launcher can hand the loader
 * the stock binary with the caller's argv[0] inserted after the
 * program path: glibc's ld.so strips its own argv[0], its options,
 * and the program name, and passes the rest as the program's argv,
 * so Claude sees exactly the argv[0] the caller chose ("ugrep"
 * for re-execs, the launcher path for normal spawns).
 *
 * No patchelf: the stock binary is never modified. The loader is
 * invoked explicitly, the same way the app runs agy.
 *
 * Paths come from the environment the driver sets
 * (ANTIGRAVITON_CLAUDE_LOADER, ANTIGRAVITON_CLAUDE_LIBRARY_PATH,
 * ANTIGRAVITON_CLAUDE_BINARY, ANTIGRAVITON_CLAUDE_SHIMS). When an
 * intermediary (the ACP adapter) filters the environment, the
 * launcher derives the same paths from its own location instead:
 * it lives at <filesDir>/claude/launcher/claude, so filesDir is
 * three directories up and every other path hangs off it.
 *
 * LD_PRELOAD is always overwritten with the shim list (or unset
 * when no shims are found): an inherited value names bionic
 * libraries the glibc loader cannot load, and Claude's children
 * must inherit the shims, not whatever the parent process had.
 * The launcher itself is spawned WITHOUT LD_PRELOAD — the shims
 * are glibc objects and must only enter loader-started processes.
 *
 * Mechanism adapted from the MIT-licensed
 * gtbuchanan/claude-code-termux (src/claude-wrapper.c), verified
 * 8 Dec 2026; the loader invocation and path derivation are this
 * app's own.
 */
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int path_exists(const char *path) {
  return path != NULL && path[0] != '\0' && access(path, F_OK) == 0;
}

/* Copies the directory part of path into out (no trailing slash).
 * Returns 0 when path has no directory part. */
static int dirname_of(const char *path, char *out, size_t out_size) {
  const char *slash = strrchr(path, '/');
  if (slash == NULL || slash == path) {
    return 0;
  }
  size_t len = (size_t)(slash - path);
  if (len + 1 > out_size) {
    return 0;
  }
  memcpy(out, path, len);
  out[len] = '\0';
  return 1;
}

static int join_path(char *out, size_t out_size, const char *dir,
                     const char *rest) {
  int written = snprintf(out, out_size, "%s/%s", dir, rest);
  return written > 0 && (size_t)written < out_size;
}

/* Appends one entry to a colon-separated list buffer. */
static void append_list_entry(char *list, size_t list_size, const char *entry) {
  size_t used = strlen(list);
  size_t entry_len = strlen(entry);
  size_t separator = used > 0 ? 1 : 0;
  if (used + separator + entry_len + 1 > list_size) {
    return;
  }
  if (separator) {
    list[used] = ':';
    used++;
  }
  memcpy(list + used, entry, entry_len + 1);
}

/* Derives filesDir from /proc/self/exe: the launcher is installed
 * at <filesDir>/claude/launcher/claude. Returns 0 when the layout
 * does not match (e.g. the launcher was copied elsewhere). */
static int derive_files_dir(char *out, size_t out_size) {
  char self[PATH_MAX];
  ssize_t n = readlink("/proc/self/exe", self, sizeof(self) - 1);
  if (n <= 0) {
    return 0;
  }
  self[n] = '\0';
  char dir[PATH_MAX];
  if (!dirname_of(self, dir, sizeof(dir))) {
    return 0;
  }
  /* dir is now <filesDir>/claude/launcher; two more levels up. */
  char claude_dir[PATH_MAX];
  if (!dirname_of(dir, claude_dir, sizeof(claude_dir))) {
    return 0;
  }
  return dirname_of(claude_dir, out, out_size);
}

int main(int argc, char **argv) {
  char files_dir[PATH_MAX] = "";
  int have_files_dir = derive_files_dir(files_dir, sizeof(files_dir));

  /* Loader: env wins, then the same candidates EngineExecutor
   * probes for agy, in the same order. */
  char loader[PATH_MAX] = "";
  const char *env_loader = getenv("ANTIGRAVITON_CLAUDE_LOADER");
  if (path_exists(env_loader)) {
    snprintf(loader, sizeof(loader), "%s", env_loader);
  } else if (have_files_dir) {
    static const char *candidates[] = {
        "engine/glibc/lib/ld-linux-aarch64.so.1",
        "runtime/lib/ld-linux-aarch64.so.1",
        "tmp/engine/glibc/lib/ld-linux-aarch64.so.1",
    };
    for (size_t i = 0; i < sizeof(candidates) / sizeof(candidates[0]); i++) {
      char candidate[PATH_MAX];
      if (join_path(candidate, sizeof(candidate), files_dir, candidates[i]) &&
          path_exists(candidate)) {
        snprintf(loader, sizeof(loader), "%s", candidate);
        break;
      }
    }
  }

  /* Stock binary: env wins, then <filesDir>/claude/bin/claude. */
  char binary[PATH_MAX] = "";
  const char *env_binary = getenv("ANTIGRAVITON_CLAUDE_BINARY");
  if (path_exists(env_binary)) {
    snprintf(binary, sizeof(binary), "%s", env_binary);
  } else if (have_files_dir) {
    join_path(binary, sizeof(binary), files_dir, "claude/bin/claude");
  }

  if (!path_exists(loader) || !path_exists(binary)) {
    fprintf(stderr,
            "claude-launcher: loader or Claude binary not found "
            "(loader=%s binary=%s)\n",
            loader[0] ? loader : "?", binary[0] ? binary : "?");
    return 127;
  }

  /* Library search path for the loader: env wins, else the glibc
   * lib dir plus the app prefix lib dir, mirroring the agy spawn. */
  char library_path[PATH_MAX * 2] = "";
  const char *env_library_path = getenv("ANTIGRAVITON_CLAUDE_LIBRARY_PATH");
  if (env_library_path != NULL && env_library_path[0] != '\0') {
    snprintf(library_path, sizeof(library_path), "%s", env_library_path);
  } else if (have_files_dir) {
    static const char *lib_dirs[] = {
        "engine/glibc/lib",
        "runtime/lib",
        "tmp/engine/glibc/lib",
    };
    for (size_t i = 0; i < sizeof(lib_dirs) / sizeof(lib_dirs[0]); i++) {
      char candidate[PATH_MAX];
      if (join_path(candidate, sizeof(candidate), files_dir, lib_dirs[i]) &&
          path_exists(candidate)) {
        append_list_entry(library_path, sizeof(library_path), candidate);
        break;
      }
    }
    char prefix_lib[PATH_MAX];
    if (join_path(prefix_lib, sizeof(prefix_lib), files_dir, "usr/lib") &&
        path_exists(prefix_lib)) {
      append_list_entry(library_path, sizeof(library_path), prefix_lib);
    }
  }

  /* Shims: env wins, else the three installed beside the binary.
   * LD_PRELOAD is overwritten either way (see header). */
  char shims[PATH_MAX * 2] = "";
  const char *env_shims = getenv("ANTIGRAVITON_CLAUDE_SHIMS");
  if (env_shims != NULL && env_shims[0] != '\0') {
    snprintf(shims, sizeof(shims), "%s", env_shims);
  } else if (have_files_dir) {
    static const char *shim_names[] = {
        "claude/shims/libexecpath_shim.so",
        "claude/shims/libresolv_shim.so",
        "claude/shims/libuname_shim.so",
    };
    for (size_t i = 0; i < sizeof(shim_names) / sizeof(shim_names[0]); i++) {
      char candidate[PATH_MAX];
      if (join_path(candidate, sizeof(candidate), files_dir, shim_names[i]) &&
          path_exists(candidate)) {
        append_list_entry(shims, sizeof(shims), candidate);
      }
    }
  }
  if (shims[0] != '\0') {
    setenv("LD_PRELOAD", shims, 1);
  } else {
    unsetenv("LD_PRELOAD");
  }

  /* TMPDIR: Android has no writable /tmp. The driver sets both
   * variables; fill whichever is missing from the other, or from
   * the app tmp dir, so re-execs through filtered environments
   * still land somewhere writable. */
  const char *tmpdir = getenv("TMPDIR");
  const char *claude_tmpdir = getenv("CLAUDE_CODE_TMPDIR");
  if ((tmpdir == NULL || tmpdir[0] == '\0') &&
      claude_tmpdir != NULL && claude_tmpdir[0] != '\0') {
    setenv("TMPDIR", claude_tmpdir, 1);
    tmpdir = claude_tmpdir;
  }
  if ((claude_tmpdir == NULL || claude_tmpdir[0] == '\0') &&
      tmpdir != NULL && tmpdir[0] != '\0') {
    setenv("CLAUDE_CODE_TMPDIR", tmpdir, 1);
    claude_tmpdir = tmpdir;
  }
  if ((tmpdir == NULL || tmpdir[0] == '\0') && have_files_dir) {
    char derived_tmp[PATH_MAX];
    if (join_path(derived_tmp, sizeof(derived_tmp), files_dir, "tmp")) {
      setenv("TMPDIR", derived_tmp, 1);
      setenv("CLAUDE_CODE_TMPDIR", derived_tmp, 1);
    }
  }

  /* The binary is version-pinned and hash-verified by the
   * installer; the in-session updater must never replace it. */
  if (getenv("DISABLE_AUTOUPDATER") == NULL) {
    setenv("DISABLE_AUTOUPDATER", "1", 1);
  }

  /* argv for the loader: [loader, --library-path, libs, binary,
   * argv0, argv1, ...]. ld.so consumes everything up to and
   * including the program path, so Claude's argv starts at the
   * caller's argv[0], preserved verbatim. */
  char **loader_argv = malloc(sizeof(char *) * (size_t)(argc + 5));
  if (loader_argv == NULL) {
    fprintf(stderr, "claude-launcher: out of memory\n");
    return 127;
  }
  int out = 0;
  loader_argv[out++] = loader;
  if (library_path[0] != '\0') {
    loader_argv[out++] = "--library-path";
    loader_argv[out++] = library_path;
  }
  loader_argv[out++] = binary;
  if (argc > 0 && argv[0] != NULL) {
    loader_argv[out++] = argv[0];
    for (int i = 1; i < argc; i++) {
      loader_argv[out++] = argv[i];
    }
  } else {
    loader_argv[out++] = binary;
  }
  loader_argv[out] = NULL;

  execv(loader, loader_argv);
  fprintf(stderr, "claude-launcher: could not exec loader %s\n", loader);
  return 127;
}
