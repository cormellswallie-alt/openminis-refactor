#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

// Use UTF-8 bytes instead of modified UTF-8 (notably for supplementary characters).
JNIEXPORT jint JNICALL Java_com_openminis_app_tools_NativeSearch_stamp(
        JNIEnv *env, jobject obj, jbyteArray path, jlongArray dst) {
    (void)obj;
    char name[4096];
    jsize n = (*env)->GetArrayLength(env, path);
    if (n <= 0 || (size_t)n >= sizeof(name) || (*env)->GetArrayLength(env,dst)<6) return -1;
    (*env)->GetByteArrayRegion(env,path,0,n,(jbyte*)name);
    if ((*env)->ExceptionCheck(env) || memchr(name,0,(size_t)n)) return -1;
    name[n]=0;
    struct stat s;
    if (lstat(name,&s)) return -1;
    if (!S_ISREG(s.st_mode) && !S_ISDIR(s.st_mode)) return 0;
    jlong v[] = {(jlong)s.st_dev, (jlong)s.st_ino, (jlong)s.st_size,
        (jlong)s.st_mtim.tv_sec * 1000000000LL + s.st_mtim.tv_nsec,
        (jlong)s.st_ctim.tv_sec * 1000000000LL + s.st_ctim.tv_nsec,
        (jlong)s.st_mode};
    (*env)->SetLongArrayRegion(env,dst,0,6,v);
    return S_ISDIR(s.st_mode) ? 2 : 1;
}

static inline uint8_t fold(uint8_t c) {
    return (c >= 'A' && c <= 'Z') ? c + 32 : c;
}

// Terms are delimited by NUL. Only a definite miss can suppress JVM matching.
// This is bounded work on immutable arrays. No I/O or JNI calls in the critical region.
static int possible(const uint8_t *buf, size_t sz, const uint8_t *terms, size_t end, int ic) {
    // All keys are ASCII. Scan non-ASCII case-fold candidates conservatively,
    // including dotted/dotless I, long S, sharp S, Kelvin sign and ligatures.
    // Fall back for any mixed Latin/Greek/Cyrillic or compatibility character.
    if (ic) {
        for (size_t i=0;i<sz;++i) {
            const uint8_t c=buf[i];
            if (c < 0xc0) continue;
            // Only skip sequences in the CJK unified ideograph range U+4E00..U+9FFF.
            if (i+2>=sz || c<0xe4 || c>0xe9 || (c==0xe4 && buf[i+1]<0xb8) ||
                (buf[i+1]&0xc0)!=0x80 || (buf[i+2]&0xc0)!=0x80) return 1;
            i+=2;
        }
    }
    for (size_t off=0; off<end; ) {
        const uint8_t *needle=terms+off;
        const uint8_t *sep=memchr(needle,0,end-off);
        if (!sep || sep==needle) return 1;
        size_t n=sep-needle;
        off+=n+1;
        if (n>sz) continue;
        if (!ic) {
            const uint8_t *p=buf, *last=buf+sz-n;
            while (p<=last && (p=memchr(p,*needle,(size_t)(last-p)+1))) {
                if (p[n-1]==needle[n-1] && !memcmp(p,needle,n)) return 1;
                ++p;
            }
        } else {
            for (size_t i=0;i<=sz-n;++i) {
                if (fold(buf[i]) != needle[0] || fold(buf[i+n-1])!=needle[n-1]) continue;
                size_t j=1;
                while (j<n && fold(buf[i+j])==needle[j]) ++j;
                if (j==n) return 1;
            }
        }
    }
    return 0;
}

JNIEXPORT jboolean JNICALL Java_com_openminis_app_tools_NativeSearch_possibleMatch(
        JNIEnv *env, jobject obj, jbyteArray data, jbyteArray terms, jboolean ic) {
    (void)obj;
    const jsize size=(*env)->GetArrayLength(env,data), n=(*env)->GetArrayLength(env,terms);
    uint8_t keys[1024];
    if(n<=0 || n>(jsize)sizeof(keys))return JNI_TRUE;
    (*env)->GetByteArrayRegion(env,terms,0,n,(jbyte*)keys);
    if ((*env)->ExceptionCheck(env)) return JNI_TRUE;
    void *p=(*env)->GetPrimitiveArrayCritical(env,data,NULL);
    if(!p) return JNI_TRUE;
    int result=possible(p,(size_t)size,keys,(size_t)n,ic);
    (*env)->ReleasePrimitiveArrayCritical(env,data,p,JNI_ABORT);
    return result?JNI_TRUE:JNI_FALSE;
}

