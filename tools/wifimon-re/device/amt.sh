# amt.sh add <idx> <attr hex4 LE e.g. 0e80> <mac12hex> [info LE e.g. 0001] | dump
T=/data/local/tmp/wltool
case $1 in
 add) i=$(printf %02x $2); info=${5:-0001}
      $T iox wlan0 amt 02011c00020002000200${i}00000003000800$3$406000200${info}0000 ;;
 del) i=$(printf %02x $2); $T iox wlan0 amt 02011400020002000200${i}00000003000800000000000000000000 ;;
 dump) $T gvx wlan0 amt 0201040004000000 1500 ;;
esac
