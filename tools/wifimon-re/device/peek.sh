T=/data/local/tmp/wltool
w(){ $T fwrd ${2:-wlan0} $(printf 0x%x $1) 4 - | awk '{print "0x" substr($2,7,2) substr($2,5,2) substr($2,3,2) substr($2,1,2)}'; }
state(){
  IF=${1:-wlan0}
  H=$($T fwrd $IF 0 4 - | awk '{print $2}'); hdl0=0x$(echo $H | sed 's/\(..\)\(..\)\(..\)\(..\)/\4\3\2\1/')
  wlc=$hdl0; hw=$(w $((wlc+0x14)) $IF); mon=$(w $((wlc+0x11c)) $IF); mctl=$(w $((hw+0x1f0)) $IF); pub=$(w $wlc $IF)
  echo "[$IF] wlc=$wlc hw=$hw monitor=$mon maccontrol=$mctl promisc_bit=$(( (mctl>>24)&1 ))"
}
