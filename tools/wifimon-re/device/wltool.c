/* wltool: root test tool for bcmdhd monitor experiments (dev devices only, never shipped).
 *   wltool get <if> <ioctl>            WLC_* get, int
 *   wltool set <if> <ioctl> <int>      WLC_* set, int
 *   wltool iog <if> <name>             iovar get, prints first 16 bytes + int
 *   wltool ios <if> <name> <int>       iovar set, int
 *   wltool iox <if> <name> <hex>       iovar set, raw bytes
 *   wltool priv <if> "<CMD ...>"       Android private command, prints reply
 *   wltool up|down <if>
 *   wltool promisc <if> 0|1            IFF_PROMISC
 *   wltool cap <if> <secs>             count frames on an AF_PACKET socket, dump first few
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <linux/if_packet.h>
#include <linux/sockios.h>
#include <net/ethernet.h>
#include <net/if.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define WLC_GET_VAR 262
#define WLC_SET_VAR 263
static int cs;

typedef struct { uint32_t cmd; void *buf; uint32_t len; uint8_t set; uint32_t used, needed; } wl_ioctl_t;

static int wl(const char *ifn, uint32_t cmd, void *buf, uint32_t len, int set) {
    struct { wl_ioctl_t ioc; uint32_t driver; } req;
    struct ifreq ifr;
    memset(&req, 0, sizeof(req)); memset(&ifr, 0, sizeof(ifr));
    req.ioc.cmd = cmd; req.ioc.buf = buf; req.ioc.len = len; req.ioc.set = (uint8_t)set;
    strncpy(ifr.ifr_name, ifn, IFNAMSIZ - 1);
    ifr.ifr_data = (void *)&req;
    return ioctl(cs, SIOCDEVPRIVATE, &ifr) < 0 ? -errno : 0;
}

static int dhd(const char *ifn, uint32_t cmd, void *buf, uint32_t len, int set) {
    struct { wl_ioctl_t ioc; uint32_t driver; } req;
    struct ifreq ifr;
    memset(&req, 0, sizeof(req)); memset(&ifr, 0, sizeof(ifr));
    req.ioc.cmd = cmd; req.ioc.buf = buf; req.ioc.len = len; req.ioc.set = (uint8_t)set;
    req.driver = 0x00444944; /* DHD_IOCTL_MAGIC */
    strncpy(ifr.ifr_name, ifn, IFNAMSIZ - 1);
    ifr.ifr_data = (void *)&req;
    return ioctl(cs, SIOCDEVPRIVATE, &ifr) < 0 ? -errno : 0;
}

/* dongle memory read via the DHD "membytes" iovar, in chunks */
static int dmem_read(const char *ifn, uint32_t addr, uint32_t size, uint8_t *out) {
    static uint8_t b[8192];
    for (uint32_t off = 0; off < size;) {
        uint32_t n = size - off > 4096 ? 4096 : size - off;
        memset(b, 0, sizeof(b)); memcpy(b, "membytes", 9);
        uint32_t a = addr + off; memcpy(b + 9, &a, 4); memcpy(b + 13, &n, 4);
        int r = dhd(ifn, 2 /* DHD_GET_VAR */, b, n > 17 ? n : 17, 0);
        if (r) return r;
        memcpy(out + off, b, n); off += n;
    }
    return 0;
}

static int flags(const char *ifn, int bit, int on) {
    struct ifreq ifr; memset(&ifr, 0, sizeof(ifr)); strncpy(ifr.ifr_name, ifn, IFNAMSIZ - 1);
    if (ioctl(cs, SIOCGIFFLAGS, &ifr) < 0) return -errno;
    if (on) ifr.ifr_flags |= bit; else ifr.ifr_flags &= ~bit;
    return ioctl(cs, SIOCSIFFLAGS, &ifr) < 0 ? -errno : 0;
}

static void hex(const uint8_t *b, int n) { for (int i = 0; i < n; i++) printf("%02x", b[i]); }

static int64_t ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000LL + t.tv_nsec / 1000000; }

static int rc(int r) { if (r < 0) printf("error %d (%s)\n", r, strerror(-r)); return r < 0 ? 1 : 0; }

