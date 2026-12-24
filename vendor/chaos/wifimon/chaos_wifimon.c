/*
 * chaos_wifimon: Wi-Fi monitor-mode capture service for ChaOS (Pixel 9 family, bcmdhd).
 *
 * Contract v1 (Flock-You docs/WIFI_MONITOR_DAEMON.md), on /dev/socket/chaos_wifi_monitor:
 *   C: HELLO 1                 S: OK 1 iface=wlan0 bands=2g,5g inject=0 action=1
 *   C: START channels=<MHz,...> dwell_ms=<50..5000> snaplen=<128..4096>
 *                              S: OK, then a pcap stream (LINKTYPE 127, radiotap) until close
 *   C (while streaming, no reply): HOP channels=<list> dwell_ms=<n> | LOCK freq=<MHz> | STOP
 *                              | STOP wifi=on  (the user turned Wi-Fi on: hand the chip back
 *                                               and make sure station Wi-Fi comes up)
 *   C: ACTION freq=<MHz> dst=<mac> body=<hex>   (not while streaming)
 *                              S: OK acked=<0|1> | ERR <code> <text>
 *   C: STATS                   (not while streaming; a ChaOS addition to v1)
 *                              S: OK last=<none|start=.. end=.. frames=.. dropped=.. badfcs=..>
 *
 * Proof that a capture ran, readable afterwards with `adb shell getprop` (counts and times
 * only, never frame contents; logcat alone rotates away within hours):
 *   persist.chaos.wifimon.last    the last finished session: start= end= (Unix seconds)
 *                                 frames= dropped= badfcs=. If the daemon died mid-capture:
 *                                 the last progress note plus ended=crash.
 *   persist.chaos.wifimon.active  while capturing: start= frames= at=, refreshed 10 s in, then every 30 s.
 *   Errors: ERR <busy|unsupported|version|internal|badarg|unavailable|ratelimit> <text>
 *
 * Taking the chip: the Wi-Fi framework is switched off (`cmd wifi set-wifi-enabled disabled`,
 * scan-always too); its previous state is saved in persist.chaos.wifimon.restore first, and
 * put back on STOP, client close, daemon restart (init restarts us) or the next boot.
 *
 * Monitor mode is tried two ways, first that delivers frames wins (all logged, tag
 * chaos_wifimon): bcmdhd's radiotap interface; nl80211 NEW_INTERFACE type MONITOR. wlan0
 * itself is never retyped (nl80211 SET_INTERFACE): on bcmdhd that left it down after restore.
 *
 * bcmdhd (Pixel 9, bcmdhd4390): bringing wlan0 up makes the driver create its radiotap
 * interface (ARPHRD 803). With the module parameter op_mode at DHD_FLAG_MONITOR_MODE when the
 * firmware loads it is radiotap0; the 4390's legacy preinit ignores op_mode, so in practice it
 * is wondertap0. Opening either one (dhd_monitor_open) sends WLC_SET_MONITOR 1 to the
 * firmware for that interface. wondertap0 additionally adds an ART bsscfg on its own
 * chanspec (default 0xe09b). So tuning goes to the capture interface itself: tuning wlan0
 * leaves the capture bsscfg where it was.
 *
 * The firmware sends every frame it hears up the monitor path, but in ART mode the driver
 * (dhd_linux_rx.c, the radiotap sanity check) drops every non-control frame whose A3 is not
 * the ART BSSID, unless dhd op_mode has DHD_FLAG_MONITOR_MODE. The DHD "op_mode" iovar sets
 * that field at run time without reloading anything, so once wondertap0 is open we OR the flag
 * in and the capture carries all BSSes, probe requests included. dhd_monitor_open branches on
 * the same flag (it would skip the ART setup), so it is cleared around every reopen and before
 * the interface goes down, and at start-up if a previous instance died with it set.
 * op_mode goes back to its previous value before Wi-Fi is handed back (teardown, and at
 * start-up after a crash), or station Wi-Fi would come up with monitor firmware.
 *
 * Radiotap out is rebuilt by us: Flags, Channel (from the driver's header when present, else
 * the tuned frequency) and dBm Antenna Signal (from the driver's header when present). FCS is
 * stripped; bad-FCS frames are dropped; data frames are cut to the 802.11 header.
 */
#define LOG_TAG "chaos_wifimon"

#include <arpa/inet.h>
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/genetlink.h>
#include <linux/if_packet.h>
#include <linux/netlink.h>
#include <linux/nl80211.h>
#include <linux/sockios.h>
#include <net/ethernet.h>
#include <net/if.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/timerfd.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <cutils/properties.h>
#include <cutils/sockets.h>
#include <log/log.h>

#define SOCK_NAME "chaos_wifi_monitor"
#define STA_IF "wlan0"
#define RESTORE_PROP "persist.chaos.wifimon.restore"
#define LAST_PROP "persist.chaos.wifimon.last"
#define ACTIVE_PROP "persist.chaos.wifimon.active"
#define ACTIVE_FIRST_S 10   /* first refresh: a session that gets no frames shows early */
#define ACTIVE_EVERY_S 30
#define OUTBUF_SZ (2 * 1024 * 1024)
#define ARPHRD_RADIOTAP 803

/* bcmdhd ioctls (wlioctl_defs.h) */
#define WLC_UP 2
#define WLC_DOWN 3
#define WLC_GET_PROMISC 9
#define WLC_SET_PROMISC 10
#define WLC_GET_MONITOR 107
#define WLC_SET_MONITOR 108
#define WLC_GET_VAR 262
#define WLC_SET_VAR 263
#define DHD_FLAG_MONITOR_MODE 4096 /* dhd.h: 1 << 12 */
#define WL_CHANSPEC_BW_20 0x1000
#define WL_CHANSPEC_BAND_2G 0x0000
#define WL_CHANSPEC_BAND_6G 0x8000
#define WL_CHANSPEC_BAND_5G 0xC000

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static const int DEFAULT_CHANNELS[] = {
    2412, 2417, 2422, 2427, 2432, 2437, 2442, 2447, 2452, 2457, 2462, 2467, 2472,
    5180, 5200, 5220, 5240, 5260, 5280, 5300, 5320, 5500, 5520, 5540, 5560, 5580,
    5600, 5620, 5640, 5660, 5680, 5700, 5720, 5745, 5765, 5785, 5805, 5825, 5845, 5865,
};
#define MAX_CH 64

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* ------------------------------------------------------------------ net helpers */

static int ctl_sock = -1;

static int if_flags(const char *ifn, int set_up, int *out_up) {
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strlcpy(ifr.ifr_name, ifn, IFNAMSIZ);
    if (ioctl(ctl_sock, SIOCGIFFLAGS, &ifr) < 0) return -errno;
    if (out_up) *out_up = !!(ifr.ifr_flags & IFF_UP);
    if (set_up < 0) return 0;
    if (set_up) ifr.ifr_flags |= IFF_UP; else ifr.ifr_flags &= ~IFF_UP;
    if (ioctl(ctl_sock, SIOCSIFFLAGS, &ifr) < 0) return -errno;
    return 0;
}

static int if_promisc(const char *ifn, int on) {
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strlcpy(ifr.ifr_name, ifn, IFNAMSIZ);
    if (ioctl(ctl_sock, SIOCGIFFLAGS, &ifr) < 0) return -errno;
    if (on) ifr.ifr_flags |= IFF_PROMISC; else ifr.ifr_flags &= ~IFF_PROMISC;
    if (ioctl(ctl_sock, SIOCSIFFLAGS, &ifr) < 0) return -errno;
    return 0;
}

static int if_index(const char *ifn) { return (int)if_nametoindex(ifn); }

static int if_hwaddr(const char *ifn, uint8_t mac[6], int *arphrd) {
    struct ifreq ifr;
    memset(&ifr, 0, sizeof(ifr));
    strlcpy(ifr.ifr_name, ifn, IFNAMSIZ);
    if (ioctl(ctl_sock, SIOCGIFHWADDR, &ifr) < 0) return -errno;
    if (mac) memcpy(mac, ifr.ifr_hwaddr.sa_data, 6);
    if (arphrd) *arphrd = ifr.ifr_hwaddr.sa_family;
    return 0;
}

/* bcmdhd "wl" ioctl through SIOCDEVPRIVATE (dhd_linux.c dhd_ioctl_entry) */
typedef struct {
    uint32_t cmd;
    void *buf;
    uint32_t len;
    uint8_t set;
    uint32_t used;
    uint32_t needed;
} wl_ioctl_t;

static int wl_ioctl(const char *ifn, uint32_t cmd, void *buf, uint32_t len, int set) {
    struct {
        wl_ioctl_t ioc;
        uint32_t driver; /* != DHD_IOCTL_MAGIC: goes to the firmware */
    } req;
    struct ifreq ifr;
    memset(&req, 0, sizeof(req));
    memset(&ifr, 0, sizeof(ifr));
    req.ioc.cmd = cmd;
    req.ioc.buf = buf;
    req.ioc.len = len;
    req.ioc.set = (uint8_t)set;
    strlcpy(ifr.ifr_name, ifn, IFNAMSIZ);
    ifr.ifr_data = (void *)&req;
    if (ioctl(ctl_sock, SIOCDEVPRIVATE, &ifr) < 0) return -errno;
    return 0;
}

