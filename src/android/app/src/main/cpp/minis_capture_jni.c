/*
 * minis_capture_jni.c — JNI bridge for reading Linux SO_ORIGINAL_DST /
 * IP6T_SO_ORIGINAL_DST on sockets redirected by iptables NAT REDIRECT.
 */
#include <arpa/inet.h>
#include <jni.h>
#include <netinet/in.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>

#ifndef SOL_IP
#define SOL_IP IPPROTO_IP
#endif

#ifndef SOL_IPV6
#define SOL_IPV6 IPPROTO_IPV6
#endif

#ifndef SO_ORIGINAL_DST
#define SO_ORIGINAL_DST 80
#endif

#ifndef IP6T_SO_ORIGINAL_DST
#define IP6T_SO_ORIGINAL_DST 80
#endif

JNIEXPORT jstring JNICALL
Java_com_openminis_app_capture_CaptureSocketBridge_nativeGetOriginalDst(
        JNIEnv *env,
        jobject thiz,
        jint fd) {
    (void)thiz;
    if (fd < 0) {
        return NULL;
    }

    char out[128];

    struct sockaddr_in addr4;
    memset(&addr4, 0, sizeof(addr4));
    socklen_t len4 = sizeof(addr4);
    if (getsockopt((int)fd, SOL_IP, SO_ORIGINAL_DST, &addr4, &len4) == 0 &&
        addr4.sin_family == AF_INET) {
        char ip[INET_ADDRSTRLEN];
        if (inet_ntop(AF_INET, &addr4.sin_addr, ip, sizeof(ip)) != NULL) {
            snprintf(out, sizeof(out), "%s:%u", ip, (unsigned)ntohs(addr4.sin_port));
            return (*env)->NewStringUTF(env, out);
        }
    }

    struct sockaddr_in6 addr6;
    memset(&addr6, 0, sizeof(addr6));
    socklen_t len6 = sizeof(addr6);
    if (getsockopt((int)fd, SOL_IPV6, IP6T_SO_ORIGINAL_DST, &addr6, &len6) == 0 &&
        addr6.sin6_family == AF_INET6) {
        char ip[INET6_ADDRSTRLEN];
        if (inet_ntop(AF_INET6, &addr6.sin6_addr, ip, sizeof(ip)) != NULL) {
            snprintf(out, sizeof(out), "[%s]:%u", ip, (unsigned)ntohs(addr6.sin6_port));
            return (*env)->NewStringUTF(env, out);
        }
    }

    return NULL;
}