#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#define HOST_READ_LIMIT 262144
#define HOST_BATCH_LIMIT 16

// Caller owns parent. Never resolve a workspace path through a symbolic link.
static int open_below(int parent, char *part, int directory) {
    int fd = parent;
    for (;;) {
        char *slash = strchr(part, '/');
        if (slash) *slash = 0;
        int child = -1;
        if (*part && strcmp(part, ".") && strcmp(part, "..")) {
            child = openat(fd, part, O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK | O_RDONLY |
                           ((slash || directory) ? O_DIRECTORY : 0));
        }
        if (fd != parent) close(fd);
        if (child < 0 || !slash) return child;
        fd = child;
        part = slash + 1;
    }
}

static int copy_path(JNIEnv *env, jbyteArray path, char *name) {
    if (!path) return 0;
    jsize n = (*env)->GetArrayLength(env, path);
    if (n <= 0 || n >= 4096) return 0;
    (*env)->GetByteArrayRegion(env, path, 0, n, (jbyte *)name);
    if ((*env)->ExceptionCheck(env) || memchr(name, 0, n)) return 0;
    name[n] = 0;
    return 1;
}

static jbyteArray read_regular(JNIEnv *env, int fd, size_t *remaining) {
    struct stat s;
    if (fstat(fd, &s) || !S_ISREG(s.st_mode) || s.st_nlink != 1 ||
        s.st_size < 0 || (uint64_t)s.st_size > *remaining) return NULL;
    *remaining -= (size_t)s.st_size;
    jbyte data[16384];
    jbyteArray a = (*env)->NewByteArray(env, (jsize)s.st_size);
    if (!a) return NULL;
    for (jsize offset = 0; offset < s.st_size;) {
        size_t remain = (size_t)(s.st_size - offset);
        ssize_t got = read(fd, data, remain < sizeof(data) ? remain : sizeof(data));
        if (got < 0 && errno == EINTR) continue;
        if (got <= 0) return NULL;
        (*env)->SetByteArrayRegion(env, a, offset, (jsize)got, data);
        if ((*env)->ExceptionCheck(env)) return NULL;
        offset += (jsize)got;
    }
    unsigned char extra;
    return read(fd, &extra, 1) == 0 ? a : NULL;
}

static jbyteArray read_one(JNIEnv *env, int root, jbyteArray path, size_t *remaining) {
    char name[4096];
    if (!copy_path(env, path, name)) return NULL;
    int fd = open_below(root, name, 0);
    if (fd < 0) return NULL;
    jbyteArray result = read_regular(env, fd, remaining);
    close(fd);
    return result;
}

static int open_base(JNIEnv *env, jbyteArray root) {
    char dir[4096];
    if (!copy_path(env, root, dir) || dir[0] != '/') return -1;
    return open(dir, O_CLOEXEC | O_DIRECTORY | O_RDONLY | O_NOFOLLOW);
}

JNIEXPORT jbyteArray JNICALL Java_com_openminis_app_tools_NativeSearch_readBelow(
        JNIEnv *env, jobject obj, jbyteArray root, jbyteArray path) {
    (void)obj;
    int fd = open_base(env, root);
    if (fd < 0) return NULL;
    size_t remaining = HOST_READ_LIMIT;
    jbyteArray result = read_one(env, fd, path, &remaining);
    close(fd);
    return result;
}