/* DHD (host driver) iovar: the same ioctl with DHD_IOCTL_MAGIC, handled by dhd_common.c. */
#define DHD_IOCTL_MAGIC 0x00444944
#define DHD_GET_VAR 2
#define DHD_SET_VAR 3
static int dhd_iovar(const char *ifn, const char *name, int32_t *val, int set) {
    char buf[64];
    size_t n = strlen(name) + 1;
    if (n + sizeof(*val) > sizeof(buf)) return -EINVAL;
    memset(buf, 0, sizeof(buf));
    memcpy(buf, name, n);
    if (set) memcpy(buf + n, val, sizeof(*val));
    struct {
        wl_ioctl_t ioc;
        uint32_t driver;
    } req;
    struct ifreq ifr;
    memset(&req, 0, sizeof(req));
    memset(&ifr, 0, sizeof(ifr));
    req.ioc.cmd = set ? DHD_SET_VAR : DHD_GET_VAR;
    req.ioc.buf = buf;
    req.ioc.len = set ? (uint32_t)(n + sizeof(*val)) : sizeof(buf);
    req.ioc.set = (uint8_t)set;
    req.driver = DHD_IOCTL_MAGIC;
    strlcpy(ifr.ifr_name, ifn, IFNAMSIZ);
    ifr.ifr_data = (void *)&req;
    if (ioctl(ctl_sock, SIOCDEVPRIVATE, &ifr) < 0) return -errno;
    if (!set) memcpy(val, buf, sizeof(*val));
    return 0;
}

/* Runtime dhd op_mode monitor flag (see the header comment). Returns 0 or -errno. */
static int dhd_monitor_flag(bool on) {
    int32_t v = 0;
    int r = dhd_iovar(STA_IF, "op_mode", &v, 0);
    if (r < 0) return r;
    int32_t want = on ? (v | DHD_FLAG_MONITOR_MODE) : (v & ~DHD_FLAG_MONITOR_MODE);
    if (want == v) return 0;
    if (want <= 0) return -EINVAL; /* the iovar refuses 0; never leave monitor-only */
    return dhd_iovar(STA_IF, "op_mode", &want, 1);
}

static int wl_setint(const char *ifn, uint32_t cmd, int32_t v) {
    return wl_ioctl(ifn, cmd, &v, sizeof(v), 1);
}

/* bcmdhd Android private command (wl_android_priv_cmd), e.g. "ART_SET_CHAN 6 2g 20". */
static int android_priv_cmd(const char *ifn, const char *cmd) {
    char buf[128];
    struct { char *buf; int used_len; int total_len; } pc;
    struct ifreq ifr;
    memset(buf, 0, sizeof(buf));
    strlcpy(buf, cmd, sizeof(buf));
    pc.buf = buf;
    pc.used_len = (int)strlen(buf) + 1;
    pc.total_len = (int)sizeof(buf);
    memset(&ifr, 0, sizeof(ifr));
    strlcpy(ifr.ifr_name, ifn, IFNAMSIZ);
    ifr.ifr_data = (void *)&pc;
    if (ioctl(ctl_sock, SIOCDEVPRIVATE + 1, &ifr) < 0) return -errno;
    return 0;
}

static int wl_iovar_setint(const char *ifn, const char *name, uint32_t v) {
    uint8_t buf[64];
    size_t n = strlen(name) + 1;
    if (n + 4 > sizeof(buf)) return -EINVAL;
    memcpy(buf, name, n);
    memcpy(buf + n, &v, 4);
    return wl_ioctl(ifn, WLC_SET_VAR, buf, (uint32_t)(n + 4), 1);
}

/* GET_VAR: buf holds the name on the way in and the value on the way out. */
static int wl_iovar_getbuf(const char *ifn, const char *name, char *buf, uint32_t len) {
    size_t n = strlen(name) + 1;
    if (n > len) return -EINVAL;
    memset(buf, 0, len);
    memcpy(buf, name, n);
    return wl_ioctl(ifn, WLC_GET_VAR, buf, len, 0);
}

/* bcmdhd module parameter op_mode (labelled chaos_wifimon_dhd_opmode in genfs_contexts). */
static const char *const OPMODE_PATHS[] = {
    "/sys/module/bcmdhd4390/parameters/op_mode",
};
static const char *opmode_path;

static int opmode_read(void) {
    if (!opmode_path) return -ENOENT;
    int fd = open(opmode_path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -errno;
    char b[32];
    ssize_t n = read(fd, b, sizeof(b) - 1);
    int e = errno;
    close(fd);
    if (n <= 0) return n < 0 ? -e : -EIO;
    b[n] = 0;
    return atoi(b);
}

static int opmode_write(int v) {
    if (!opmode_path) return -ENOENT;
    int fd = open(opmode_path, O_WRONLY | O_CLOEXEC);
    if (fd < 0) return -errno;
    char b[32];
    int n = snprintf(b, sizeof(b), "%d\n", v);
    ssize_t w = write(fd, b, (size_t)n);
    int e = errno;
    close(fd);
    return w == n ? 0 : (w < 0 ? -e : -EIO);
}

static void opmode_init(void) {
    for (size_t i = 0; i < sizeof(OPMODE_PATHS) / sizeof(OPMODE_PATHS[0]); i++)
        if (access(OPMODE_PATHS[i], F_OK) == 0) { opmode_path = OPMODE_PATHS[i]; break; }
    LOGI("bcmdhd op_mode: %s = %d", opmode_path ? opmode_path : "(none)", opmode_read());
}

static int freq_to_chan(int f, int *band) {
    if (f == 2484) { *band = 2; return 14; }
    if (f >= 2412 && f <= 2472) { *band = 2; return (f - 2407) / 5; }
    if (f >= 5955 && f <= 7115) { *band = 6; return (f - 5950) / 5; }
    if (f >= 5000 && f <= 5925) { *band = 5; return (f - 5000) / 5; }
    return -1;
}

/* ------------------------------------------------------------------ minimal nl80211 */

static int nl_fd = -1, nl_family = -1, nl_mlme_grp = -1;
static uint32_t nl_seq = 1;

struct nlbuf { uint8_t b[4096]; size_t len; };

static void nl_begin(struct nlbuf *m, int cmd, int flags) {
    memset(m, 0, sizeof(*m));
    struct nlmsghdr *h = (struct nlmsghdr *)m->b;
    h->nlmsg_type = (uint16_t)nl_family;
    h->nlmsg_flags = (uint16_t)(NLM_F_REQUEST | NLM_F_ACK | flags);
    h->nlmsg_seq = nl_seq++;
    struct genlmsghdr *g = (struct genlmsghdr *)NLMSG_DATA(h);
    g->cmd = (uint8_t)cmd;
    g->version = 0;
    m->len = NLMSG_LENGTH(GENL_HDRLEN);
}

static void nl_put(struct nlbuf *m, uint16_t type, const void *d, size_t n) {
    struct nlattr *a = (struct nlattr *)(m->b + NLMSG_ALIGN(m->len));
    if (NLMSG_ALIGN(m->len) + NLA_HDRLEN + NLA_ALIGN(n) > sizeof(m->b)) return;
    a->nla_type = type;
    a->nla_len = (uint16_t)(NLA_HDRLEN + n);
    if (n) memcpy((uint8_t *)a + NLA_HDRLEN, d, n);
    m->len = NLMSG_ALIGN(m->len) + NLA_ALIGN(a->nla_len);
}
static void nl_put_u32(struct nlbuf *m, uint16_t t, uint32_t v) { nl_put(m, t, &v, 4); }
static void nl_put_str(struct nlbuf *m, uint16_t t, const char *s) { nl_put(m, t, s, strlen(s) + 1); }

typedef void (*nl_cb)(struct nlmsghdr *h, void *arg);

/* Send m, read until ACK/error; each non-ack reply goes to cb. Returns 0 or -errno. */
static int nl_xact(struct nlbuf *m, nl_cb cb, void *arg) {
    struct nlmsghdr *h = (struct nlmsghdr *)m->b;
    h->nlmsg_len = (uint32_t)m->len;
    uint32_t seq = h->nlmsg_seq;
    if (send(nl_fd, m->b, m->len, 0) < 0) return -errno;
    uint8_t rb[16384];
    for (;;) {
        struct pollfd p = {nl_fd, POLLIN, 0};
        if (poll(&p, 1, 2000) <= 0) return -ETIMEDOUT;
        ssize_t n = recv(nl_fd, rb, sizeof(rb), 0);
        if (n < 0) return -errno;
        for (struct nlmsghdr *r = (struct nlmsghdr *)rb; NLMSG_OK(r, (size_t)n); r = NLMSG_NEXT(r, n)) {
            if (r->nlmsg_seq != seq) continue; /* multicast events are read elsewhere */
            if (r->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = (struct nlmsgerr *)NLMSG_DATA(r);
                return e->error;
            }
            if (r->nlmsg_type == NLMSG_DONE) return 0;
            if (cb) cb(r, arg);
        }
    }
}

static struct nlattr *nla_find(void *start, size_t len, uint16_t type) {
    for (struct nlattr *a = start; len >= NLA_HDRLEN && a->nla_len >= NLA_HDRLEN && a->nla_len <= len;
         len -= NLA_ALIGN(a->nla_len), a = (struct nlattr *)((uint8_t *)a + NLA_ALIGN(a->nla_len))) {
        if ((a->nla_type & NLA_TYPE_MASK) == type) return a;
    }
    return NULL;
}
#define NLA_DATA(a) ((void *)((uint8_t *)(a) + NLA_HDRLEN))
#define NLA_PLEN(a) ((size_t)((a)->nla_len - NLA_HDRLEN))

static void family_cb(struct nlmsghdr *h, void *arg) {
    (void)arg;
    uint8_t *p = (uint8_t *)NLMSG_DATA(h) + GENL_HDRLEN;
    size_t len = h->nlmsg_len - NLMSG_LENGTH(GENL_HDRLEN);
    struct nlattr *id = nla_find(p, len, CTRL_ATTR_FAMILY_ID);
    if (id) nl_family = *(uint16_t *)NLA_DATA(id);
    struct nlattr *grps = nla_find(p, len, CTRL_ATTR_MCAST_GROUPS);
    if (!grps) return;
    size_t gl = NLA_PLEN(grps);
    for (struct nlattr *g = NLA_DATA(grps); gl >= NLA_HDRLEN && g->nla_len >= NLA_HDRLEN && g->nla_len <= gl;
         gl -= NLA_ALIGN(g->nla_len), g = (struct nlattr *)((uint8_t *)g + NLA_ALIGN(g->nla_len))) {
        struct nlattr *nm = nla_find(NLA_DATA(g), NLA_PLEN(g), CTRL_ATTR_MCAST_GRP_NAME);
        struct nlattr *gid = nla_find(NLA_DATA(g), NLA_PLEN(g), CTRL_ATTR_MCAST_GRP_ID);
        if (nm && gid && !strcmp((char *)NLA_DATA(nm), "mlme")) nl_mlme_grp = (int)*(uint32_t *)NLA_DATA(gid);
    }
}

static int nl_open(void) {
    if (nl_fd >= 0) return 0;
    nl_fd = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_GENERIC);
    if (nl_fd < 0) return -errno;
    struct sockaddr_nl sa = {.nl_family = AF_NETLINK};
    if (bind(nl_fd, (struct sockaddr *)&sa, sizeof(sa)) < 0) { int e = -errno; close(nl_fd); nl_fd = -1; return e; }
    struct nlbuf m;
    int saved = nl_family;
    nl_family = GENL_ID_CTRL;
    nl_begin(&m, CTRL_CMD_GETFAMILY, 0);
    nl_put_str(&m, CTRL_ATTR_FAMILY_NAME, "nl80211");
    nl_family = saved;
    /* nl_begin used GENL_ID_CTRL as type; the reply sets nl_family */
    int r = nl_xact(&m, family_cb, NULL);
    if (r < 0 || nl_family < 0) { LOGE("nl80211 family lookup failed: %d", r); close(nl_fd); nl_fd = -1; return r < 0 ? r : -ENOENT; }
    LOGI("nl80211 family %d, mlme group %d", nl_family, nl_mlme_grp);
    return 0;
}

