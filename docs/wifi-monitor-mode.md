# Wi-Fi monitor mode on the Pixel 9 family (bcm4390): findings

This is everything learned while getting full monitor mode out of the bcm4390 on the Pixel 9 Pro XL
(komodo), December 2026. The result is in `vendor/chaos/wifimon/chaos_wifimon.c`. The
tools used are in `tools/wifimon-re/`.

## Summary

- Monitor mode works on **stock firmware with the stock, signed kernel module**. No firmware or driver
  patch is needed.
- The bcm4390's only monitor path is Google's "ART" tap (`wondertap0`). It looked limited to a
  single BSSID, but the limit is **in the host driver**, not in the firmware or its ROM.
  - The firmware sends every frame it hears up to the host.
  - `bcmdhd4390` then drops every non-control frame whose A3 is not the ART BSSID.
- The driver skips that filter when `dhd_pub->op_mode` has `DHD_FLAG_MONITOR_MODE` (`1 << 12`).
- The DHD `op_mode` iovar sets that field at run time. `chaos_wifimon` ORs the flag in after
  `wondertap0` opens. It clears the flag around every reopen and on teardown, and at start-up if it was left set.
- Result on komodo, through the daemon, ch 1/6/44/40 with a 2 s dwell over 16 s:
  - 558 frames from 34 BSSes, probe requests included;
  - 75–200 ms per channel hop.
  - Before the fix, the same capture gave one BSS.

| Stage (stock firmware, ART on ch 40/80, ~6 s) | Frames |
|---|---|
| Entering `wlc_monitor_fp` (firmware monitor path) | ~330 |
| Passed by `wlc_monitor_su_processing` | all (0 dropped) |
| `wl_sendup_monitor` → bus, successful | 338 (0 failures) |
| Host RX completions (`dhd dump`: `tot_rxcpl` delta) | 338 |
| Delivered to `wondertap0` (`ART Interface Statistics: RX packets` delta) | 72 |
| Same, with `op_mode \|= DHD_FLAG_MONITOR_MODE` | ~all (357 in 6 s, 9 BSSes) |

## How the ART tap works

`wondertap0` is a static cfg80211 interface (ARPHRD 803, radiotap) that bcmdhd4390 creates when wlan0
comes up. The driver was built with `DHD_ART` and `WONDERTAP`.

`dhd_monitor_open` (opening `wondertap0`) does these steps:
1. `add_if` ART: a new ART bsscfg in the firmware;
2. sets the chanspec to `dhd->monitor_chspec`, set by the Android private command
   `ART_SET_CHAN <ch> <2g|5g> <bw>` (default `0xe09b`, ch 149/80);
3. `wl_android_art_apply_config`, only if a BSSID was given with `ART_BSSID <mac>`:
   - xtlv id 2;
   - `{u16 ver=1, u16 len, ether mac, u16 chanspec}`;
4. `tx_active` (xtlv id 1);
5. `WLC_SET_MONITOR 1`.

Properties:
- **It needs no BSSID.** Without `ART_BSSID`, frames still flow once the host filter is lifted.
  Multicast/broadcast BSSIDs are rejected by the driver's `ART_BSSID` parsing anyway.
- **It takes over the radio.**
  - Opening it while associated kills the association (reason 3).
  - Every scan fails while it is open.
  - That is why the daemon turns the Wi-Fi framework off first.
- **The chanspec cannot change on an open ART bsscfg.**
  - Retuning means `ART_SET_CHAN` followed by an interface down/up.
  - Runtime `CONFIG` is accepted only with `tx_active 0`, and is then ignored.
- `dhd_monitor_open` itself branches on `op_mode & DHD_FLAG_MONITOR_MODE`: with the bit set it takes a
  plain monitor path and skips the ART setup. So the bit must be clear while the interface opens
  and set only afterwards.

## The host filter (root cause)

The filter is in `private/google-modules/wlan/bcmdhd/bcm4390/dhd_linux_rx.c` in GrapheneOS/kernel_pixel
@17-qpr2-muzel (bcm4390 and bcm4390v2 are identical here). It sits in the radiotap sanity check that
runs on every monitor frame:

