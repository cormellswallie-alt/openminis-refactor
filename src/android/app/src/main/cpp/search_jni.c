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
// Refuse links in every component below the app-owned workspace. No device/FIFO reads.
JNIEXPORT jbyteArray JNICALL Java_com_openminis_app_tools_NativeSearch_readBelow(
        JNIEnv *env, jobject obj, jbyteArray root, jbyteArray path) {
    (void)obj;
    char dir[4096], name[4096];
    jsize n=(*env)->GetArrayLength(env,root), m=(*env)->GetArrayLength(env,path);
    if(n<=0 || m<=0 || n>=4096 || m>=4096) return NULL;
    (*env)->GetByteArrayRegion(env,root,0,n,(jbyte*)dir);
    (*env)->GetByteArrayRegion(env,path,0,m,(jbyte*)name);
    if((*env)->ExceptionCheck(env) || memchr(name,0,m) || memchr(dir,0,n))return NULL;
    dir[n]=name[m]=0;
    if(name[0]=='/' || name[m-1]=='/')return NULL;
    int fd=open(dir,O_CLOEXEC|O_DIRECTORY|O_RDONLY|O_NOFOLLOW);
    if(fd<0)return NULL;
    char *part=name;
    for (;;) {
        char *slash=strchr(part,'/');
        if(slash)*slash=0;
        if(!*part || !strcmp(part,".") || !strcmp(part,"..")) {close(fd);return NULL;}
        int child=openat(fd,part,O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK|O_RDONLY|(slash ? O_DIRECTORY : 0));
        close(fd);
        if(child<0)return NULL;
        fd=child;
        if(!slash)break;
        part=slash+1;
    }
    struct stat s;
    if(fstat(fd,&s)||!S_ISREG(s.st_mode)||s.st_size<0||s.st_size>262144){close(fd);return NULL;}
    jbyte data[16384];
    jbyteArray a=(*env)->NewByteArray(env,(jsize)s.st_size);
    if(!a){ close(fd); return NULL; }
    for (jsize offset=0;offset<s.st_size;) {
        size_t remain=(size_t)(s.st_size-offset);
        ssize_t got=read(fd,data,remain<sizeof(data)?remain:sizeof(data));
        if(got<0 && errno==EINTR)continue;
        if(got<=0){close(fd);return NULL;}
        (*env)->SetByteArrayRegion(env,a,offset,(jsize)got,data);
        if((*env)->ExceptionCheck(env)){close(fd);return NULL;}
        offset+=(jsize)got;
    }
    unsigned char extra;
    ssize_t last=read(fd,&extra,1);
    close(fd);
    return last==0?a:NULL;
}