static void wiphy_cb(struct nlmsghdr *h, void *arg) {
    uint8_t *p = (uint8_t *)NLMSG_DATA(h) + GENL_HDRLEN;
    size_t len = h->nlmsg_len - NLMSG_LENGTH(GENL_HDRLEN);
    struct nlattr *w = nla_find(p, len, NL80211_ATTR_WIPHY);
    if (w) *(int *)arg = (int)*(uint32_t *)NLA_DATA(w);
}

static int nl_wiphy_of(int ifidx) {
    struct nlbuf m;
    int wiphy = -1;
    nl_begin(&m, NL80211_CMD_GET_INTERFACE, 0);
    nl_put_u32(&m, NL80211_ATTR_IFINDEX, (uint32_t)ifidx);
    int r = nl_xact(&m, wiphy_cb, &wiphy);
    return r < 0 ? r : wiphy;
}

static int nl_set_freq(int ifidx, int freq) {
    struct nlbuf m;
    nl_begin(&m, NL80211_CMD_SET_WIPHY, 0);
    nl_put_u32(&m, NL80211_ATTR_IFINDEX, (uint32_t)ifidx);
    nl_put_u32(&m, NL80211_ATTR_WIPHY_FREQ, (uint32_t)freq);
    nl_put_u32(&m, NL80211_ATTR_CHANNEL_WIDTH, NL80211_CHAN_WIDTH_20_NOHT);
    return nl_xact(&m, NULL, NULL);
}

/* ------------------------------------------------------------------ framework control */

static int run_cmd(char *const argv[], char *out, size_t outsz) {
    int p[2];
    if (pipe(p) < 0) return -errno;
    pid_t pid = fork();
    if (pid < 0) { close(p[0]); close(p[1]); return -errno; }
    if (pid == 0) {
        dup2(p[1], 1); dup2(p[1], 2);
        close(p[0]); close(p[1]);
        execv(argv[0], argv);
        _exit(127);
    }
    close(p[1]);
    size_t n = 0;
    ssize_t r;
    while (out && n + 1 < outsz && (r = read(p[0], out + n, outsz - 1 - n)) > 0) n += (size_t)r;
    if (out) out[n] = 0;
    close(p[0]);
    int st = 0;
    waitpid(pid, &st, 0);
    return WIFEXITED(st) ? WEXITSTATUS(st) : -1;
}

static int wifi_cmd(const char *a, const char *b) {
    char out[512];
    char *argv[] = {(char *)"/system/bin/cmd", (char *)"wifi", (char *)a, (char *)b, NULL};
    int r = run_cmd(argv, out, sizeof(out));
    if (r != 0) LOGW("cmd wifi %s %s -> %d: %s", a, b ? b : "", r, out);
    return r;
}

/* Saves the framework state and turns Wi-Fi and scan-always off. */
static int framework_release(void) {
    char out[4096];
    char *argv[] = {(char *)"/system/bin/cmd", (char *)"wifi", (char *)"status", NULL};
    int r = run_cmd(argv, out, sizeof(out));
    if (r != 0) { LOGE("cmd wifi status failed (%d): %.200s", r, out); return -EPERM; }
    int wifi_on = strstr(out, "Wifi is enabled") != NULL;
    int scan_on = strstr(out, "Wifi scanning is always available") != NULL;
    char v[PROPERTY_VALUE_MAX];
    property_get(RESTORE_PROP, v, "");
    if (!v[0]) { /* never overwrite a pending restore with our own "off" state */
        snprintf(v, sizeof(v), "w%ds%d", wifi_on, scan_on);
        property_set(RESTORE_PROP, v);
    }
    LOGI("framework state saved (%s); turning Wi-Fi and scan-always off", v);
    if (scan_on) wifi_cmd("set-scan-always-available", "disabled");
    if (wifi_on) wifi_cmd("set-wifi-enabled", "disabled");
    /* wait for the framework to let go of wlan0 */
    int64_t until = now_ms() + 10000, down_since = -1;
    while (now_ms() < until) {
        int up = 1;
        if (if_flags(STA_IF, -1, &up) == 0 && !up) {
            if (down_since < 0) down_since = now_ms();
            if (now_ms() - down_since >= 1000) return 0;
        } else {
            down_since = -1;
        }
        usleep(100000);
    }
    LOGW("wlan0 still up 10 s after turning Wi-Fi off; continuing");
    return 0;
}

/* The Wi-Fi service answers shell commands. At boot this daemon starts long before it does. */
static bool framework_ready(void) {
    char out[256];
    char *argv[] = {(char *)"/system/bin/cmd", (char *)"wifi", (char *)"status", NULL};
    return run_cmd(argv, out, sizeof(out)) == 0;
}

static bool wait_sta_up(int ms) {
    for (int64_t until = now_ms() + ms; now_ms() < until; usleep(100000)) {
        int up = 0;
        if (if_flags(STA_IF, -1, &up) == 0 && up) return true;
    }
    return false;
}

/* Puts the saved state back. The saved state is only forgotten once the framework has taken
 * it: a failed command leaves it for the next try (main, or the next daemon start). */
static bool framework_restore_ex(bool force_wifi_on) {
    char v[PROPERTY_VALUE_MAX];
    property_get(RESTORE_PROP, v, "");
    if (!v[0] && !force_wifi_on) return true;
    int w = 0, s = 0;
    if (!v[0]) strlcpy(v, "w1s0", sizeof(v));
    if (sscanf(v, "w%ds%d", &w, &s) != 2) {
        LOGW("unreadable saved state \"%s\"; dropped", v);
        property_set(RESTORE_PROP, "");
        return true;
    }
    /* The user switched Wi-Fi on while we held the chip: that wins over the saved state. */
    if (force_wifi_on) {
        /* Its bring-up ran into our monitor bsscfg and failed: restart it now rather than
         * waiting out the 15 s check below. */
        w = 1;
        snprintf(v, sizeof(v), "w1s%d", s);
        property_set(RESTORE_PROP, v); /* survives a daemon death half way */
        wifi_cmd("set-wifi-enabled", "disabled");
        sleep(2);
    }
    LOGI("restoring framework state %s", v);
    bool ok = true;
    if (s && wifi_cmd("set-scan-always-available", "enabled") != 0) ok = false;
    if (w && wifi_cmd("set-wifi-enabled", "enabled") != 0) ok = false;
    if (!ok) { LOGW("framework did not take the saved state %s; keeping it", v); return false; }
    /* The framework thinks Wi-Fi is on once the HAL answers, even when wlan0 never came back
     * up; scans then fail until someone toggles Wi-Fi. Check, and toggle once. Only when Wi-Fi
     * itself was on: with just scan-always, wlan0 may rightly stay down (location off, airplane
     * mode), and the toggle would switch on Wi-Fi that the user had off. */
    if (w) {
        if (!wait_sta_up(15000)) {
            LOGW("%s still down 15 s after restoring Wi-Fi; toggling Wi-Fi", STA_IF);
            wifi_cmd("set-wifi-enabled", "disabled");
            sleep(3);
            wifi_cmd("set-wifi-enabled", "enabled");
            if (!wait_sta_up(15000)) LOGW("%s still down; giving up", STA_IF);
        }
        int up = 0;
        if (if_flags(STA_IF, -1, &up) == 0 && up) LOGI("Wi-Fi back: %s up", STA_IF);
    }
    property_set(RESTORE_PROP, "");
    return true;
}

/* At start-up: a capture was cut short by a crash or a reboot. Waits for the Wi-Fi service
 * (minutes on the first boot after an update) before giving the state back. */
static void framework_restore_at_start(void) {
    char v[PROPERTY_VALUE_MAX];
    property_get(RESTORE_PROP, v, "");
    if (!v[0]) return;
    for (int i = 0; i < 300; i++) {
        if (framework_ready() && framework_restore_ex(false)) return;
        sleep(2);
    }
    LOGE("Wi-Fi service not reachable for 10 min; saved state %s kept for the next start", v);
}