JNIEXPORT jobjectArray JNICALL Java_com_openminis_app_tools_NativeSearch_readBatchBelow(
        JNIEnv *env, jobject obj, jbyteArray root, jbyteArray workspace,
        jobjectArray paths, jobject interrupted) {
    (void)obj;
    if (!paths) return NULL;
    jsize count = (*env)->GetArrayLength(env, paths);
    if (count < 2 || count > HOST_BATCH_LIMIT) return NULL;
    jmethodID check = NULL;
    if (interrupted) {
        jclass type = (*env)->GetObjectClass(env, interrupted);
        if (!type) return NULL;
        check = (*env)->GetMethodID(env, type, "getAsBoolean", "()Z");
        if (!check) return NULL;
    }
    jclass bytes = (*env)->FindClass(env, "[B");
    if (!bytes) return NULL;
    jobjectArray result = (*env)->NewObjectArray(env, count, bytes, NULL);
    if (!result) return NULL;
    // root is Context.filesDir. Check even the session and workspace directories.
    char dir[4096];
    if (!copy_path(env, workspace, dir)) return NULL;
    const char prefix[] = "minis-sessions/";
    if (strncmp(dir, prefix, sizeof(prefix) - 1)) return NULL;
    const char *suffix = strchr(dir + sizeof(prefix) - 1, '/');
    if (!suffix || strcmp(suffix, "/workspace")) return NULL;
    int base = open_base(env, root);
    if (base < 0) return NULL;
    int fd = open_below(base, dir, 1);
    close(base);
    if (fd < 0) return NULL;
    size_t remaining = HOST_READ_LIMIT;
    for (jsize i = 0; i < count; ++i) {
        if (check) {
            jboolean stop = (*env)->CallBooleanMethod(env, interrupted, check);
            if ((*env)->ExceptionCheck(env) || stop) goto fail;
        }
        jbyteArray path = (*env)->GetObjectArrayElement(env, paths, i);
        if (!path) goto fail;
        jbyteArray data = read_one(env, fd, path, &remaining);
        (*env)->DeleteLocalRef(env, path);
        if (!data) goto fail;
        (*env)->SetObjectArrayElement(env, result, i, data);
        (*env)->DeleteLocalRef(env, data);
        if ((*env)->ExceptionCheck(env)) goto fail;
    }
    close(fd);
    return result;
fail:
    close(fd);
    return NULL;
}

// Inspect Alpine's guest links as text. Never follow an absolute guest link on Android.
static int busybox_link(int fd, const char *name, const char *relative) {
    char target[64];
    ssize_t n = readlinkat(fd, name, target, sizeof(target));
    if (n <= 0 || (size_t)n >= sizeof(target) || memchr(target, 0, (size_t)n)) return 0;
    target[n] = 0;
    return !strcmp(target, "/bin/busybox") || !strcmp(target, relative);
}

// 0 means missing, 1 a stock BusyBox applet, -1 an override or an uncertain lookup.
static int lookup_applet(int parent, const char *dir, const char *op, const char *relative) {
    int fd = openat(parent, dir, O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW | O_RDONLY);
    if (fd < 0) return errno == ENOENT ? 0 : -1;
    errno = 0;
    int found = busybox_link(fd, op, relative) ? 1 : (errno == ENOENT ? 0 : -1);
    close(fd);
    return found;
}

static int stock_applet(int root, const char *op) {
    const int flags = O_CLOEXEC | O_DIRECTORY | O_NOFOLLOW | O_RDONLY;
    int bin = openat(root, "bin", flags);
    if (bin < 0) return 0;
    int usr = -1, local = -1, found = 0;
    struct stat st;
    if (fstatat(bin, "busybox", &st, AT_SYMLINK_NOFOLLOW) || !S_ISREG(st.st_mode) ||
        !(st.st_mode & S_IXUSR) || !busybox_link(bin, "sh", "busybox")) goto done;
    usr = openat(root, "usr", flags);
    if (usr < 0) goto done;
    local = openat(usr, "local", flags);
    if (local < 0 && errno != ENOENT) goto done;
    // Same order as HostReadPolicy.DEFAULT_PATH. Nothing after /bin is accelerated.
    if (local >= 0) {
        found = lookup_applet(local, "sbin", op, "../../../bin/busybox");
        if (!found) found = lookup_applet(local, "bin", op, "../../../bin/busybox");
    }
    if (!found) found = lookup_applet(usr, "sbin", op, "../../bin/busybox");
    if (!found) found = lookup_applet(usr, "bin", op, "../../bin/busybox");
    if (!found) found = lookup_applet(root, "sbin", op, "../bin/busybox");
    if (!found) found = busybox_link(bin, op, "busybox");
done:
    if (local >= 0) close(local);
    if (usr >= 0) close(usr);
    close(bin);
    return found == 1;
}

JNIEXPORT jboolean JNICALL Java_com_openminis_app_tools_NativeSearch_isBusyBoxApplet(
        JNIEnv *env, jobject obj, jbyteArray root, jbyteArray command) {
    (void)obj;
    char op[4096];
    if (!copy_path(env, command, op) || (strcmp(op, "cat") && strcmp(op, "wc") &&
        strcmp(op, "head") && strcmp(op, "tail"))) return JNI_FALSE;
    int fd = open_base(env, root);
    if (fd < 0) return JNI_FALSE;
    int ok = stock_applet(fd, op);
    close(fd);
    return ok ? JNI_TRUE : JNI_FALSE;
}
