/*
 * execpath-shim — LD_PRELOAD interposer that points the processes
 * Claude spawns at the app launcher instead of the bare stock
 * binary: it rewrites CLAUDE_CODE_EXECPATH in every child's
 * environment, and it redirects a spawn of the binary itself.
 *
 * Claude's shell snapshot re-execs its embedded tools through
 * that variable:
 *
 *     local _cc_bin="${CLAUDE_CODE_EXECPATH:-}"
 *     [[ -x $_cc_bin ]] || _cc_bin=$HOME/.local/bin/claude
 *     (exec -a ugrep "$_cc_bin" -G ...)
 *
 * Claude sets it to process.execPath. Under the app's glibc
 * loader that is the loader's path, not the launcher, so the
 * re-exec would start the loader with no program and the Bash
 * tool's grep/find would die. Rewriting the child's envp routes
 * the re-exec back through the launcher, which re-arms the shims
 * and hands off to the binary with argv[0] preserved.
 *
 * Claude also spawns process.execPath directly (remote-control
 * sessions). A spawn whose path lies under the binary directory
 * goes to the launcher instead, argv untouched so argv[0]
 * dispatch still works: the bare binary's glibc PT_INTERP does
 * not exist on Android, so exec'ing it directly fails with
 * ENOENT. The launcher lives OUTSIDE the binary directory, so
 * spawning the launcher itself never matches the prefix. The
 * redirect is also skipped inside the launcher process itself
 * (defense in depth: the launcher is spawned without LD_PRELOAD,
 * but a child that re-execs it with the shims armed must not
 * loop).
 *
 * The rewrite REPLACES an existing entry and never appends one.
 * Claude always sets the variable, so that is enough to fix the
 * re-exec; when it is absent the snapshot's own
 * $HOME/.local/bin/claude fallback already reaches the launcher
 * (the installer symlinks it there), and staying out of unrelated
 * children's environments keeps the blast radius to the case that
 * is actually broken.
 *
 * Paths come from the environment the driver sets
 * (ANTIGRAVITON_CLAUDE_LAUNCHER, ANTIGRAVITON_CLAUDE_BIN_DIR),
 * because filesDir varies by user profile and cannot be baked
 * in. LAUNCHER_PATH / BINARY_DIR are only fallbacks for children
 * whose environment was filtered by an intermediary (the primary
 * user profile's paths).
 *
 * Freestanding, like the other shims: no libc of its own, dlsym
 * and getenv left undefined and resolved from the loading
 * process's libc at load — deliberately NO -ldl, so the object
 * carries no DT_NEEDED.
 *
 * aarch64 only. Adapted from the MIT-licensed
 * gtbuchanan/claude-code-termux (src/launcher-shim.c), verified
 * 8 Dec 2026; the runtime path lookup is this app's own.
 */

#ifndef LAUNCHER_PATH
#error "LAUNCHER_PATH must be defined at compile time"
#endif

#ifndef BINARY_DIR
#error "BINARY_DIR must be defined at compile time"
#endif

#define RTLD_NEXT ((void *)-1L)
extern void *dlsym(void *handle, const char *symbol);

static const char kKey[] = "CLAUDE_CODE_EXECPATH=";

/*
 * Upper bounds on what we will rewrite. The copies live on the
 * caller's stack, so they must be bounded — posix_spawn runs on
 * whichever thread Bun spawns from, and those stacks are not the
 * main thread's. A real environment is a few dozen entries;
 * anything past these bounds is forwarded untouched rather than
 * truncated, since a wrong environment is worse than an unfixed
 * one.
 */
#define MAX_ENV_ENTRIES 1024
#define MAX_PATH_LEN 1024

typedef char *(*getenv_fn)(const char *);

/* One environment value, or the compiled-in fallback. Resolved
 * once per variable; a race between threads writes the same
 * value, so it is benign. */