/* ------------------------------------------------------------------ monitor control */

enum method { M_NONE, M_WL, M_NL_NEW, M_NL_SET };
static const char *method_name[] = {"none", "wl-monitor", "nl80211-new-interface", "nl80211-set-interface"};

static struct {
    enum method method;
    char ifn[IFNAMSIZ];
    int ifidx;
    int pkt;
    int cur_freq;
    int opmode_saved; /* op_mode to put back, -1 when we have not changed it */
    bool all_bss;     /* we set DHD_FLAG_MONITOR_MODE in the runtime dhd op_mode */
    bool want_all_bss; /* the session wants it set; all_bss is only the current state */
    bool no_chan;     /* the driver's frame headers do not say the channel */
} mon = {M_NONE, "", 0, -1, 0, -1, false, false, false};

static int find_radiotap_if(char *out) {
    DIR *d = opendir("/sys/class/net");
    if (!d) return -errno;
    struct dirent *e;
    int found = -ENOENT;
    while ((e = readdir(d))) {
        /* bcmdhd's monitor interface: radiotap* in monitor op mode, else wondertap* */
        int rt = !strncmp(e->d_name, "radiotap", 8);
        if (!rt && strncmp(e->d_name, "wondertap", 9) != 0) continue;
        int hrd = 0;
        if (if_hwaddr(e->d_name, NULL, &hrd) == 0 && hrd == ARPHRD_RADIOTAP) {
            if (found == 0 && !rt) continue; /* keep a radiotap* already found */
            strlcpy(out, e->d_name, IFNAMSIZ);
            found = 0;
            if (rt) break;
        }
    }
    closedir(d);
    return found;
}

static bool is_art_if(void) { return !strncmp(mon.ifn, "wondertap", 9); }

/* With the ART interface open: lift the driver's A3 == ART BSSID filter. */
static void art_all_bss(bool on) {
    if (on == mon.all_bss) return;
    int r = dhd_monitor_flag(on);
    if (r < 0) {
        LOGW("dhd op_mode monitor flag %s: %s%s", on ? "on" : "off", strerror(-r),
             on ? " (capture limited to the ART BSSID)" : "");
        if (on) return;
    }
    mon.all_bss = on;
    static int logged;
    if (logged < 4) { LOGI("dhd op_mode monitor flag %s", on ? "on: all BSSes" : "off"); logged++; }
}

/* Sets the channel bcmdhd's ART interface opens on (dhd->monitor_chspec). The firmware
 * refuses a chanspec change on the open ART bsscfg, so the caller reopens it. */
static int art_set_chan(int freq, int bw) {
    int band, ch = freq_to_chan(freq, &band);
    if (ch < 0 || band == 6) return -EINVAL;
    char cmd[48];
    snprintf(cmd, sizeof(cmd), "ART_SET_CHAN %d %s %d", ch, band == 2 ? "2g" : "5g", bw);
    int r = android_priv_cmd(STA_IF, cmd);
    if (r < 0) LOGW("%s: %s", cmd, strerror(-r));
    return r;
}

/* The packet socket survives the interface going down but carries ENETDOWN afterwards. */
static void clear_sock_error(void) {
    int e = 0;
    socklen_t l = sizeof(e);
    if (mon.pkt >= 0) getsockopt(mon.pkt, SOL_SOCKET, SO_ERROR, &e, &l);
}

static int art_tune(int freq) {
    int64_t t0 = now_ms();
    int r = art_set_chan(freq, 20);
    if (r < 0) return r;
    /* Restore from want_all_bss, not from the flag's state on entry: a channel the radio
     * refuses leaves the flag off here, and the next tune would then keep it off for the
     * rest of the session (komodo drive, 2026-12-15: ~41 frames in the first seconds, then
     * nothing but the ART BSSID for 5 min). */
    bool all = mon.want_all_bss;
    int64_t t1 = now_ms();
    art_all_bss(false);                  /* dhd_monitor_open must take the ART path */
    int64_t t2 = now_ms();
    if_flags(mon.ifn, 0, NULL);          /* dhd_monitor_stop: ART bsscfg removed */
    int64_t t3 = now_ms();
    r = if_flags(mon.ifn, 1, NULL);      /* dhd_monitor_open: re-added on the new chanspec */
    int64_t t4 = now_ms();
    if (all && r == 0) art_all_bss(true);
    clear_sock_error();
    static int logged;                   /* where a hop's ~120 ms goes */
    if (r == 0 && logged < 6) {
        LOGI("hop cost: set-chan %lld, flag off %lld, down %lld, up %lld, flag on %lld ms",
             (long long)(t1 - t0), (long long)(t2 - t1), (long long)(t3 - t2), (long long)(t4 - t3),
             (long long)(now_ms() - t4));
        logged++;
    }
    return r;
}

/* Frames still queued were heard on the channel we are leaving. Where the driver's header has
 * no channel they would be labelled with the new one, so they go; labelled ones are kept. */
static void drop_queued_frames(void) {
    uint8_t b;
    if (mon.pkt < 0 || !mon.no_chan) return;
    for (int k = 0; k < 4096 && recv(mon.pkt, &b, 1, MSG_DONTWAIT | MSG_TRUNC) > 0; k++) {}
}

static int tune(int freq) {
    int64_t t0 = now_ms();
    int r = -EINVAL;
    if (mon.method == M_WL && is_art_if()) {
        r = art_tune(freq);
    } else if (mon.method == M_WL) {
        int band, ch = freq_to_chan(freq, &band);
        if (ch < 0) return -EINVAL;
        uint32_t cs = WL_CHANSPEC_BW_20 | (uint32_t)ch |
                      (band == 2 ? WL_CHANSPEC_BAND_2G : band == 5 ? WL_CHANSPEC_BAND_5G : WL_CHANSPEC_BAND_6G);
        /* the capture interface's own bsscfg; wlan0's chanspec does not move it */
        r = wl_iovar_setint(mon.ifn, "chanspec", cs);
        if (r < 0) {
            LOGW("chanspec 0x%x on %s: %d; trying %s", cs, mon.ifn, r, STA_IF);
            r = wl_iovar_setint(STA_IF, "chanspec", cs);
        }
    } else if (mon.method == M_NL_NEW || mon.method == M_NL_SET) {
        r = nl_set_freq(mon.ifidx, freq);
    }
    static int logged;
    if (r == 0) {
        if (mon.cur_freq != freq) drop_queued_frames();
        mon.cur_freq = freq;
        if (logged < 5) { LOGI("tuned %d MHz in %lld ms", freq, (long long)(now_ms() - t0)); logged++; }
    } else {
        LOGW("tune %d MHz failed: %d", freq, r);
    }
    return r;
}

static void monitor_teardown(void) {
    if (mon.pkt >= 0) { close(mon.pkt); mon.pkt = -1; }
    switch (mon.method) {
    case M_WL:
        mon.want_all_bss = false;
        art_all_bss(false);
        if (mon.ifn[0]) if_flags(mon.ifn, 0, NULL);
        if (is_art_if()) art_set_chan(5745, 80); /* the driver default, 0xe09b, for Quick Share */
        wl_setint(STA_IF, WLC_SET_MONITOR, 0);
        if_promisc(STA_IF, 0); /* mpc and firmware promisc reset with the chip below */
        break;
    case M_NL_NEW: {
        if_flags(mon.ifn, 0, NULL);
        struct nlbuf m;
        nl_begin(&m, NL80211_CMD_DEL_INTERFACE, 0);
        nl_put_u32(&m, NL80211_ATTR_IFINDEX, (uint32_t)mon.ifidx);
        nl_xact(&m, NULL, NULL);
        break;
    }
    case M_NL_SET: {
        if_flags(STA_IF, 0, NULL);
        struct nlbuf m;
        nl_begin(&m, NL80211_CMD_SET_INTERFACE, 0);
        nl_put_u32(&m, NL80211_ATTR_IFINDEX, (uint32_t)if_index(STA_IF));
        nl_put_u32(&m, NL80211_ATTR_IFTYPE, NL80211_IFTYPE_STATION);
        nl_xact(&m, NULL, NULL);
        break;
    }
    default:
        break;
    }
    if_flags(STA_IF, 0, NULL);
    if (mon.opmode_saved >= 0) {
        /* wlan0 is down (chip off): the next up loads station firmware again */
        int r = opmode_write(mon.opmode_saved);
        if (r < 0) LOGE("op_mode restore to %d failed: %s", mon.opmode_saved, strerror(-r));
        else LOGI("op_mode restored to %d", mon.opmode_saved);
        mon.opmode_saved = -1;
    }
    if (mon.method != M_NONE) LOGI("monitor mode off (%s)", method_name[mon.method]);
    mon.method = M_NONE;
    mon.ifn[0] = 0;
    mon.cur_freq = 0;
}

static int open_capture(void) {
    int hrd = 0;
    if (if_hwaddr(mon.ifn, NULL, &hrd) < 0) return -ENODEV;
    if (hrd != ARPHRD_RADIOTAP) LOGW("%s link type %d (want %d radiotap)", mon.ifn, hrd, ARPHRD_RADIOTAP);
    int r = if_flags(mon.ifn, 1, NULL);
    if (r < 0) { LOGE("up %s: %d", mon.ifn, r); return r; }
    mon.ifidx = if_index(mon.ifn);
    int s = socket(AF_PACKET, SOCK_RAW | SOCK_NONBLOCK | SOCK_CLOEXEC, htons(ETH_P_ALL));
    if (s < 0) return -errno;
    struct sockaddr_ll sll = {.sll_family = AF_PACKET, .sll_protocol = htons(ETH_P_ALL), .sll_ifindex = mon.ifidx};
    if (bind(s, (struct sockaddr *)&sll, sizeof(sll)) < 0) { r = -errno; close(s); return r; }
    int rcv = 4 * 1024 * 1024;
    setsockopt(s, SOL_SOCKET, SO_RCVBUF, &rcv, sizeof(rcv));
    mon.pkt = s;
    return hrd == ARPHRD_RADIOTAP ? 0 : -EPROTO;
}