int main(int argc, char **argv) {
    if (argc < 3) { fprintf(stderr, "see source header for usage\n"); return 2; }
    cs = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    const char *op = argv[1], *ifn = argv[2];
    if (!strcmp(op, "get") && argc > 3) {
        int32_t v = 0; int r = wl(ifn, (uint32_t)atoi(argv[3]), &v, sizeof(v), 0);
        if (!r) printf("%d (0x%x)\n", v, (unsigned)v); return rc(r);
    }
    if (!strcmp(op, "set") && argc > 4) {
        int32_t v = (int32_t)strtol(argv[4], NULL, 0); return rc(wl(ifn, (uint32_t)atoi(argv[3]), &v, sizeof(v), 1)) || (printf("ok\n"), 0);
    }
    if (!strcmp(op, "iog") && argc > 3) {
        uint8_t b[1024] = {0}; strncpy((char *)b, argv[3], 64);
        int r = wl(ifn, WLC_GET_VAR, b, sizeof(b), 0);
        if (!r) { int32_t v; memcpy(&v, b, 4); printf("int %d (0x%x) bytes ", v, (unsigned)v); hex(b, 32); printf("\n"); }
        return rc(r);
    }
    if ((!strcmp(op, "ios") || !strcmp(op, "iox")) && argc > 4) {
        uint8_t b[1024] = {0}; size_t n = strlen(argv[3]) + 1; memcpy(b, argv[3], n);
        size_t len = n;
        if (op[2] == 's') { int32_t v = (int32_t)strtol(argv[4], NULL, 0); memcpy(b + n, &v, 4); len += 4; }
        else { const char *h = argv[4]; while (h[0] && h[1] && len < sizeof(b)) { unsigned x; sscanf(h, "%2x", &x); b[len++] = (uint8_t)x; h += 2; } }
        int r = wl(ifn, WLC_SET_VAR, b, (uint32_t)len, 1); if (!r) printf("ok\n"); return rc(r);
    }
    if (!strcmp(op, "gvx") && argc > 4) { /* gvx <if> <name> <hex> [outlen]: GET_VAR with binary params, hexdump reply */
        static uint8_t b[8192]; memset(b, 0, sizeof(b)); size_t n = strlen(argv[3]) + 1; memcpy(b, argv[3], n);
        size_t len = n; const char *h = argv[4];
        while (h[0] && h[1] && len < sizeof(b)) { unsigned x; sscanf(h, "%2x", &x); b[len++] = (uint8_t)x; h += 2; }
        uint32_t ol = argc > 5 ? (uint32_t)strtoul(argv[5], NULL, 0) : 1024; if (ol < len) ol = (uint32_t)len; if (ol > sizeof(b)) ol = sizeof(b);
        int r = wl(ifn, WLC_GET_VAR, b, ol, 0);
        if (!r) for (uint32_t i = 0; i < ol; i += 16) { printf("%04x:", i); for (uint32_t j = i; j < i + 16 && j < ol; j++) printf(" %02x", b[j]); printf("\n"); }
        return rc(r);
    }
    if (!strcmp(op, "ioc") && argc > 4) { /* ioc <if> <cmd> <hex> [set]: raw ioctl, print reply */
        uint8_t b[512] = {0}; size_t len = 0; const char *h = argv[4];
        while (h[0] && h[1] && len < sizeof(b)) { unsigned x; sscanf(h, "%2x", &x); b[len++] = (uint8_t)x; h += 2; }
        int r = wl(ifn, (uint32_t)atoi(argv[3]), b, (uint32_t)(len < 16 ? 16 : len), argc > 5);
        if (!r) { hex(b, 16); printf("\n"); } return rc(r);
    }
    if (!strcmp(op, "dmem") && argc > 5) { /* dmem <if> <addr> <size> <file|-> */
        uint32_t a = (uint32_t)strtoul(argv[3], NULL, 0), n = (uint32_t)strtoul(argv[4], NULL, 0);
        uint8_t *o = calloc(1, n ? n : 1); int r = dmem_read(ifn, a, n, o);
        if (r) return rc(r);
        if (!strcmp(argv[5], "-")) { for (uint32_t i = 0; i < n; i += 16) { printf("%08x: ", a + i); hex(o + i, n - i < 16 ? (int)(n - i) : 16); printf("\n"); } }
        else { FILE *f = fopen(argv[5], "wb"); if (!f) return rc(-errno); fwrite(o, 1, n, f); fclose(f); printf("wrote %u bytes\n", n); }
        return 0;
    }
    if (!strcmp(op, "dget") && argc > 3) { /* dget <if> <dhd iovar>: DHD iovar get, print */
        static uint8_t b[8192]; memset(b, 0, sizeof(b)); strncpy((char *)b, argv[3], 64);
        int r = dhd(ifn, 2, b, sizeof(b), 0); if (r) return rc(r);
        int32_t v; memcpy(&v, b, 4); printf("int %d bytes ", v); hex(b, 32); printf("\n%.300s\n", (char *)b); return 0;
    }
    if (!strcmp(op, "dstr") && argc > 3) { /* dstr <if> <dhd iovar>: DHD iovar get, print as text */
        static uint8_t b[65536]; memset(b, 0, sizeof(b)); strncpy((char *)b, argv[3], 64);
        int r = dhd(ifn, 2, b, sizeof(b) - 1, 0); if (r) return rc(r);
        fwrite(b, 1, strnlen((char *)b, sizeof(b)), stdout); printf("\n"); return 0;
    }
    if (!strcmp(op, "dset") && argc > 4) { /* dset <if> <dhd iovar> <int> */
        static uint8_t b[256]; memset(b, 0, sizeof(b)); size_t n = strlen(argv[3]) + 1; memcpy(b, argv[3], n);
        int32_t v = (int32_t)strtol(argv[4], NULL, 0); memcpy(b + n, &v, 4);
        int r = dhd(ifn, 3, b, (uint32_t)(n + (argc > 5 ? atoi(argv[5]) : 4)), 1); if (!r) printf("ok\n"); return rc(r);
    }
    if (!strcmp(op, "dsetx") && argc > 4) { /* dsetx <if> <dhd iovar> <hex> */
        static uint8_t b[512]; memset(b, 0, sizeof(b)); size_t n = strlen(argv[3]) + 1; memcpy(b, argv[3], n);
        const char *h = argv[4]; size_t len = n; while (h[0] && h[1] && len < sizeof(b)) { unsigned x; sscanf(h, "%2x", &x); b[len++] = (uint8_t)x; h += 2; }
        int r = dhd(ifn, 3, b, (uint32_t)len, 1); if (!r) printf("ok\n"); return rc(r);
    }
    if (!strcmp(op, "fwrd") && argc > 5) { /* fwrd <if> <addr> <len> <file|->: read dongle memory via patched "art" GET */
        uint32_t a = (uint32_t)strtoul(argv[3], NULL, 0), n = (uint32_t)strtoul(argv[4], NULL, 0);
        uint8_t *o = calloc(1, n + 16); static uint8_t b[1100];
        for (uint32_t off = 0; off < n;) {
            uint32_t c = n - off > 1024 ? 1024 : n - off, aa = a + off;
            memset(b, 0, sizeof(b)); memcpy(b, "art", 4); uint32_t mg = 0xAB00AB00u; memcpy(b + 4, &mg, 4); memcpy(b + 8, &aa, 4); memcpy(b + 12, &c, 4);
            int r = wl(ifn, WLC_GET_VAR, b, 1040, 0);
            if (r) { fprintf(stderr, "at 0x%x: ", aa); return rc(r); }
            memcpy(o + off, b, c); off += c;
        }
        if (!strcmp(argv[5], "-")) { for (uint32_t i = 0; i < n; i += 16) { printf("%08x: ", a + i); hex(o + i, n - i < 16 ? (int)(n - i) : 16); printf("\n"); } }
        else { FILE *f = fopen(argv[5], "wb"); fwrite(o, 1, n, f); fclose(f); printf("wrote %u\n", n); }
        return 0;
    }
    if (!strcmp(op, "dcore") && argc > 5) { /* dcore <if> <coreidx> <offset> <nwords>: core register dump via dump_dongle */
        static uint8_t b[4096]; memset(b, 0, sizeof(b)); memcpy(b, "dump_dongle", 12);
        uint32_t in[3] = {0, (uint32_t)strtoul(argv[3], NULL, 0), (uint32_t)strtoul(argv[4], NULL, 0)}; memcpy(b + 12, in, 12);
        uint32_t nw = (uint32_t)strtoul(argv[5], NULL, 0);
        int r = dhd(ifn, 2, b, 16 + 4 * nw + 4, 0); if (r) return rc(r);
        uint32_t *o = (uint32_t *)b; printf("addr 0x%08x id 0x%x rev %u n %u:", o[0], o[1], o[2], o[3]);
        for (uint32_t i = 0; i < o[3] / 4 && i < nw; i++) printf(" %08x", o[4 + i]); printf("\n"); return 0;
    }
    if (!strcmp(op, "fwpoke") && argc > 4) { /* fwpoke <if> <addr> <val>: firmware-side word store via patched "art" */
        static uint8_t b[64]; memset(b, 0, sizeof(b)); memcpy(b, "art", 4);
        uint32_t w3[3] = {0xAB00AB01u, (uint32_t)strtoul(argv[3], NULL, 0), (uint32_t)strtoul(argv[4], NULL, 0)}; memcpy(b + 4, w3, 12);
        int r = wl(ifn, WLC_SET_VAR, b, 16, 1); if (!r) printf("ok\n"); return rc(r);
    }
    if (!strcmp(op, "dmemw") && argc > 4) { /* dmemw <if> <addr> <hex>: write dongle memory */
        static uint8_t b[4096]; memset(b, 0, sizeof(b)); memcpy(b, "membytes", 9);
        uint32_t a = (uint32_t)strtoul(argv[3], NULL, 0), n = 0; const char *h = argv[4];
        while (h[0] && h[1] && n < 2048) { unsigned x; sscanf(h, "%2x", &x); b[17 + n++] = (uint8_t)x; h += 2; }
        memcpy(b + 9, &a, 4); memcpy(b + 13, &n, 4);
        int r = dhd(ifn, 3 /* DHD_SET_VAR */, b, 17 + n, 1); if (!r) printf("ok\n"); return rc(r);
    }
    if (!strcmp(op, "priv") && argc > 3) {
        char buf[4096] = {0}; strncpy(buf, argv[3], sizeof(buf) - 1);
        struct { char *buf; int used_len; int total_len; } pc = {buf, (int)strlen(buf) + 1, (int)sizeof(buf)};
        struct ifreq ifr; memset(&ifr, 0, sizeof(ifr)); strncpy(ifr.ifr_name, ifn, IFNAMSIZ - 1); ifr.ifr_data = (void *)&pc;
        int r = ioctl(cs, SIOCDEVPRIVATE + 1, &ifr); int e = errno;
        printf("ret %d reply \"%.200s\"\n", r, buf); return r < 0 ? rc(-e) : 0;
    }
    if (!strcmp(op, "up") || !strcmp(op, "down")) { int r = flags(ifn, IFF_UP, op[0] == 'u'); if (!r) printf("ok\n"); return rc(r); }
    if (!strcmp(op, "promisc") && argc > 3) { int r = flags(ifn, IFF_PROMISC, atoi(argv[3])); if (!r) printf("ok\n"); return rc(r); }
    if (!strcmp(op, "cap") && argc > 3) {
        int s = socket(AF_PACKET, SOCK_RAW | SOCK_CLOEXEC, htons(ETH_P_ALL));
        if (s < 0) return rc(-errno);
        struct sockaddr_ll sll = {.sll_family = AF_PACKET, .sll_protocol = htons(ETH_P_ALL), .sll_ifindex = (int)if_nametoindex(ifn)};
        if (bind(s, (struct sockaddr *)&sll, sizeof(sll)) < 0) return rc(-errno);
        int64_t end = ms() + atoi(argv[3]) * 1000LL; long n = 0, bytes = 0, errs = 0;
        static long sub[4][16]; static uint8_t a2s[512][6], a3s[512][6]; int na2 = 0, na3 = 0;
        uint8_t b[4096];
        while (ms() < end) {
            struct pollfd p = {s, POLLIN, 0};
            if (poll(&p, 1, (int)(end - ms())) <= 0) continue;
            ssize_t k = recv(s, b, sizeof(b), MSG_DONTWAIT);
            if (k < 0) { int e; socklen_t l = sizeof(e); getsockopt(s, SOL_SOCKET, SO_ERROR, &e, &l); errs++; continue; }
            if (n < 3) { printf("frame %zd B: ", k); hex(b, k < 48 ? (int)k : 48); printf("\n"); }
            n++; bytes += k;
            if (k >= 4 && b[0] == 0) {
                int rl = b[2] | b[3] << 8;
                if (k >= rl + 16) {
                    const uint8_t *f = b + rl; int t = (f[0] >> 2) & 3, st2 = (f[0] >> 4) & 15;
                    sub[t][st2]++;
                    if (k >= rl + 16) { /* A2 (transmitter) where present */
                        const uint8_t *a2 = f + 10; int found = 0;
                        for (int i = 0; i < na2; i++) if (!memcmp(a2s[i], a2, 6)) { found = 1; break; }
                        if (!found && na2 < 512) memcpy(a2s[na2++], a2, 6);
                    }
                    if (k >= rl + 22) {
                        const uint8_t *a3 = f + 16; int found = 0;
                        for (int i = 0; i < na3; i++) if (!memcmp(a3s[i], a3, 6)) { found = 1; break; }
                        if (!found && na3 < 512) memcpy(a3s[na3++], a3, 6);
                    }
                }
            }
        }
        struct tpacket_stats st = {0}; socklen_t l = sizeof(st);
        getsockopt(s, SOL_PACKET, PACKET_STATISTICS, &st, &l);
        printf("frames %ld bytes %ld errors %ld (kernel: %u seen, %u dropped)\n", n, bytes, errs, st.tp_packets, st.tp_drops);
        static const char *tn[] = {"mgmt", "ctrl", "data", "ext"};
        for (int t = 0; t < 4; t++) for (int x = 0; x < 16; x++) if (sub[t][x]) printf("  %s/%d: %ld\n", tn[t], x, sub[t][x]);
        printf("  distinct A2 %d, distinct A3 %d\n", na2, na3);
        return 0;
    }
    fprintf(stderr, "bad usage\n"); return 2;
}
