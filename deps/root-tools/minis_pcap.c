/*
 * minis_pcap.c — Real root AF_PACKET (SOCK_DGRAM / LINKTYPE_LINUX_SLL) packet
 * capturer for OpenMinis Next Android.
 *
 * Works uniformly across Ethernet (wlan0), cellular raw-IP (rmnet_data0),
 * VPN tunnel (tun0), loopback (lo), and `any` interface with zero external
 * binary dependencies. Writes standard Wireshark-compatible libpcap 2.4 files
 * and streams compact JSONL packet summaries to stdout in real time.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <linux/if_ether.h>
#include <linux/if_packet.h>
#include <net/if.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#define PCAP_MAGIC 0xA1B2C3D4u
#define LINKTYPE_LINUX_SLL 113u
#define MAX_BUF 65536

static volatile sig_atomic_t g_stop = 0;

static void handle_sig(int sig) {
    (void)sig;
    g_stop = 1;
}

struct pcap_global_hdr {
    uint32_t magic_number;
    uint16_t version_major;
    uint16_t version_minor;
    int32_t thiszone;
    uint32_t sigfigs;
    uint32_t snaplen;
    uint32_t network;
} __attribute__((packed));

struct pcap_rec_hdr {
    uint32_t ts_sec;
    uint32_t ts_usec;
    uint32_t incl_len;
    uint32_t orig_len;
} __attribute__((packed));

struct sll_hdr {
    uint16_t pkttype;
    uint16_t hatype;
    uint16_t halen;
    uint8_t addr[8];
    uint16_t protocol;
} __attribute__((packed));

static void json_escape_print(const char *src, size_t len) {
    putchar('"');
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)src[i];
        if (c == '"' || c == '\\') {
            putchar('\\');
            putchar((int)c);
        } else if (c >= 0x20 && c <= 0x7E) {
            putchar((int)c);
        } else if (c == '\r') {
            fputs("\\r", stdout);
        } else if (c == '\n') {
            fputs("\\n", stdout);
        } else if (c == '\t') {
            fputs("\\t", stdout);
        } else {
            putchar('.');
        }
    }
    putchar('"');
}

static void extract_ascii_preview(const uint8_t *payload, size_t plen, char *out, size_t out_cap) {
    size_t o = 0;
    size_t max_scan = plen < 160 ? plen : 160;
    size_t printable = 0;
    for (size_t i = 0; i < max_scan && o + 1 < out_cap; i++) {
        uint8_t c = payload[i];
        if (c >= 0x20 && c <= 0x7E) {
            out[o++] = (char)c;
            printable++;
        } else if (c == '\r' || c == '\n' || c == '\t') {
            out[o++] = ' ';
        } else {
            out[o++] = '.';
        }
    }
    out[o] = '\0';
    if (printable < 4) {
        /* Emit short hex prefix for binary payloads */
        size_t hex_len = plen < 24 ? plen : 24;
        o = 0;
        for (size_t i = 0; i < hex_len && o + 3 < out_cap; i++) {
            int n = snprintf(out + o, out_cap - o, "%02x%s", payload[i], (i + 1 < hex_len) ? " " : "");
            if (n > 0) o += (size_t)n;
        }
        out[o] = '\0';
    }
}

static void format_tcp_flags(uint8_t flags, char *out, size_t cap) {
    out[0] = '\0';
    const struct { uint8_t bit; const char *name; } map[] = {
        {0x02, "SYN"}, {0x10, "ACK"}, {0x01, "FIN"},
        {0x04, "RST"}, {0x08, "PSH"}, {0x20, "URG"},
    };
    bool first = true;
    for (size_t i = 0; i < sizeof(map) / sizeof(map[0]); i++) {
        if (flags & map[i].bit) {
            if (!first) strncat(out, ",", cap - strlen(out) - 1);
            strncat(out, map[i].name, cap - strlen(out) - 1);
            first = false;
        }
    }
}