/* Waits up to ms for one frame on mon.pkt (left in the socket). */
static bool frames_flowing(int ms) {
    int64_t until = now_ms() + ms;
    for (int left = ms; left > 0; left = (int)(until - now_ms())) {
        struct pollfd p = {mon.pkt, POLLIN, 0};
        if (poll(&p, 1, left) <= 0) return false;
        uint8_t b;
        if (recv(mon.pkt, &b, 1, MSG_PEEK | MSG_DONTWAIT) > 0) return true;
        clear_sock_error();
    }
    return false;
}

static void log_netifs(const char *why) {
    char list[512] = "";
    DIR *d = opendir("/sys/class/net");
    if (!d) return;
    struct dirent *e;
    while ((e = readdir(d))) {
        if (e->d_name[0] == '.' || !strncmp(e->d_name, "rmnet", 5)) continue;
        int hrd = -1;
        if_hwaddr(e->d_name, NULL, &hrd);
        char one[48];
        snprintf(one, sizeof(one), " %s/%d", e->d_name, hrd);
        strlcat(list, one, sizeof(list));
    }
    closedir(d);
    LOGW("%s; interfaces (name/arphrd):%s", why, list);
}

/*
 * With Wi-Fi off, wlan0 has no association and no scan, so the firmware's minimum power
 * consumption mode (mpc) powers the radio down, and the ART capture bsscfg hears nothing.
 * The firmware also needs promiscuous mode to pass frames not addressed to it. bcmdhd
 * syncs WLC_SET_PROMISC from IFF_PROMISC on its station netdevs (ndo_set_rx_mode; the
 * monitor netdev has no such hook), so set the flag on wlan0 too, or the next rx-mode
 * update clears promisc again. Both reset when wlan0 goes down and the chip powers off.
 */
static void radio_prepare(void) {
    int r = wl_iovar_setint(STA_IF, "mpc", 0);
    if (r < 0) LOGW("wl: mpc 0: %s", strerror(-r));
    if ((r = if_promisc(STA_IF, 1)) < 0) LOGW("wl: %s promisc flag: %s", STA_IF, strerror(-r));
    if ((r = wl_setint(STA_IF, WLC_SET_PROMISC, 1)) < 0) LOGW("wl: WLC_SET_PROMISC: %s", strerror(-r));
    char buf[64];
    int32_t mpc = -1, pr = -1;
    if (wl_iovar_getbuf(STA_IF, "mpc", buf, sizeof(buf)) == 0) memcpy(&mpc, buf, sizeof(mpc));
    wl_ioctl(STA_IF, WLC_GET_PROMISC, &pr, sizeof(pr), 0);
    LOGI("wl: mpc %d promisc %d", mpc, pr);
}

static int try_wl(int freq) {
    mon.method = M_WL;
    int r, cur = opmode_path ? opmode_read() : -ENOENT;
    /* Chip off first, so bringing wlan0 up reloads the firmware (in monitor op mode if the
     * driver honours it) and recreates the radiotap interface. */
    if_flags(STA_IF, 0, NULL);
    usleep(300000);
    if (cur >= 0 && (r = opmode_write(DHD_FLAG_MONITOR_MODE)) == 0) {
        mon.opmode_saved = cur == DHD_FLAG_MONITOR_MODE ? 0 : cur;
        LOGI("wl: op_mode %d -> %d", cur, DHD_FLAG_MONITOR_MODE);
    } else {
        LOGW("wl: op_mode not set (%s); using the default radiotap interface",
             strerror(cur < 0 ? -cur : -r));
    }
    r = if_flags(STA_IF, 1, NULL); /* dhd_open: firmware load, dhd_add_monitor_if */
    if (r < 0) { LOGE("wl: up %s: %s", STA_IF, strerror(-r)); return r; }
    char cap[1024];
    if (wl_iovar_getbuf(STA_IF, "cap", cap, sizeof(cap)) == 0) {
        cap[sizeof(cap) - 1] = 0;
        LOGI("wl: firmware monitor capability %s", strstr(cap, "monitor") ? "present" : "ABSENT");
    }
    for (int i = 0; i < 50 && find_radiotap_if(mon.ifn) < 0; i++) usleep(100000);
    if (!mon.ifn[0]) { log_netifs("wl: no radiotap interface appeared"); return -ENODEV; }
    LOGI("wl: monitor interface %s", mon.ifn);
    /* up: dhd_monitor_open adds the capture bsscfg and sends WLC_SET_MONITOR 1 for it */
    bool art = is_art_if();
    if (art && art_set_chan(freq, 20) == 0) mon.cur_freq = freq;
    if ((r = open_capture()) < 0) return r;
    if (art) { mon.want_all_bss = true; art_all_bss(true); }
    int32_t m = -1, ms = -1;
    wl_ioctl(mon.ifn, WLC_GET_MONITOR, &m, sizeof(m), 0);
    wl_ioctl(STA_IF, WLC_GET_MONITOR, &ms, sizeof(ms), 0);
    LOGI("wl: WLC_GET_MONITOR %s=%d %s=%d", mon.ifn, m, STA_IF, ms);
    radio_prepare();
    if (!art && (r = tune(freq)) < 0) return r;
    char cs[64];
    if (wl_iovar_getbuf(mon.ifn, "chanspec", cs, sizeof(cs)) == 0) {
        uint32_t v;
        memcpy(&v, cs, sizeof(v));
        LOGI("wl: %s chanspec now 0x%x", mon.ifn, (unsigned)(v & 0xffff));
    }
    return 0;
}

static int try_nl_new(int freq) {
    mon.method = M_NL_NEW;
    int r = nl_open();
    if (r < 0) return r;
    int wiphy = nl_wiphy_of(if_index(STA_IF));
    if (wiphy < 0) { LOGW("nl: no wiphy for %s: %d", STA_IF, wiphy); return wiphy; }
    struct nlbuf m;
    nl_begin(&m, NL80211_CMD_NEW_INTERFACE, 0);
    nl_put_u32(&m, NL80211_ATTR_WIPHY, (uint32_t)wiphy);
    nl_put_str(&m, NL80211_ATTR_IFNAME, "chaosmon0");
    nl_put_u32(&m, NL80211_ATTR_IFTYPE, NL80211_IFTYPE_MONITOR);
    r = nl_xact(&m, NULL, NULL);
    LOGI("nl: NEW_INTERFACE monitor on phy%d -> %d", wiphy, r);
    if (r < 0) return r;
    strlcpy(mon.ifn, "chaosmon0", IFNAMSIZ);
    mon.ifidx = if_index(mon.ifn);
    if ((r = open_capture()) < 0) return r;
    return tune(freq);
}

static int monitor_enable(int freq) {
    /* Never retype wlan0 itself (nl80211 SET_INTERFACE): on bcmdhd that left wlan0 down and
     * every framework scan failing after Wi-Fi came back. */
    int (*tries[])(int) = {try_wl, try_nl_new};
    for (size_t i = 0; i < sizeof(tries) / sizeof(tries[0]); i++) {
        int r = tries[i](freq);
        if (r == 0) {
            /* A quiet channel is not a dead monitor: listen on the busiest channels too. */
            const int probe[] = {freq, 2437, 2462, 2412, 5180, 5745};
            for (size_t k = 0; k < sizeof(probe) / sizeof(probe[0]); k++) {
                if (k > 0 && probe[k] == freq) continue;
                if (k > 0 && tune(probe[k]) < 0) continue;
                if (frames_flowing(1500)) {
                    uint8_t h[16] = {0};
                    ssize_t n = recv(mon.pkt, h, sizeof(h), MSG_PEEK | MSG_DONTWAIT);
                    int seen = mon.cur_freq;
                    /* The probe may have moved off a quiet requested channel. Go back: a
                     * one-channel session never hops, so it would stay on the probe channel
                     * and label every frame with it (komodo, 2026-12-18: START channels=5180
                     * captured 2437 for the whole session). */
                    if (seen != freq && tune(freq) < 0) LOGW("could not return to %d MHz after the probe", freq);
                    if (seen != freq) LOGI("frames first seen on %d MHz; capturing on %d MHz", seen, mon.cur_freq);
                    LOGI("monitor mode on via %s, interface %s, %d MHz; first frame seen (%zd B peeked), header "
                         "%02x %02x %02x %02x %02x %02x %02x %02x",
                         method_name[mon.method], mon.ifn, mon.cur_freq, n,
                         h[0], h[1], h[2], h[3], h[4], h[5], h[6], h[7]);
                    return 0;
                }
            }
        }
        if (r == 0 && mon.method == M_WL && is_art_if() && mon.want_all_bss) {
            /* The ART tap is open with the driver filter lifted: that is a working monitor on
             * quiet air (no access point in range), not a missing feature. Keep it, so an
             * automatic start in a dead zone does not lock monitor mode out until reboot. */
            if (mon.cur_freq != freq) tune(freq);
            LOGW("monitor mode on via %s, interface %s, %d MHz; no frames yet (quiet air?)",
                 method_name[mon.method], mon.ifn, mon.cur_freq);
            return 0;
        }
        if (r == 0) {
            /* Did anything reach the interface at all? (counters since the socket opened) */
            struct tpacket_stats st = {0};
            socklen_t l = sizeof(st);
            if (mon.pkt >= 0 && getsockopt(mon.pkt, SOL_PACKET, PACKET_STATISTICS, &st, &l) == 0)
                LOGW("%s: no frames on any probe channel (socket saw %u, dropped %u)",
                     method_name[mon.method], st.tp_packets, st.tp_drops);
            else
                LOGW("%s: no frames on any probe channel", method_name[mon.method]);
        } else {
            LOGW("%s: %s", method_name[mon.method], strerror(-r));
        }
        monitor_teardown();
    }
    return -ENOTSUP;
}

