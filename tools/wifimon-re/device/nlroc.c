/* nlroc <ifname> <freq> <roc_ms> <rounds>
 * Register for probe-request RX on <ifname>, then REMAIN_ON_CHANNEL <freq> repeatedly and
 * count NL80211_CMD_FRAME events (with a frame-subtype histogram and distinct TA count). */
#include <errno.h>
#include <linux/genetlink.h>
#include <linux/netlink.h>
#include <linux/nl80211.h>
#include <net/if.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

static int fd, fam;
static uint32_t seq = 1;
static int64_t ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000LL + t.tv_nsec / 1000000; }

struct msg { struct nlmsghdr n; struct genlmsghdr g; char buf[1024]; };
static void put(struct msg *m, uint16_t type, const void *d, uint16_t len) {
    struct nlattr *a = (struct nlattr *)((char *)m + NLMSG_ALIGN(m->n.nlmsg_len));
    a->nla_type = type; a->nla_len = NLA_HDRLEN + len; memcpy((char *)a + NLA_HDRLEN, d, len);
    m->n.nlmsg_len = NLMSG_ALIGN(m->n.nlmsg_len) + NLA_ALIGN(a->nla_len);
}
static void begin(struct msg *m, uint16_t type, uint8_t cmd) {
    memset(m, 0, sizeof(*m)); m->n.nlmsg_len = NLMSG_LENGTH(GENL_HDRLEN); m->n.nlmsg_type = type;
    m->n.nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK; m->n.nlmsg_seq = ++seq; m->g.cmd = cmd; m->g.version = 1;
}
static long sub[16], p2p, wild, named; static uint8_t tas[1024][6]; static int nta; static long frames;
static void on_frame(struct nlattr *a, int len) {
    for (; len >= NLA_HDRLEN && a->nla_len >= NLA_HDRLEN && a->nla_len <= len;
         len -= NLA_ALIGN(a->nla_len), a = (struct nlattr *)((char *)a + NLA_ALIGN(a->nla_len))) {
        if ((a->nla_type & NLA_TYPE_MASK) != NL80211_ATTR_FRAME) continue;
        const uint8_t *f = (const uint8_t *)a + NLA_HDRLEN; int fl = a->nla_len - NLA_HDRLEN;
        if (fl < 16) return;
        frames++; sub[(f[0] >> 4) & 15]++;
        if (((f[0] >> 4) & 15) == 4) {
            int isp2p = 0, o = 24;
            while (o + 2 <= fl && o + 2 + f[o + 1] <= fl) {
                if (f[o] == 0 && o == 24) { if (f[o + 1] == 0) wild++; else named++; }
                if (f[o] == 0xdd && f[o + 1] >= 4 && f[o + 2] == 0x50 && f[o + 3] == 0x6f && f[o + 4] == 0x9a && f[o + 5] == 0x09) isp2p = 1;
                o += 2 + f[o + 1];
            }
            p2p += isp2p;
        }
        for (int i = 0; i < nta; i++) if (!memcmp(tas[i], f + 10, 6)) return;
        if (nta < 1024) memcpy(tas[nta++], f + 10, 6);
        return;
    }
}
/* read until ack for seq (returns error) or until deadline; counts frames meanwhile */
static int pump(uint32_t want, int64_t until) {
    char b[16384];
    for (;;) {
        int64_t left = until - ms(); if (left <= 0) return want ? -ETIMEDOUT : 0;
        struct pollfd p = {fd, POLLIN, 0}; if (poll(&p, 1, (int)left) <= 0) continue;
        ssize_t n = recv(fd, b, sizeof(b), 0); if (n <= 0) continue;
        for (struct nlmsghdr *h = (void *)b; NLMSG_OK(h, (size_t)n); h = NLMSG_NEXT(h, n)) {
            if (h->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = NLMSG_DATA(h);
                if (want && h->nlmsg_seq == want) return e->error;
            } else if (h->nlmsg_type == fam) {
                struct genlmsghdr *g = NLMSG_DATA(h);
                if (g->cmd == NL80211_CMD_FRAME)
                    on_frame((struct nlattr *)((char *)g + GENL_HDRLEN), h->nlmsg_len - NLMSG_LENGTH(GENL_HDRLEN));
                else if (want == 0 && g->cmd == NL80211_CMD_CANCEL_REMAIN_ON_CHANNEL) return 1; /* roc expired */
            }
        }
    }
}
static int xact(struct msg *m) { uint32_t s = m->n.nlmsg_seq; if (send(fd, m, m->n.nlmsg_len, 0) < 0) return -errno; return pump(s, ms() + 3000); }