static const char *env_or_fallback(const char *name, const char *fallback,
                                   const char **cache) {
  if (*cache == 0) {
    const char *value = fallback;
    getenv_fn real_getenv = (getenv_fn)dlsym(RTLD_NEXT, "getenv");
    if (real_getenv != 0) {
      const char *from_env = real_getenv(name);
      if (from_env != 0 && from_env[0] != '\0') {
        value = from_env;
      }
    }
    *cache = value;
  }
  return *cache;
}

static const char *launcher_path(void) {
  static const char *cached = 0;
  return env_or_fallback("ANTIGRAVITON_CLAUDE_LAUNCHER", LAUNCHER_PATH,
                         &cached);
}

static const char *binary_dir(void) {
  static const char *cached = 0;
  return env_or_fallback("ANTIGRAVITON_CLAUDE_BIN_DIR", BINARY_DIR, &cached);
}

/* Freestanding prefix test — no libc. Returns 1 iff s starts
 * with prefix. */
static int has_prefix(const char *s, const char *prefix) {
  if (s == 0) {
    return 0;
  }
  for (const char *p = prefix; *p != '\0'; p++, s++) {
    if (*s != *p) {
      return 0;
    }
  }
  return 1;
}

static int is_execpath_entry(const char *s) { return has_prefix(s, kKey); }

static long raw_readlinkat(const char *path, char *buf, unsigned long size) {
  register long x8 __asm__("x8") = 78;   /* __NR_readlinkat on aarch64 */
  register long x0 __asm__("x0") = -100; /* AT_FDCWD */
  register long x1 __asm__("x1") = (long)path;
  register long x2 __asm__("x2") = (long)buf;
  register long x3 __asm__("x3") = (long)size;
  __asm__ volatile("svc #0"
                   : "+r"(x0)
                   : "r"(x8), "r"(x1), "r"(x2), "r"(x3)
                   : "memory");
  return x0;
}

/* 1 iff this process is the launcher. readlinkat does not
 * NUL-terminate; the length must match exactly, so a longer
 * target is told apart from an exact match. */
static int in_launcher(void) {
  const char *launcher = launcher_path();
  char self[MAX_PATH_LEN + 1];
  long n = raw_readlinkat("/proc/self/exe", self, sizeof(self));
  if (n <= 0) {
    return 0;
  }
  long i = 0;
  while (launcher[i] != '\0') {
    if (i >= n || self[i] != launcher[i]) {
      return 0;
    }
    i++;
  }
  return i == n;
}

/* The path to exec: the launcher for the bare binary, else path
 * unchanged. A bare file name for execvpe/posix_spawnp has no
 * slash, so it never matches. */
static const char *redirect_path(const char *path) {
  return has_prefix(path, binary_dir()) && !in_launcher() ? launcher_path()
                                                          : path;
}

static int env_len(char *const *envp) {
  int n = 0;
  if (envp != 0) {
    while (envp[n] != 0) {
      n++;
    }
  }
  return n;
}

/*
 * Copy envp into `out` with any CLAUDE_CODE_EXECPATH entry
 * replaced by "CLAUDE_CODE_EXECPATH=<launcher>", built into
 * `entry_buf`. Returns 1 when `out` holds the rewritten
 * environment and 0 when the caller should forward the original
 * (nothing to replace, or too large to copy). The copy loops
 * carry a branch per byte/entry, so no memcpy libcall is emitted
 * for them — which matters under -nostdlib, where one would be
 * an unresolvable symbol.
 */
static int rewrite_env(char *const *envp, const char **out, int cap,
                       char *entry_buf, int entry_cap) {
  int n = env_len(envp);
  if (n >= cap) {
    return 0;
  }
  const char *launcher = launcher_path();
  int pos = 0;
  for (int i = 0; kKey[i] != '\0'; i++) {
    if (pos + 1 >= entry_cap) {
      return 0;
    }
    entry_buf[pos++] = kKey[i];
  }
  for (int i = 0; launcher[i] != '\0'; i++) {
    if (pos + 1 >= entry_cap) {
      return 0;
    }
    entry_buf[pos++] = launcher[i];
  }
  entry_buf[pos] = '\0';
  int found = 0;
  for (int i = 0; i < n; i++) {
    if (is_execpath_entry(envp[i])) {
      out[i] = entry_buf;
      found = 1;
    } else {
      out[i] = envp[i];
    }
  }
  out[n] = 0;
  return found;
}

