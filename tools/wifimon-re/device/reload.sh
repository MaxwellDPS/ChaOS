# reload.sh <fw file>: full chip power cycle via module reload with the given firmware
cp "$1" /data/local/tmp/fw/fw_bcmdhd.bin_4390_b1
ip link set wondertap0 down 2>/dev/null; ip link set wlan0 down 2>/dev/null
rmmod bcmdhd4390 && insmod /vendor_dlkm/lib/modules/bcmdhd4390.ko || echo "reload failed"
for i in $(seq 1 30); do ip link show wlan0 >/dev/null 2>&1 && break; sleep 0.5; done
/data/local/tmp/wltool up wlan0 >/dev/null
for i in $(seq 1 20); do ip link show wondertap0 >/dev/null 2>&1 && break; sleep 0.5; done
dmesg | grep -E "FWSIG: Plain|Firmware version" | tail -1