int main(int argc, char **argv) {
    if (argc < 5) { fprintf(stderr, "usage: nlroc <if> <freq> <roc_ms> <rounds>\n"); return 2; }
    uint32_t ifi = if_nametoindex(argv[1]), freq = atoi(argv[2]), dur = atoi(argv[3]); int rounds = atoi(argv[4]);
    if (!ifi) { perror("if"); return 1; }
    fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_GENERIC);
    struct sockaddr_nl sa = {.nl_family = AF_NETLINK}; bind(fd, (void *)&sa, sizeof(sa));
    int one = 1; setsockopt(fd, SOL_NETLINK, NETLINK_EXT_ACK, &one, sizeof(one));
    /* resolve nl80211 family id */
    struct msg m; begin(&m, GENL_ID_CTRL, CTRL_CMD_GETFAMILY); m.g.version = 1;
    put(&m, CTRL_ATTR_FAMILY_NAME, "nl80211", 8); send(fd, &m, m.n.nlmsg_len, 0);
    char b[8192]; ssize_t n = recv(fd, b, sizeof(b), 0);
    struct nlmsghdr *h = (void *)b; struct nlattr *a = (void *)((char *)NLMSG_DATA(h) + GENL_HDRLEN);
    int len = h->nlmsg_len - NLMSG_LENGTH(GENL_HDRLEN);
    for (; len > 0; len -= NLA_ALIGN(a->nla_len), a = (void *)((char *)a + NLA_ALIGN(a->nla_len)))
        if (a->nla_type == CTRL_ATTR_FAMILY_ID) fam = *(uint16_t *)((char *)a + NLA_HDRLEN);
    (void)n; recv(fd, b, sizeof(b), MSG_DONTWAIT); /* ack */
    if (!fam) { fprintf(stderr, "no nl80211\n"); return 1; }
    begin(&m, fam, NL80211_CMD_REGISTER_FRAME); put(&m, NL80211_ATTR_IFINDEX, &ifi, 4);
    uint16_t ft = 0x0040; put(&m, NL80211_ATTR_FRAME_TYPE, &ft, 2); put(&m, NL80211_ATTR_FRAME_MATCH, "", 0);
    printf("register probe-req: %d\n", xact(&m));
    int64_t t0 = ms();
    for (int r = 0; r < rounds; r++) {
        begin(&m, fam, NL80211_CMD_REMAIN_ON_CHANNEL); put(&m, NL80211_ATTR_IFINDEX, &ifi, 4);
        put(&m, NL80211_ATTR_WIPHY_FREQ, &freq, 4); put(&m, NL80211_ATTR_DURATION, &dur, 4);
        int e = xact(&m);
        if (e) { printf("roc %d: %d (%s)\n", r, e, strerror(-e)); usleep(500000); continue; }
        pump(0, ms() + dur + 1000);
    }
    printf("frames %ld in %lld ms, distinct TA %d (probe: p2p-ie %ld, wildcard ssid %ld, named ssid %ld)\n", frames, (long long)(ms() - t0), nta, p2p, wild, named);
    for (int i = 0; i < 16; i++) if (sub[i]) printf("  mgmt/%d: %ld\n", i, sub[i]);
    return 0;
}
