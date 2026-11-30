/*
 * minis_root_exec.c — Lightweight real-root mount-namespace + chroot launcher
 * for OpenMinis Next Android Root Sandbox.
 *
 * Runs as uid=0 (invoked via su -mm / Sui / TempRoot), immediately isolates its
 * own mount namespace (CLONE_NEWNS + MS_SLAVE) so per-session bind mounts never
 * leak or collide across concurrent chat sessions, applies all requested bind
 * mounts into the Alpine rootfs, chroots, sets env vars, and execs the guest.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <sched.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define MAX_MOUNTS 128
#define MAX_ENVS 256

struct mount_spec {
    const char *src;
    const char *dst_rel;
    bool recursive;
    bool optional;
};

static int mkdir_p(const char *path, mode_t mode) {
    char tmp[PATH_MAX];
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(tmp)) return -1;
    memcpy(tmp, path, len + 1);
    if (tmp[len - 1] == '/' && len > 1) tmp[len - 1] = '\0';

    for (char *p = tmp + 1; *p; p++) {
        if (*p == '/') {
            *p = '\0';
            if (mkdir(tmp, mode) != 0 && errno != EEXIST) {
                return -1;
            }
            *p = '/';
        }
    }
    if (mkdir(tmp, mode) != 0 && errno != EEXIST) {
        return -1;
    }
    return 0;
}

static bool path_exists(const char *path, bool *is_dir) {
    struct stat st;
    if (stat(path, &st) != 0) return false;
    if (is_dir) *is_dir = S_ISDIR(st.st_mode);
    return true;
}

static int apply_bind(const char *rootfs, const struct mount_spec *m) {
    bool src_is_dir = false;
    if (!path_exists(m->src, &src_is_dir)) {
        if (m->optional) return 0;
        fprintf(stderr, "minis_root_exec: source missing: %s\n", m->src);
        return -1;
    }

    char target[PATH_MAX];
    const char *rel = m->dst_rel;
    while (*rel == '/') rel++;
    int n = snprintf(target, sizeof(target), "%s/%s", rootfs, rel);
    if (n <= 0 || (size_t)n >= sizeof(target)) return -1;

    if (src_is_dir) {
        if (mkdir_p(target, 0755) != 0) {
            if (m->optional) return 0;
            fprintf(stderr, "minis_root_exec: mkdir_p %s failed: %s\n", target, strerror(errno));
            return -1;
        }
    } else {
        char parent[PATH_MAX];
        strncpy(parent, target, sizeof(parent) - 1);
        parent[sizeof(parent) - 1] = '\0';
        char *slash = strrchr(parent, '/');
        if (slash && slash != parent) {
            *slash = '\0';
            mkdir_p(parent, 0755);
        }
        int fd = open(target, O_CREAT | O_WRONLY, 0755);
        if (fd >= 0) close(fd);
    }

    unsigned long flags = MS_BIND | (m->recursive ? MS_REC : 0);
    if (mount(m->src, target, NULL, flags, NULL) != 0) {
        if (m->recursive) {
            /* Fallback to non-recursive bind if MS_REC fails on restricted mount */
            if (mount(m->src, target, NULL, MS_BIND, NULL) == 0) {
                return 0;
            }
        }
        if (m->optional) return 0;
        fprintf(stderr, "minis_root_exec: mount %s -> %s failed: %s\n",
                m->src, target, strerror(errno));
        return -1;
    }
    return 0;
}

static bool parse_mount_pair(char *arg, struct mount_spec *out, bool recursive, bool optional) {
    /* Split on the last ':' unless single path */
    char *colon = strchr(arg, ':');
    if (!colon) {
        out->src = arg;
        out->dst_rel = arg;
    } else {
        *colon = '\0';
        out->src = arg;
        out->dst_rel = colon + 1;
    }
    out->recursive = recursive;
    out->optional = optional;
    return out->src[0] != '\0' && out->dst_rel[0] != '\0';
}

