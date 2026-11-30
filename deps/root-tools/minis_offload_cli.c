/*
 * minis_offload_cli.c — Native client for OpenMinis NativeOffloadServer over
 * Linux abstract Unix domain socket.
 *
 * Inside Real Root Chroot (where libproot.so is NOT tracing execve), stubs in
 * /usr/local/bin/<handler> invoke this binary so every android-*-cli and
 * minis-* native offload works identically to PRoot mode.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

extern char **environ;

#define MAGIC_REQ 0x46464F4Eu /* 'N' 'O' 'F' 'F' */
#define MAGIC_RSP 0x52464F4Eu /* 'N' 'O' 'F' 'R' */
#define PROTO_VERSION 1u

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += (size_t)n;
        len -= (size_t)n;
    }
    return 0;
}

static int read_all(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    while (len > 0) {
        ssize_t n = read(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        p += (size_t)n;
        len -= (size_t)n;
    }
    return 0;
}

static int write_le32(int fd, uint32_t v) {
    uint8_t b[4];
    b[0] = (uint8_t)(v & 0xFFu);
    b[1] = (uint8_t)((v >> 8) & 0xFFu);
    b[2] = (uint8_t)((v >> 16) & 0xFFu);
    b[3] = (uint8_t)((v >> 24) & 0xFFu);
    return write_all(fd, b, 4);
}

static int read_le32(int fd, uint32_t *out) {
    uint8_t b[4];
    if (read_all(fd, b, 4) != 0) return -1;
    *out = (uint32_t)b[0]
         | ((uint32_t)b[1] << 8)
         | ((uint32_t)b[2] << 16)
         | ((uint32_t)b[3] << 24);
    return 0;
}

static int write_le_string(int fd, const char *s) {
    size_t len = s ? strlen(s) : 0;
    if (write_le32(fd, (uint32_t)len) != 0) return -1;
    if (len > 0 && write_all(fd, s, len) != 0) return -1;
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "Usage: minis_offload_cli <handler-argv0> [args...]\n");
        return 127;
    }

    const char *sock_name = getenv("MINIS_OFFLOAD_SOCKET");
    if (!sock_name || !sock_name[0]) {
        sock_name = "native-offload";
    }

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        fprintf(stderr, "minis_offload_cli: socket failed: %s\n", strerror(errno));
        return 127;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t name_len = strlen(sock_name);
    if (name_len >= sizeof(addr.sun_path) - 1) {
        name_len = sizeof(addr.sun_path) - 2;
    }
    addr.sun_path[0] = '\0'; /* abstract namespace */
    memcpy(addr.sun_path + 1, sock_name, name_len);
    socklen_t addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + name_len);

    if (connect(fd, (struct sockaddr *)&addr, addr_len) != 0) {
        fprintf(stderr, "minis_offload_cli: connect(%s) failed: %s\n", sock_name, strerror(errno));
        close(fd);
        return 127;
    }

    uint32_t req_argc = (uint32_t)(argc - 1);
    if (req_argc > 256) req_argc = 256;

    uint32_t envc = 0;
    if (environ) {
        while (environ[envc] && envc < 4096) envc++;
    }

    char cwd[PATH_MAX];
    if (!getcwd(cwd, sizeof(cwd))) {
        strcpy(cwd, "/");
    }

    if (write_le32(fd, MAGIC_REQ) != 0 ||
        write_le32(fd, PROTO_VERSION) != 0 ||
        write_le32(fd, (uint32_t)getpid()) != 0 ||
        write_le32(fd, req_argc) != 0) {
        close(fd);
        return 127;
    }

    for (uint32_t i = 0; i < req_argc; i++) {
        if (write_le_string(fd, argv[i + 1]) != 0) {
            close(fd);
            return 127;
        }
    }

    if (write_le32(fd, envc) != 0) {
        close(fd);
        return 127;
    }
    for (uint32_t i = 0; i < envc; i++) {
        if (write_le_string(fd, environ[i]) != 0) {
            close(fd);
            return 127;
        }
    }

    if (write_le_string(fd, cwd) != 0) {
        close(fd);
        return 127;
    }

    uint32_t magic_rsp = 0;
    uint32_t exit_code = 1;
    uint32_t path_len = 0;
    if (read_le32(fd, &magic_rsp) != 0 ||
        magic_rsp != MAGIC_RSP ||
        read_le32(fd, &exit_code) != 0 ||
        read_le32(fd, &path_len) != 0 ||
        path_len == 0 || path_len >= PATH_MAX) {
        fprintf(stderr, "minis_offload_cli: invalid response from offload server\n");
        close(fd);
        return 127;
    }

    char tmp_path[PATH_MAX];
    if (read_all(fd, tmp_path, path_len) != 0) {
        close(fd);
        return 127;
    }
    tmp_path[path_len] = '\0';
    close(fd);

    int tfd = open(tmp_path, O_RDONLY);
    if (tfd >= 0) {
        char buf[8192];
        ssize_t n;
        while ((n = read(tfd, buf, sizeof(buf))) > 0) {
            if (write_all(STDOUT_FILENO, buf, (size_t)n) != 0) break;
        }
        close(tfd);
        unlink(tmp_path);
    }

    return (int)(exit_code & 0xFFu);
}