static const char *pkttype_dir(uint8_t pt) {
    switch (pt) {
        case PACKET_OUTGOING: return "out";
        case PACKET_HOST: return "in";
        case PACKET_BROADCAST: return "bcast";
        case PACKET_MULTICAST: return "mcast";
        default: return "other";
    }
}

int main(int argc, char **argv) {
    const char *iface = "any";
    const char *pcap_path = NULL;
    const char *host_filter = NULL;
    const char *proto_filter = "all";
    int port_filter = 0;
    uint64_t max_packets = 0;
    int duration_sec = 0;
    uint32_t snaplen = 65535;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--iface") == 0 && i + 1 < argc) {
            iface = argv[++i];
        } else if (strcmp(argv[i], "--pcap") == 0 && i + 1 < argc) {
            pcap_path = argv[++i];
        } else if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) {
            port_filter = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--host") == 0 && i + 1 < argc) {
            host_filter = argv[++i];
        } else if (strcmp(argv[i], "--proto") == 0 && i + 1 < argc) {
            proto_filter = argv[++i];
        } else if (strcmp(argv[i], "--max-packets") == 0 && i + 1 < argc) {
            max_packets = strtoull(argv[++i], NULL, 10);
        } else if (strcmp(argv[i], "--duration") == 0 && i + 1 < argc) {
            duration_sec = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--snaplen") == 0 && i + 1 < argc) {
            long s = atol(argv[++i]);
            if (s >= 64 && s <= 65535) snaplen = (uint32_t)s;
        }
    }

    signal(SIGINT, handle_sig);
    signal(SIGTERM, handle_sig);
    signal(SIGPIPE, handle_sig);

    int sock = socket(AF_PACKET, SOCK_DGRAM, htons(ETH_P_ALL));
    if (sock < 0) {
        fprintf(stderr, "minis_pcap: socket(AF_PACKET) failed: %s (uid=%u)\n",
                strerror(errno), (unsigned)geteuid());
        return 1;
    }

    if (strcmp(iface, "any") != 0 && iface[0] != '\0') {
        unsigned int ifidx = if_nametoindex(iface);
        if (ifidx == 0) {
            fprintf(stderr, "minis_pcap: unknown interface '%s'\n", iface);
            close(sock);
            return 2;
        }
        struct sockaddr_ll sll;
        memset(&sll, 0, sizeof(sll));
        sll.sll_family = AF_PACKET;
        sll.sll_protocol = htons(ETH_P_ALL);
        sll.sll_ifindex = (int)ifidx;
        if (bind(sock, (struct sockaddr *)&sll, sizeof(sll)) != 0) {
            fprintf(stderr, "minis_pcap: bind(%s) failed: %s\n", iface, strerror(errno));
            close(sock);
            return 2;
        }
    }

    FILE *pcap_fp = NULL;
    if (pcap_path && pcap_path[0]) {
        pcap_fp = fopen(pcap_path, "wb");
        if (!pcap_fp) {
            fprintf(stderr, "minis_pcap: open pcap '%s' failed: %s\n", pcap_path, strerror(errno));
            close(sock);
            return 3;
        }
        struct pcap_global_hdr gh;
        gh.magic_number = PCAP_MAGIC;
        gh.version_major = 2;
        gh.version_minor = 4;
        gh.thiszone = 0;
        gh.sigfigs = 0;
        gh.snaplen = snaplen + (uint32_t)sizeof(struct sll_hdr);
        gh.network = LINKTYPE_LINUX_SLL;
        fwrite(&gh, sizeof(gh), 1, pcap_fp);
        fflush(pcap_fp);
    }

    setvbuf(stdout, NULL, _IOLBF, 0);

    uint8_t *buf = (uint8_t *)malloc(MAX_BUF);
    if (!buf) {
        if (pcap_fp) fclose(pcap_fp);
        close(sock);
        return 4;
    }

    time_t start_sec = time(NULL);
    uint64_t seq = 0;

    while (!g_stop) {
        if (duration_sec > 0 && (int)(time(NULL) - start_sec) >= duration_sec) {
            break;
        }
        if (max_packets > 0 && seq >= max_packets) {
            break;
        }

        fd_set rfds;
        FD_ZERO(&rfds);
        FD_SET(sock, &rfds);
        struct timeval tv = {0, 250000};
        int ready = select(sock + 1, &rfds, NULL, NULL, &tv);
        if (ready < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ready == 0) continue;

        struct sockaddr_ll from;
        socklen_t from_len = sizeof(from);
        ssize_t n = recvfrom(sock, buf, MAX_BUF, 0, (struct sockaddr *)&from, &from_len);
        if (n <= 0) {
            if (errno == EINTR) continue;
            break;
        }

        uint16_t eth_proto = ntohs(from.sll_protocol);
        char src_ip[INET6_ADDRSTRLEN] = "";
        char dst_ip[INET6_ADDRSTRLEN] = "";
        int src_port = 0;
        int dst_port = 0;
        const char *proto_name = "OTHER";
        char tcp_flags[32] = "";
        const uint8_t *l4_payload = NULL;
        size_t l4_payload_len = 0;

        if (eth_proto == ETH_P_IP && n >= 20) {
            uint8_t ihl = (uint8_t)((buf[0] & 0x0F) * 4);
            uint8_t ip_proto = buf[9];
            inet_ntop(AF_INET, buf + 12, src_ip, sizeof(src_ip));
            inet_ntop(AF_INET, buf + 16, dst_ip, sizeof(dst_ip));

            if (ihl >= 20 && (size_t)n >= ihl) {
                const uint8_t *l4 = buf + ihl;
                size_t l4_len = (size_t)n - ihl;
                if (ip_proto == IPPROTO_TCP && l4_len >= 20) {
                    proto_name = "TCP";
                    src_port = (l4[0] << 8) | l4[1];
                    dst_port = (l4[2] << 8) | l4[3];
                    uint8_t data_off = (uint8_t)(((l4[12] >> 4) & 0x0F) * 4);
                    format_tcp_flags(l4[13], tcp_flags, sizeof(tcp_flags));
                    if (data_off >= 20 && l4_len > data_off) {
                        l4_payload = l4 + data_off;
                        l4_payload_len = l4_len - data_off;
                    }
                } else if (ip_proto == IPPROTO_UDP && l4_len >= 8) {
                    proto_name = "UDP";
                    src_port = (l4[0] << 8) | l4[1];
                    dst_port = (l4[2] << 8) | l4[3];
                    if (l4_len > 8) {
                        l4_payload = l4 + 8;
                        l4_payload_len = l4_len - 8;
                    }
                } else if (ip_proto == IPPROTO_ICMP) {
                    proto_name = "ICMP";
                }
            }
        } else if (eth_proto == ETH_P_IPV6 && n >= 40) {
            uint8_t next_hdr = buf[6];
            inet_ntop(AF_INET6, buf + 8, src_ip, sizeof(src_ip));
            inet_ntop(AF_INET6, buf + 24, dst_ip, sizeof(dst_ip));
            const uint8_t *l4 = buf + 40;
            size_t l4_len = (size_t)n - 40;
            if (next_hdr == IPPROTO_TCP && l4_len >= 20) {
                proto_name = "TCP";
                src_port = (l4[0] << 8) | l4[1];
                dst_port = (l4[2] << 8) | l4[3];
                uint8_t data_off = (uint8_t)(((l4[12] >> 4) & 0x0F) * 4);
                format_tcp_flags(l4[13], tcp_flags, sizeof(tcp_flags));
                if (data_off >= 20 && l4_len > data_off) {
                    l4_payload = l4 + data_off;
                    l4_payload_len = l4_len - data_off;
                }
            } else if (next_hdr == IPPROTO_UDP && l4_len >= 8) {
                proto_name = "UDP";
                src_port = (l4[0] << 8) | l4[1];
                dst_port = (l4[2] << 8) | l4[3];
                if (l4_len > 8) {
                    l4_payload = l4 + 8;
                    l4_payload_len = l4_len - 8;
                }
            } else if (next_hdr == IPPROTO_ICMPV6) {
                proto_name = "ICMPV6";
            }
        } else if (eth_proto == ETH_P_ARP) {
            proto_name = "ARP";
        } else {
            continue;
        }

        /* Apply filters */
        if (strcasecmp(proto_filter, "all") != 0 && proto_filter[0] != '\0') {
            if (strcasecmp(proto_filter, proto_name) != 0) {
                if (!(strcasecmp(proto_filter, "icmp") == 0 && strcmp(proto_name, "ICMPV6") == 0)) {
                    continue;
                }
            }
        }
        if (port_filter > 0 && src_port != port_filter && dst_port != port_filter) {
            continue;
        }
        if (host_filter && host_filter[0]) {
            if (!strstr(src_ip, host_filter) && !strstr(dst_ip, host_filter)) {
                continue;
            }
        }

        struct timeval now;
        gettimeofday(&now, NULL);
        seq++;

        /* Write standard LINKTYPE_LINUX_SLL PCAP record */
        if (pcap_fp) {
            struct sll_hdr sll;
            memset(&sll, 0, sizeof(sll));
            sll.pkttype = htons((uint16_t)from.sll_pkttype);
            sll.hatype = htons((uint16_t)from.sll_hatype);
            uint16_t alen = from.sll_halen <= 8 ? from.sll_halen : 8;
            sll.halen = htons(alen);
            if (alen > 0) memcpy(sll.addr, from.sll_addr, alen);
            sll.protocol = from.sll_protocol;

            uint32_t cap_payload = (uint32_t)n;
            if (cap_payload > snaplen) cap_payload = snaplen;
            struct pcap_rec_hdr rh;
            rh.ts_sec = (uint32_t)now.tv_sec;
            rh.ts_usec = (uint32_t)now.tv_usec;
            rh.incl_len = (uint32_t)sizeof(sll) + cap_payload;
            rh.orig_len = (uint32_t)sizeof(sll) + (uint32_t)n;
            fwrite(&rh, sizeof(rh), 1, pcap_fp);
            fwrite(&sll, sizeof(sll), 1, pcap_fp);
            fwrite(buf, 1, cap_payload, pcap_fp);
            if ((seq & 15u) == 0u) fflush(pcap_fp);
        }

        char ifname[IF_NAMESIZE] = "any";
        if (from.sll_ifindex > 0) {
            if (!if_indextoname((unsigned int)from.sll_ifindex, ifname)) {
                snprintf(ifname, sizeof(ifname), "if%d", from.sll_ifindex);
            }
        }

        char preview[192] = "";
        if (l4_payload && l4_payload_len > 0) {
            extract_ascii_preview(l4_payload, l4_payload_len, preview, sizeof(preview));
        }

        uint64_t ts_ms = (uint64_t)now.tv_sec * 1000ULL + (uint64_t)(now.tv_usec / 1000);
        printf("{\"seq\":%llu,\"tsMs\":%llu,\"iface\":\"%s\",\"dir\":\"%s\","
               "\"proto\":\"%s\",\"srcIp\":\"%s\",\"srcPort\":%d,"
               "\"dstIp\":\"%s\",\"dstPort\":%d,\"len\":%zd,\"flags\":\"%s\",\"preview\":",
               (unsigned long long)seq,
               (unsigned long long)ts_ms,
               ifname,
               pkttype_dir(from.sll_pkttype),
               proto_name,
               src_ip, src_port,
               dst_ip, dst_port,
               n,
               tcp_flags);
        json_escape_print(preview, strlen(preview));
        fputs("}\n", stdout);
    }

    free(buf);
    if (pcap_fp) {
        fflush(pcap_fp);
        fclose(pcap_fp);
    }
    close(sock);
    return 0;
}