/* ------------------------------------------------------------------ radiotap + 802.11 */

static const uint8_t rt_align[] = {8, 1, 1, 2, 2, 1, 1, 2, 2, 2, 1, 1, 1, 1, 2, 2, 1, 1, 4, 1, 4, 2, 8, 2, 2, 2, 1, 2};
static const uint8_t rt_size[] =  {8, 1, 1, 4, 2, 1, 1, 2, 2, 2, 1, 1, 1, 1, 2, 2, 1, 1, 8, 3, 8, 12, 12, 12, 12, 6, 1, 4};

struct rtinfo { bool has_flags, has_sig, has_chan; uint8_t flags; int8_t sig; uint16_t freq, chflags; };

static int rt_parse(const uint8_t *p, size_t n, struct rtinfo *ri) {
    memset(ri, 0, sizeof(*ri));
    if (n < 8 || p[0] != 0) return -1;
    uint16_t len = (uint16_t)(p[2] | p[3] << 8);
    if (len < 8 || len > n) return -1;
    uint32_t present;
    memcpy(&present, p + 4, 4);
    size_t off = 8;
    uint32_t w = present;
    while (w & 0x80000000u) { /* skip extended present words */
        if (off + 4 > len) return -1;
        memcpy(&w, p + off, 4);
        off += 4;
    }
    for (int bit = 0; bit < (int)sizeof(rt_size) && bit < 29; bit++) {
        if (!(present & (1u << bit))) continue;
        size_t a = rt_align[bit];
        off = (off + a - 1) & ~(a - 1);
        if (off + rt_size[bit] > len) break;
        if (bit == 1) { ri->has_flags = true; ri->flags = p[off]; }
        if (bit == 3) { ri->has_chan = true; ri->freq = (uint16_t)(p[off] | p[off + 1] << 8); ri->chflags = (uint16_t)(p[off + 2] | p[off + 3] << 8); }
        if (bit == 5) { ri->has_sig = true; ri->sig = (int8_t)p[off]; }
        off += rt_size[bit];
    }
    return len;
}

static size_t dot11_hdrlen(const uint8_t *f, size_t n) {
    if (n < 2) return n;
    int type = (f[0] >> 2) & 3, sub = (f[0] >> 4) & 0xf;
    if (type != 2) return n; /* management/control/extension: keep whole (to snaplen) */
    size_t h = 24;
    if ((f[1] & 3) == 3) h += 6;
    if (sub & 0x8) { h += 2; if (f[1] & 0x80) h += 4; }
    return h < n ? h : n;
}

/* ------------------------------------------------------------------ client session */

static struct {
    int fd;
    char in[2400]; /* an ACTION line with the largest body: 2048 hex digits */
    size_t inlen;
    uint8_t *out;
    size_t out_head, out_len; /* ring buffer */
    bool streaming;
    int snaplen;
    int ch[MAX_CH];
    uint8_t bad[MAX_CH];      /* failed tunes per channel this session; 2 = skipped */
    int nch, chi, dwell;
    bool tune_failed;         /* the one channel of a fixed session is not tuned yet */
    int tfd;
    uint64_t frames, dropped, badfcs;
    int64_t last_action;
    time_t started, noted; /* wall clock: session start, last ACTIVE_PROP refresh */
} cl;

/* Session records for after-the-fact checks (see the header). Values stay under PROP_VALUE_MAX. */
static void note_active(void) {
    char v[PROPERTY_VALUE_MAX];
    cl.noted = time(NULL);
    snprintf(v, sizeof(v), "start=%lld frames=%llu at=%lld", (long long)cl.started,
             (unsigned long long)cl.frames, (long long)cl.noted);
    property_set(ACTIVE_PROP, v);
}

static void note_finished(void) {
    char v[PROPERTY_VALUE_MAX];
    snprintf(v, sizeof(v), "start=%lld end=%lld frames=%llu dropped=%llu badfcs=%llu",
             (long long)cl.started, (long long)time(NULL), (unsigned long long)cl.frames,
             (unsigned long long)cl.dropped, (unsigned long long)cl.badfcs);
    property_set(LAST_PROP, v);
    property_set(ACTIVE_PROP, "");
}

/* At start-up: a session the previous instance never finished becomes the last session. */
static void note_recover(void) {
    char a[PROPERTY_VALUE_MAX], v[PROPERTY_VALUE_MAX];
    property_get(ACTIVE_PROP, a, "");
    if (!a[0]) return;
    snprintf(v, sizeof(v), "%.*s ended=crash", (int)(sizeof(v) - 13), a);
    property_set(LAST_PROP, v);
    property_set(ACTIVE_PROP, "");
    LOGW("previous instance died mid-capture (%s)", a);
}

static int out_space(void) { return (int)(OUTBUF_SZ - cl.out_len); }

static void out_put(const void *d, size_t n) {
    const uint8_t *s = d;
    size_t tail = (cl.out_head + cl.out_len) % OUTBUF_SZ;
    size_t first = n < OUTBUF_SZ - tail ? n : OUTBUF_SZ - tail;
    memcpy(cl.out + tail, s, first);
    memcpy(cl.out, s + first, n - first);
    cl.out_len += n;
}