```c
if (dhdp->op_mode & DHD_FLAG_MONITOR_MODE)
        return BCME_OK;                    /* basic header check is enough */
...
if (ieee80211_is_ctl(frame_ctl))
        return BCME_OK;
if (memcmp(mac_hdr->addr3, dhdp->art_bssid, ETH_ALEN) == 0)
        return BCME_OK;
return BCME_ERROR;                         /* "bssid mismatch. drop packet" */
```

- **No counter for the drops.** They only show up as the gap between `tot_rxcpl` and the ART RX packets
  count in the DHD `dump` iovar.
- **The bypass is the runtime `op_mode` iovar.**
  - Handler: `dhd_common.c`, `IOV_CFG80211_OPMODE`, which does `dhd_pub->op_mode = int_val` for any value > 0.
  - Normal value on komodo: `0x405` (STA | P2P | RSDB). The daemon sets `0x1405` and puts `0x405` back.
  - Other uses of the bit, checked:
    - `dhd_monitor_open`, at open time only;
    - netdev naming when the monitor interface is created (`radiotap` vs `wondertap`);
    - one runtime-PM / scan-suppress branch on the monitor open path.
    - None of these fire while the interface is already open.
- **The module parameter `op_mode` is a different thing.** The daemon already wrote it (it only
  matters at firmware load, and the 4390's legacy preinit ignores it). It does not touch the runtime
  field.

## Things that turned out not to matter (or not to work)

These were tested on komodo before the host filter was found. They are recorded so nobody repeats them.

- **Firmware is the bottleneck: wrong.** The ucode and firmware pass foreign-BSS frames in ART mode.
  - `maccontrol` during ART is `0x45360403`: `MCTL_PROMISC` and `BCNS_PROMISC` are both set.
  - A3 logging at `wlc_monitor_fp` entry showed many foreign BSSes.
- **The AMT (address match table) as the filter: wrong.**
  - The `amt` iovar (`{u16 ver=0x0102, u16 len, u16 cmd}` + 4-byte-aligned xtlvs; cmd 2 get/set entry,
    cmd 4 dump) shows two entries during ART:
    - our MAC, attr `0x8008`;
    - the ART BSSID, attr `0x8006`.
  - Rewriting the ART entry to broadcast, or adding a broadcast entry, changed nothing.
  - The EX commands (AFT/FFT) return EINVAL on this firmware.
- **`wlc_set_bssid` in `wlc_art_connection_setup`.** NOPing it (firmware patch) gave 0 frames. That was
  only because the host filter then had nothing matching, not because of the ucode.
- **Classic `WLC_DOWN` / `WLC_SET_MONITOR 1` / `WLC_UP` on wlan0** delivers nothing to the host. With
  `DHD_ART` the driver does not intercept `WLC_SET_MONITOR`, and the firmware's normal receive path does
  not sendup monitor frames.
- **The classify RX FIFO (FIFO 2).**
  - In ART mode it receives nothing: a `dma_rx` counter hook stayed at 0.
  - Routing FIFO 2 to `wlc_bmac_recv_monitor_app` traps (data abort in `monitor_app` after
    `urb_getnextrxp_mon`): monitor packets use a different (URB) buffer layout.
  - Diverting `wlc_recv` packets into `wlc_monitor_fp` / `wlc_monitor_su_processing` corrupts the heap
    (`rte_heap check_mem_hash` trap), most likely split-RX host-fragment ownership.
- **A-MSDU monitor flags.** Completion flags are `(rxcplinfo[10] & 3) << 8 | (802.11 ? 2 : 1)`, written
  in `pciedev_queue_rxcomplete_msgring` around 0x2b9822. Forcing those bits to 0 changed nothing.
- **Probe requests via nl80211** (REGISTER_FRAME + REMAIN_ON_CHANNEL on wlan0 with `event_msgs_ext` bits
  44/72/137) deliver only probe requests carrying a P2P IE (`WLC_E_P2P_PROBREQ_MSG`). Plain
  `WLC_E_PROBREQ_MSG` is filtered to WPS-PBC in the driver. Not needed any more: ART now captures all
  probe requests.
- **DHD `devreset`** (`{u16 ver=1, u16 len=8, u16 mode, i16 status}`, mode 1 off / 0 on) reloads the
  firmware, but a following ART open traps in `wlc_bmac_wait_for_ht`. Use a module reload instead (see
  below).

## Iterating on komodo without an OS build

komodo is a dedicated dev device (userdebug, root). The kernel module is signed and enforced
(`MODULE_SIG_FORCE`, lockdown "confidentiality"). Under that:
- no driver changes;
- no kprobes or tracefs;
- no PCIe BAR mmap;
- DHD `membytes` is compiled out.

**Firmware swap.** The firmware is **unsigned** (`FWSIG: Plain FW loaded`) and can be swapped live:
- `setenforce 0`;
- `echo /data/local/tmp/fw > /sys/module/firmware_class/parameters/path`, after copying every
  `/vendor/firmware/*bcmdhd*4390*` file there;
- `tools/wifimon-re/device/reload.sh <fw.bin>` copies the image in and does
  `rmmod bcmdhd4390; insmod /vendor_dlkm/lib/modules/bcmdhd4390.ko`, then brings wlan0 up.
- A reboot restores everything.

**Device tools** (`tools/wifimon-re/device/`). Build `wltool.c` and `nlroc.c` statically:
```
docker run --rm --platform linux/arm64 -v "$PWD":/w -w /w alpine:3.20 \
  sh -c 'apk add -q gcc musl-dev linux-headers && gcc -O2 -static -o wltool wltool.c'
```

`wltool` commands:
- `get/set` (WLC ints), `iox` (SET_VAR with hex), `gvx` (GET_VAR with hex params, hexdump);
- `priv` (Android private command), `up/down`;
- `cap <if> <secs>`: frame-type histogram and distinct A2/A3 counts, no addresses printed;
- `dget/dset/dsetx/dstr`: DHD iovars, e.g. `dstr wlan0 dump` for host counters, `dset wlan0 op_mode N`;
- `dcore`: `dump_dongle` core registers;
- `fwrd`/`fwpoke`: firmware memory read/write. These need the patched "art" dispatcher below.

Other scripts:
- `amt.sh add|del|dump`: AMT iovar wrapper. `fw-stubs/amtparse.py` decodes a dump with MACs masked.
- `peek.sh state`: prints the wlc pointer, `wlc->monitor` and the `maccontrol` shadow.
- `nlroc`: nl80211 probe-request listener (P2P/wildcard/named breakdown).

**Testing the daemon without a build** (`tools/wifimon-re/daemon-test/`):
1. Compile `chaos_wifimon.c` statically with the shims: `shim.c` + stub `cutils/` and `log/` headers,
   `-include strl.h`, alpine arm64.
2. `stop chaos_wifimon`.
3. Run the binary from `/data/local/tmp`. The shim creates `/dev/socket/chaos_wifi_monitor` itself.
4. Drive it with `adb exec-out chaos_wifimon_test -t 16 "START channels=... dwell_ms=2000 snaplen=512"`.
5. `start chaos_wifimon` afterwards; init recreates the socket.

## Firmware reverse-engineering notes (27.10.1121.57.31, `fw_bcmdhd.bin_4390_b1`)

Layout:
- RAM image loads at `0x2a0000`; Thumb-2, Cortex-R.
- `fw_bcmdhd.map_4390_b1` in `/vendor/firmware` is a full symbol map (ROM functions included, `A`).
- Code RAM is write-protected by the MPU: stores trap with type 0x4.
- Data stores work. `wlc_debug_crash$crash_action` (`0x425014`–`0x4250bc`) is only used on the crash
  path and is safe for counters and rings.
- `0x0`–`0x1000` is a NULL guard (reads trap). The ROM is `0x1000`–`0x2a0000`.
- d11 core registers (`0x1808x000`) read as `ffffffff` from the host and trap from the ARM. Use the
  software shadows instead, e.g. `maccontrol` at `wlc_hw + 0x1f0`.

**Disassembly:**
1. Dump the ROM with `fwrd` (0x1000..0x2a0000).
2. Concatenate zeros(0x1000) + ROM + RAM image.
3. `arm-none-eabi-objdump -D -b binary -marm -Mforce-thumb --adjust-vma=0` to get `all.dis`.
4. Run `fw-stubs/dis2.py <symbol> [len]` and `dis3.py <start> <end>` from a directory holding the map
   and the dump.

**Patching technique:**
- `wlc_debug_crash_doiovar` (`0x3805f0`–`0x380714`) is dead code and holds our stubs.
- `tramp.s` at the start of `wlc_art_doiovar` (`0x35b648`) jumps to `disp.s`:
  - "art" GET_VAR with magic `0xAB00AB00` copies firmware memory out (`fwrd`);
  - magic `0xAB00AB01` stores a word (`fwpoke`);
  - anything else goes back to the real ART iovar.
- Stubs are built with `arm-none-eabi-as -mcpu=cortex-r4` / `ld -Ttext=<addr>` / `objcopy -O binary`
  and spliced in at `addr - 0x2a0000`.

Key functions and offsets:

| Symbol | Address | Notes |
|---|---|---|
| `wlc_set_monitor` | `0x34fb3c` | refuses (-26) if associated unless ART; sets `wlc->monitor` (`wlc+0x11c`); `wlc_monitor_promisc_enable`; `MCTL_PROMISC`; MHF 0x800 |
| `wlc_monitor_promisc_enable` | `0x1bfd28` (ROM) | `BCNS_PROMISC`, `wlc_mac_promisc` |
| `wlc_process_per_fifo_intr` | `0x3f46c6` | FIFO 0/1: `wlc_bmac_recv_monitor_app` (`0x148dfc`) when monitor, else `recv_app`; FIFO 2 always `wlc_bmac_recv_app_classify_fifo` (`0x3eb990`) → `wlc_recv` (`0x3f7a90`) |
| `wlc_monitor_fp` | `0x3bac1c` | `(wlc, pkt chain)`; per packet: rxcplinfo, RSSI, then `wlc_monitor_fp_ampdu` or `wlc_monitor_su_processing` |
| `wlc_monitor_su_processing` | `0x3ba95c` | `bcmwifi_monitor` (radiotap) → `wl_sendup_monitor`; drops only on conversion failure |
| `wl_sendup_monitor` | `0x34a6c8` | bus sendup through a function pointer; on failure, event log + free |
| `wlc_rx_hwrxoff` | `0x3ebe40` | `(hw, rxh)`: header offset 16/40/64 from `rxh[2]` |
| `wlc_art_connection_setup` | `0x35be60` | BSSID zero → `wlc_clear_bssid`; multicast → skip; else `wlc_set_bssid` (`0x35bf9a`) |
| `pciedev_queue_rxcomplete_msgring` | `0x2b9508` | completion flags from `rxcplinfo[10]` |

Packet layout used by the monitor path:
- `p+12` is the data pointer; `p+16` holds the flags (bit 13 selects a pkttag at `p+0x78`, else `p+0x40`);
- `p+20` is the rxcplinfo id; `p+28` is the chain link;
- `pkttag[12]` is the `d11rxhdr` pointer; `rxh[4]` bit 3 is the 2-byte pad;
- frame start is `data + hwrxoff(hw, rxh) + pad`.

## Shipping

Code:
- The fix is in `chaos_wifimon.c`: `dhd_iovar()`, `dhd_monitor_flag()`, `art_all_bss()`.
- SELinux needs no change: the DHD iovar is the same `SIOCDEVPRIVATE` ioctl the daemon already uses
  for wl ioctls.

On-device results with stock firmware:
- teardown leaves runtime `op_mode` at `0x405` and restores the Wi-Fi framework;
- SIGKILL mid-capture followed by a restart clears the leftover flag (`0x1405` → `0x405`).

Caveats:
- The capture still owns the radio: no association and no framework scans while it runs. This is
  unchanged.
- If a future bcmdhd drops the `op_mode` iovar or stops honouring the bit in the radiotap check,
  capture falls back to control frames only, since no ART BSSID is set. The daemon logs
  `dhd op_mode monitor flag on: ...` on success and a warning otherwise.