int main(int argc, char **argv) {
    const char *rootfs = NULL;
    const char *cwd = "/root";
    struct mount_spec mounts[MAX_MOUNTS];
    int mount_count = 0;
    const char *envs[MAX_ENVS];
    int env_count = 0;

    int i = 1;
    for (; i < argc; i++) {
        if (strcmp(argv[i], "--") == 0) {
            i++;
            break;
        } else if (strcmp(argv[i], "--rootfs") == 0 && i + 1 < argc) {
            rootfs = argv[++i];
        } else if (strcmp(argv[i], "--cwd") == 0 && i + 1 < argc) {
            cwd = argv[++i];
        } else if (strcmp(argv[i], "--bind") == 0 && i + 1 < argc) {
            if (mount_count < MAX_MOUNTS &&
                parse_mount_pair(argv[++i], &mounts[mount_count], false, false)) {
                mount_count++;
            }
        } else if (strcmp(argv[i], "--opt-bind") == 0 && i + 1 < argc) {
            if (mount_count < MAX_MOUNTS &&
                parse_mount_pair(argv[++i], &mounts[mount_count], false, true)) {
                mount_count++;
            }
        } else if (strcmp(argv[i], "--rbind") == 0 && i + 1 < argc) {
            if (mount_count < MAX_MOUNTS &&
                parse_mount_pair(argv[++i], &mounts[mount_count], true, false)) {
                mount_count++;
            }
        } else if (strcmp(argv[i], "--opt-rbind") == 0 && i + 1 < argc) {
            if (mount_count < MAX_MOUNTS &&
                parse_mount_pair(argv[++i], &mounts[mount_count], true, true)) {
                mount_count++;
            }
        } else if (strcmp(argv[i], "--env") == 0 && i + 1 < argc) {
            if (env_count < MAX_ENVS) {
                envs[env_count++] = argv[++i];
            }
        } else {
            fprintf(stderr, "minis_root_exec: unknown arg: %s\n", argv[i]);
            return 2;
        }
    }

    if (!rootfs || i >= argc) {
        fprintf(stderr, "Usage: minis_root_exec --rootfs <dir> [--cwd <dir>] [--bind s:d] -- <cmd...>\n");
        return 2;
    }

    if (geteuid() != 0) {
        fprintf(stderr, "minis_root_exec: requires uid=0 (current euid=%u)\n", (unsigned)geteuid());
        return 126;
    }

    /* Isolate mount namespace so all bind mounts auto-clean on process exit. */
    if (unshare(CLONE_NEWNS) == 0) {
        /* Receive mount propagations from host (e.g. remount-rw) without leaking ours back. */
        if (mount(NULL, "/", NULL, MS_REC | MS_SLAVE, NULL) != 0) {
            mount(NULL, "/", NULL, MS_REC | MS_PRIVATE, NULL);
        }
    }

    for (int m = 0; m < mount_count; m++) {
        if (apply_bind(rootfs, &mounts[m]) != 0) {
            return 1;
        }
    }

    if (chroot(rootfs) != 0) {
        fprintf(stderr, "minis_root_exec: chroot(%s) failed: %s\n", rootfs, strerror(errno));
        return 1;
    }

    if (chdir(cwd) != 0) {
        if (chdir("/") != 0) {
            fprintf(stderr, "minis_root_exec: chdir(/) failed: %s\n", strerror(errno));
            return 1;
        }
    }

    for (int e = 0; e < env_count; e++) {
        const char *kv = envs[e];
        const char *eq = strchr(kv, '=');
        if (eq && eq > kv) {
            size_t klen = (size_t)(eq - kv);
            char *key = (char *)malloc(klen + 1);
            if (key) {
                memcpy(key, kv, klen);
                key[klen] = '\0';
                setenv(key, eq + 1, 1);
                free(key);
            }
        }
    }

    char **guest_argv = &argv[i];
    execvp(guest_argv[0], guest_argv);
    fprintf(stderr, "minis_root_exec: execvp(%s) failed: %s\n", guest_argv[0], strerror(errno));
    return (errno == ENOENT) ? 127 : 126;
}