static int out_flush(void) {
    while (cl.out_len) {
        size_t chunk = cl.out_len < OUTBUF_SZ - cl.out_head ? cl.out_len : OUTBUF_SZ - cl.out_head;
        ssize_t w = send(cl.fd, cl.out + cl.out_head, chunk, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (w < 0) return (errno == EAGAIN || errno == EWOULDBLOCK) ? 0 : -errno;
        cl.out_head = (cl.out_head + (size_t)w) % OUTBUF_SZ;
        cl.out_len -= (size_t)w;
    }
    return 0;
}

static void reply(const char *fmt, ...) {
    char b[256];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(b, sizeof(b) - 1, fmt, ap);
    va_end(ap);
    if (n < 0) return;
    if (n > (int)sizeof(b) - 2) n = (int)sizeof(b) - 2;
    b[n++] = '\n';
    if (out_space() >= n) out_put(b, (size_t)n);
    out_flush();
}

static const char *kv(const char *line, const char *key, char *val, size_t vsz) {
    size_t kl = strlen(key);
    for (const char *p = line; (p = strstr(p, key)); p += kl) {
        if ((p == line || p[-1] == ' ') && p[kl] == '=') {
            const char *v = p + kl + 1;
            size_t n = strcspn(v, " \r\n");
            if (n >= vsz) n = vsz - 1;
            memcpy(val, v, n);
            val[n] = 0;
            return val;
        }
    }
    return NULL;
}

static int parse_channels(const char *s, int *ch) {
    int n = 0;
    if (!s || !*s) {
        for (size_t i = 0; i < sizeof(DEFAULT_CHANNELS) / sizeof(int) && n < MAX_CH; i++) ch[n++] = DEFAULT_CHANNELS[i];
        return n;
    }
    char tmp[512];
    strlcpy(tmp, s, sizeof(tmp));
    char *save = NULL;
    for (char *t = strtok_r(tmp, ",", &save); t && n < MAX_CH; t = strtok_r(NULL, ",", &save)) {
        int f = atoi(t), band;
        if (freq_to_chan(f, &band) < 0 || band == 6) return -1; /* 6 GHz not offered (bands=2g,5g) */
        ch[n++] = f;
    }
    return n;
}

static void arm_timer(void) {
    struct itimerspec its;
    memset(&its, 0, sizeof(its));
    /* One channel never hops; the tick only retries a tune that failed (see serve_client). */
    int ms = cl.nch > 1 ? cl.dwell : 5000;
    its.it_value.tv_sec = ms / 1000;
    its.it_value.tv_nsec = (long)(ms % 1000) * 1000000L;
    its.it_interval = its.it_value;
    timerfd_settime(cl.tfd, 0, &its, NULL);
}

#define MAX_TUNE_FAILS 6 /* per tick */
static void reset_bad(void) { memset(cl.bad, 0, sizeof(cl.bad)); }

/* Next channel in the hop. A channel the radio refuses (regulatory: 12/13 in the US, DFS for
 * the ART tap) is dropped after its second failure, and the hop moves straight on rather than
 * idling out the dwell: on komodo ~20 of the app's 38 channels failed and wasted over half of
 * every cycle. If every channel fails, all are tried again. */
static void hop_next(void) {
    int fails = 0, usable = 0;
    for (int k = 0; k < cl.nch; k++) {
        cl.chi = (cl.chi + 1) % cl.nch;
        if (cl.bad[cl.chi] >= 2) continue;
        usable++;
        if (tune(cl.ch[cl.chi]) == 0) return;
        if (++cl.bad[cl.chi] >= 2) LOGW("dropping %d MHz from the hop: tune keeps failing", cl.ch[cl.chi]);
        if (++fails >= MAX_TUNE_FAILS) return; /* go on next tick; the client may want us */
    }
    /* Not one channel left: that is the interface, not the channels. Try them all again. */
    if (!usable) reset_bad();
}

static void stop_streaming_ex(bool wifi_on) {
    if (!cl.streaming) return;
    cl.streaming = false;
    LOGI("capture stopped: %llu frames, %llu dropped (slow client), %llu bad FCS",
         (unsigned long long)cl.frames, (unsigned long long)cl.dropped, (unsigned long long)cl.badfcs);
    note_finished();
    struct itimerspec z;
    memset(&z, 0, sizeof(z));
    timerfd_settime(cl.tfd, 0, &z, NULL);
    monitor_teardown();
    if (wifi_on) LOGI("client: user turned Wi-Fi on; handing the chip back");
    /* A busy framework may refuse once; do not leave the user without Wi-Fi until next time */
    for (int i = 0; i < 3 && !framework_restore_ex(wifi_on); i++) sleep(2);
}

static void handle_frame(void) {
    uint8_t b[8192];
    for (int k = 0; k < 64; k++) {
        ssize_t n = recv(mon.pkt, b, sizeof(b), MSG_DONTWAIT);
        if (n <= 0) return;
        struct rtinfo ri;
        int rl = rt_parse(b, (size_t)n, &ri);
        if (rl < 0) continue;
        if (ri.has_flags && (ri.flags & 0x40)) { cl.badfcs++; continue; }
        const uint8_t *f = b + rl;
        size_t flen = (size_t)n - (size_t)rl;
        if (ri.has_flags && (ri.flags & 0x10) && flen >= 4) flen -= 4;
        size_t cap = dot11_hdrlen(f, flen);
        uint8_t rt[16] = {0};
        uint32_t present = (1u << 1) | (1u << 3) | (ri.has_sig ? (1u << 5) : 0);
        mon.no_chan = !(ri.has_chan && ri.freq);
        uint16_t freq = ri.has_chan && ri.freq ? ri.freq : (uint16_t)mon.cur_freq;
        uint16_t chf = ri.has_chan && ri.chflags ? ri.chflags : (uint16_t)(freq < 3000 ? 0x0080 : 0x0100);
        size_t rlen = ri.has_sig ? 16 : 14;
        rt[2] = (uint8_t)rlen;
        memcpy(rt + 4, &present, 4);
        rt[8] = ri.has_flags ? (uint8_t)(ri.flags & ~0x50) : 0; /* no FCS in our output */
        rt[10] = (uint8_t)freq; rt[11] = (uint8_t)(freq >> 8);
        rt[12] = (uint8_t)chf;  rt[13] = (uint8_t)(chf >> 8);
        if (ri.has_sig) rt[14] = (uint8_t)ri.sig;
        size_t incl = rlen + cap;
        if ((int)incl > cl.snaplen) incl = (size_t)cl.snaplen;
        size_t orig = rlen + flen;
        if ((size_t)out_space() < 16 + incl) { cl.dropped++; continue; }
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        uint32_t rec[4] = {(uint32_t)ts.tv_sec, (uint32_t)(ts.tv_nsec / 1000), (uint32_t)incl, (uint32_t)orig};
        out_put(rec, 16);
        out_put(rt, incl < rlen ? incl : rlen);
        if (incl > rlen) out_put(f, incl - rlen);
        cl.frames++;
    }
}

/* ------------------------------------------------------------------ item 3: one public action frame */

struct txst { uint64_t cookie; int acked; bool done; };

static void cookie_cb(struct nlmsghdr *h, void *arg) {
    uint8_t *p = (uint8_t *)NLMSG_DATA(h) + GENL_HDRLEN;
    size_t len = h->nlmsg_len - NLMSG_LENGTH(GENL_HDRLEN);
    struct nlattr *c = nla_find(p, len, NL80211_ATTR_COOKIE);
    if (c) memcpy(&((struct txst *)arg)->cookie, NLA_DATA(c), 8);
}

static int hexval(char c) { return isdigit((unsigned char)c) ? c - '0' : (tolower((unsigned char)c) >= 'a' && tolower((unsigned char)c) <= 'f') ? tolower((unsigned char)c) - 'a' + 10 : -1; }

static void do_action(const char *line) {
    char fs[16], ds[32], bs[2100];
    if (!kv(line, "freq", fs, sizeof(fs)) || !kv(line, "dst", ds, sizeof(ds)) || !kv(line, "body", bs, sizeof(bs))) {
        reply("ERR badarg ACTION needs freq= dst= body="); return;
    }
    int freq = atoi(fs), band;
    if (freq_to_chan(freq, &band) < 0) { reply("ERR badarg freq"); return; }
    uint8_t dst[6];
    if (sscanf(ds, "%hhx:%hhx:%hhx:%hhx:%hhx:%hhx", &dst[0], &dst[1], &dst[2], &dst[3], &dst[4], &dst[5]) != 6 || (dst[0] & 1)) {
        reply("ERR badarg dst must be a unicast MAC"); return;
    }
    size_t bl = strlen(bs);
    if (bl < 2 || bl % 2 || bl / 2 > 1024) { reply("ERR badarg body"); return; }
    uint8_t frame[24 + 1024];
    for (size_t i = 0; i < bl / 2; i++) {
        int hi = hexval(bs[2 * i]), lo = hexval(bs[2 * i + 1]);
        if (hi < 0 || lo < 0) { reply("ERR badarg body hex"); return; }
        frame[24 + i] = (uint8_t)(hi << 4 | lo);
    }
    if (frame[24] != 0x04) { reply("ERR badarg only public action frames (category 4)"); return; }
    /* No transmission where the regulatory rules need a master heard first (no-initiate-radiation):
     * the U-NII-2 DFS channels 5260-5720 MHz and 2.4 GHz channels 12-14. */
    if ((freq >= 5250 && freq <= 5730) || (freq >= 2467 && freq <= 2484)) {
        reply("ERR badarg no transmission on DFS or no-IR channels (5260-5720, 2467-2484 MHz)"); return;
    }
    if (now_ms() - cl.last_action < 1000) { reply("ERR ratelimit one frame per second"); return; }
    int up = 0;
    if (if_flags(STA_IF, -1, &up) < 0 || !up) { reply("ERR unavailable Wi-Fi is off"); return; }
    if (nl_open() < 0 || nl_mlme_grp < 0) { reply("ERR internal nl80211"); return; }
    int g = nl_mlme_grp;
    setsockopt(nl_fd, SOL_NETLINK, NETLINK_ADD_MEMBERSHIP, &g, sizeof(g));
    uint8_t own[6];
    if_hwaddr(STA_IF, own, NULL);
    /* The source address is the station interface's current address. Never send the factory
     * (universally administered) address: it is a permanent identifier of the phone. */
    if (!(own[0] & 0x02)) {
        setsockopt(nl_fd, SOL_NETLINK, NETLINK_DROP_MEMBERSHIP, &g, sizeof(g));
        reply("ERR unavailable station address is not randomized"); return;
    }
    memset(frame, 0, 24);
    frame[0] = 0xd0;
    memcpy(frame + 4, dst, 6);
    memcpy(frame + 10, own, 6);
    memset(frame + 16, 0xff, 6);
    struct nlbuf m;
    nl_begin(&m, NL80211_CMD_FRAME, 0);
    nl_put_u32(&m, NL80211_ATTR_IFINDEX, (uint32_t)if_index(STA_IF));
    nl_put_u32(&m, NL80211_ATTR_WIPHY_FREQ, (uint32_t)freq);
    nl_put(&m, NL80211_ATTR_OFFCHANNEL_TX_OK, NULL, 0);
    nl_put_u32(&m, NL80211_ATTR_DURATION, 200);
    nl_put(&m, NL80211_ATTR_FRAME, frame, 24 + bl / 2);
    struct txst st = {0, 0, false};
    cl.last_action = now_ms();
    int r = nl_xact(&m, cookie_cb, &st);
    LOGI("ACTION %d MHz to %02x:%02x:%02x:**:**:** (%zu bytes) -> %d cookie %llu", freq, dst[0], dst[1], dst[2],
         bl / 2, r, (unsigned long long)st.cookie);
    if (r < 0) {
        setsockopt(nl_fd, SOL_NETLINK, NETLINK_DROP_MEMBERSHIP, &g, sizeof(g));
        reply("ERR internal frame tx %s", strerror(-r)); return;
    }
    int64_t until = now_ms() + 1500;
    uint8_t rb[8192];
    while (!st.done && now_ms() < until) {
        struct pollfd p = {nl_fd, POLLIN, 0};
        if (poll(&p, 1, (int)(until - now_ms())) <= 0) break;
        ssize_t n = recv(nl_fd, rb, sizeof(rb), 0);
        if (n <= 0) break;
        for (struct nlmsghdr *h = (struct nlmsghdr *)rb; NLMSG_OK(h, (size_t)n); h = NLMSG_NEXT(h, n)) {
            if (h->nlmsg_type != nl_family) continue;
            struct genlmsghdr *gh = NLMSG_DATA(h);
            if (gh->cmd != NL80211_CMD_FRAME_TX_STATUS) continue;
            uint8_t *p2 = (uint8_t *)gh + GENL_HDRLEN;
            size_t len = h->nlmsg_len - NLMSG_LENGTH(GENL_HDRLEN);
            struct nlattr *c = nla_find(p2, len, NL80211_ATTR_COOKIE);
            uint64_t ck = 0;
            if (c) memcpy(&ck, NLA_DATA(c), 8);
            if (ck != st.cookie) continue;
            st.acked = nla_find(p2, len, NL80211_ATTR_ACK) != NULL;
            st.done = true;
        }
    }
    setsockopt(nl_fd, SOL_NETLINK, NETLINK_DROP_MEMBERSHIP, &g, sizeof(g));
    if (!st.done) { reply("ERR internal no tx status"); return; }
    reply("OK acked=%d", st.acked);
}

/* ------------------------------------------------------------------ commands */

static int hello_done;
/* Every method failed. One failure can be a passing fault (firmware load, the framework still
 * holding wlan0), so it is answered "internal" and may be tried again; after MAX_START_FAILS in
 * a row the chip will not change its mind before the next boot, and each attempt costs the
 * phone its Wi-Fi for ~20 s, so later STARTs are refused at once. */
#define MAX_START_FAILS 2
static int start_fails;
static const char UNSUPPORTED_WHY[] = "monitor mode not available on this chip or firmware";

/* The client sends "STOP wifi=on" and closes at once. When we were busy (a tune takes ~120 ms,
 * START many seconds) the hang-up is seen together with the line, so look for the line in what
 * is still unread before treating the hang-up as a plain stop. Consumes the input; only for a
 * session that is ending. */
static bool client_wants_wifi(void) {
    for (;;) {
        ssize_t n = recv(cl.fd, cl.in + cl.inlen, sizeof(cl.in) - 1 - cl.inlen, MSG_DONTWAIT);
        if (n <= 0) break;
        cl.inlen += (size_t)n;
        if (cl.inlen == sizeof(cl.in) - 1) break;
    }
    cl.in[cl.inlen] = 0;
    /* Lines end in a newline, or in the NUL handle_line's caller put there */
    for (size_t i = 0; i < cl.inlen; i += strcspn(cl.in + i, "\n") + 1)
        if (!strncmp(cl.in + i, "STOP wifi=on", 12)) return true;
    return false;
}

static void handle_line(char *line) {
    size_t l = strlen(line);
    while (l && (line[l - 1] == '\r' || line[l - 1] == ' ')) line[--l] = 0;
    if (!l) return;
    char v[512];
    if (!hello_done) {
        if (strncmp(line, "HELLO ", 6)) { reply("ERR version expected HELLO"); shutdown(cl.fd, SHUT_RDWR); return; }
        if (atoi(line + 6) != 1) { reply("ERR version only 1"); shutdown(cl.fd, SHUT_RDWR); return; }
        hello_done = 1;
        reply("OK 1 iface=%s bands=2g,5g inject=0 action=1", STA_IF);
        return;
    }
    if (cl.streaming) {
        if (!strncmp(line, "STOP", 4)) {
            bool on = kv(line, "wifi", v, sizeof(v)) && !strcmp(v, "on");
            stop_streaming_ex(on);
            shutdown(cl.fd, SHUT_RDWR);
            return;
        }
        if (!strncmp(line, "LOCK ", 5) && kv(line, "freq", v, sizeof(v))) {
            int f = atoi(v), band;
            if (freq_to_chan(f, &band) >= 0 && band != 6) {
                cl.ch[0] = f; cl.nch = 1; cl.chi = 0;
                reset_bad();
                arm_timer();
                cl.tune_failed = tune(f) < 0;
            }
            return;
        }
        if (!strncmp(line, "HOP ", 4)) {
            int ch[MAX_CH], n = parse_channels(kv(line, "channels", v, sizeof(v)), ch);
            if (n > 0) { memcpy(cl.ch, ch, sizeof(int) * (size_t)n); cl.nch = n; cl.chi = 0; reset_bad(); }
            if (kv(line, "dwell_ms", v, sizeof(v))) { int d = atoi(v); if (d >= 50 && d <= 5000) cl.dwell = d; }
            arm_timer();
            cl.tune_failed = tune(cl.ch[0]) < 0;
            return;
        }
        return; /* fire-and-forget: unknown lines ignored */
    }
    if (!strncmp(line, "START", 5)) {
        int ch[MAX_CH], n = parse_channels(kv(line, "channels", v, sizeof(v)), ch);
        if (n <= 0) { reply("ERR badarg channels"); return; }
        int dwell = kv(line, "dwell_ms", v, sizeof(v)) ? atoi(v) : 250;
        int snap = kv(line, "snaplen", v, sizeof(v)) ? atoi(v) : 256;
        if (dwell < 50 || dwell > 5000 || snap < 128 || snap > 4096) { reply("ERR badarg dwell_ms/snaplen"); return; }
        if (start_fails >= MAX_START_FAILS) { reply("ERR unsupported %s", UNSUPPORTED_WHY); return; }
        if (framework_release() < 0) { framework_restore_ex(client_wants_wifi()); reply("ERR internal could not turn the Wi-Fi framework off"); return; }
        if (monitor_enable(ch[0]) < 0) {
            start_fails++;
            LOGW("monitor mode did not start (%d of %d)%s", start_fails, MAX_START_FAILS,
                 start_fails >= MAX_START_FAILS ? "; refusing further STARTs until reboot" : "");
            framework_restore_ex(client_wants_wifi());
            if (start_fails >= MAX_START_FAILS) reply("ERR unsupported %s", UNSUPPORTED_WHY);
            else reply("ERR internal monitor mode did not start");
            return;
        }
        start_fails = 0;
        memcpy(cl.ch, ch, sizeof(int) * (size_t)n);
        cl.nch = n; cl.chi = 0; cl.dwell = dwell; cl.snaplen = snap;
        reset_bad();
        cl.tune_failed = mon.cur_freq != ch[0];
        cl.frames = cl.dropped = cl.badfcs = 0;
        cl.streaming = true;
        cl.started = time(NULL);
        note_active();
        reply("OK");
        uint32_t gh[6] = {0xa1b2c3d4, 0x00040002, 0, 0, (uint32_t)snap, 127};
        out_put(gh, sizeof(gh));
        arm_timer();
        return;
    }
    if (!strncmp(line, "ACTION ", 7)) { do_action(line); return; }
    if (!strncmp(line, "STATS", 5)) {
        char last[PROPERTY_VALUE_MAX];
        property_get(LAST_PROP, last, "");
        reply("OK last=%s", last[0] ? last : "none");
        return;
    }
    if (!strncmp(line, "STOP", 4)) return;
    reply("ERR badarg unknown command");
}

static void serve_client(int lfd, int fd) {
    memset(&cl, 0, sizeof(cl));
    cl.fd = fd;
    cl.out = malloc(OUTBUF_SZ);
    cl.tfd = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
    hello_done = 0;
    if (!cl.out || cl.tfd < 0) { close(fd); free(cl.out); if (cl.tfd >= 0) close(cl.tfd); return; }
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK);
    for (;;) {
        struct pollfd p[4] = {
            {fd, (short)(POLLIN | (cl.out_len ? POLLOUT : 0)), 0},
            {lfd, POLLIN, 0},
            {cl.tfd, POLLIN, 0},
            {cl.streaming ? mon.pkt : -1, POLLIN, 0},
        };
        if (poll(p, 4, cl.streaming ? 5000 : -1) < 0) { if (errno == EINTR) continue; break; }
        if (cl.streaming && time(NULL) - cl.noted >= (cl.noted == cl.started ? ACTIVE_FIRST_S : ACTIVE_EVERY_S)) note_active();
        if (p[1].revents & POLLIN) { /* one client at a time */
            int o = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
            if (o >= 0) { const char *b = "ERR busy another client is connected\n"; send(o, b, strlen(b), MSG_NOSIGNAL); close(o); }
        }
        if (p[2].revents & POLLIN) {
            uint64_t x;
            if (read(cl.tfd, &x, sizeof(x)) > 0 && cl.streaming) {
                if (p[3].revents & POLLIN) handle_frame(); /* heard on the channel we leave now */
                if (cl.nch > 1) hop_next();
                else if (cl.tune_failed) cl.tune_failed = tune(cl.ch[0]) < 0;
            }
        }
        if (p[3].revents & POLLIN) handle_frame();
        else if (p[3].revents & (POLLERR | POLLHUP)) clear_sock_error();
        if (p[0].revents & (POLLHUP | POLLERR)) break;
        if (p[0].revents & POLLIN) {
            ssize_t n = recv(fd, cl.in + cl.inlen, sizeof(cl.in) - 1 - cl.inlen, 0);
            if (n == 0 || (n < 0 && errno != EAGAIN)) break;
            if (n > 0) {
                cl.inlen += (size_t)n;
                cl.in[cl.inlen] = 0;
                char *nl;
                while ((nl = memchr(cl.in, '\n', cl.inlen))) {
                    *nl = 0;
                    handle_line(cl.in);
                    size_t used = (size_t)(nl - cl.in) + 1;
                    memmove(cl.in, nl + 1, cl.inlen - used);
                    cl.inlen -= used;
                }
                if (cl.inlen == sizeof(cl.in) - 1) cl.inlen = 0; /* overlong line: drop */
            }
        }
        if (out_flush() < 0) break;
    }
    if (cl.streaming) stop_streaming_ex(client_wants_wifi());
    close(fd);
    close(cl.tfd);
    free(cl.out);
    LOGI("client disconnected");
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    ctl_sock = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (ctl_sock < 0) { LOGE("socket: %s", strerror(errno)); return 1; }
    opmode_init();
    /* A previous instance may have died mid-capture: leave monitor mode, put station firmware
     * back (op_mode first, with wlan0 down), restore Wi-Fi. */
    wl_setint(STA_IF, WLC_SET_MONITOR, 0);
    {
        int32_t v = 0;
        if (dhd_iovar(STA_IF, "op_mode", &v, 0) == 0 && (v & DHD_FLAG_MONITOR_MODE) &&
            (v & ~DHD_FLAG_MONITOR_MODE)) {
            int r = dhd_monitor_flag(false);
            LOGW("dhd op_mode monitor flag was left on (%d); cleared: %s", v,
                 r < 0 ? strerror(-r) : "ok");
        }
    }
    if (opmode_read() == DHD_FLAG_MONITOR_MODE) {
        if_flags(STA_IF, 0, NULL);
        int r = opmode_write(0);
        LOGW("op_mode was left in monitor mode; reset to 0: %s", r < 0 ? strerror(-r) : "ok");
    }
    int lfd = android_get_control_socket(SOCK_NAME);
    if (lfd < 0) { LOGE("no control socket %s", SOCK_NAME); return 1; }
    if (listen(lfd, 2) < 0) { LOGE("listen: %s", strerror(errno)); return 1; }
    /* Listening already, so a client waits instead of being refused */
    note_recover();
    framework_restore_at_start();
    LOGI("ready on /dev/socket/%s", SOCK_NAME);
    for (;;) {
        int fd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) { if (errno == EINTR) continue; LOGE("accept: %s", strerror(errno)); sleep(1); continue; }
        serve_client(lfd, fd);
    }
}