typedef int (*execve_fn)(const char *, char *const *, char *const *);
/* file_actions/attrp are opaque here: they are forwarded
 * untouched, so the shim avoids depending on the spawn.h types
 * matching between the toolchain that builds it and the glibc
 * runtime that loads it. pid_t is int on aarch64. */
typedef int (*spawn_fn)(int *, const char *, const void *, const void *,
                        char *const *, char *const *);

/* Each interposer resolves the real libc symbol once (RTLD_NEXT
 * skips this preload) and forwards with the path redirected and
 * the environment rewritten; if it cannot be resolved it fails
 * closed (-1) rather than dereferencing a NULL pointer. */
int execve(const char *path, char *const argv[], char *const envp[]) {
  static execve_fn real = 0;
  if (real == 0) {
    real = (execve_fn)dlsym(RTLD_NEXT, "execve");
  }
  if (real == 0) {
    return -1;
  }
  const char *buf[MAX_ENV_ENTRIES + 1];
  char entry_buf[sizeof(kKey) + MAX_PATH_LEN];
  if (!rewrite_env(envp, buf, MAX_ENV_ENTRIES, entry_buf,
                   (int)sizeof(entry_buf))) {
    return real(redirect_path(path), argv, envp);
  }
  return real(redirect_path(path), argv, (char *const *)buf);
}

int execvpe(const char *file, char *const argv[], char *const envp[]) {
  static execve_fn real = 0;
  if (real == 0) {
    real = (execve_fn)dlsym(RTLD_NEXT, "execvpe");
  }
  if (real == 0) {
    return -1;
  }
  const char *buf[MAX_ENV_ENTRIES + 1];
  char entry_buf[sizeof(kKey) + MAX_PATH_LEN];
  if (!rewrite_env(envp, buf, MAX_ENV_ENTRIES, entry_buf,
                   (int)sizeof(entry_buf))) {
    return real(redirect_path(file), argv, envp);
  }
  return real(redirect_path(file), argv, (char *const *)buf);
}

int posix_spawn(int *pid, const char *path, const void *file_actions,
                const void *attrp, char *const argv[], char *const envp[]) {
  static spawn_fn real = 0;
  if (real == 0) {
    real = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawn");
  }
  if (real == 0) {
    return -1;
  }
  const char *buf[MAX_ENV_ENTRIES + 1];
  char entry_buf[sizeof(kKey) + MAX_PATH_LEN];
  if (!rewrite_env(envp, buf, MAX_ENV_ENTRIES, entry_buf,
                   (int)sizeof(entry_buf))) {
    return real(pid, redirect_path(path), file_actions, attrp, argv, envp);
  }
  return real(pid, redirect_path(path), file_actions, attrp, argv,
              (char *const *)buf);
}

int posix_spawnp(int *pid, const char *file, const void *file_actions,
                 const void *attrp, char *const argv[], char *const envp[]) {
  static spawn_fn real = 0;
  if (real == 0) {
    real = (spawn_fn)dlsym(RTLD_NEXT, "posix_spawnp");
  }
  if (real == 0) {
    return -1;
  }
  const char *buf[MAX_ENV_ENTRIES + 1];
  char entry_buf[sizeof(kKey) + MAX_PATH_LEN];
  if (!rewrite_env(envp, buf, MAX_ENV_ENTRIES, entry_buf,
                   (int)sizeof(entry_buf))) {
    return real(pid, redirect_path(file), file_actions, attrp, argv, envp);
  }
  return real(pid, redirect_path(file), file_actions, attrp, argv,
              (char *const *)buf);
}
