.syntax unified
.thumb
.global _start
_start:
  ldr.w ip, [r7, #284]
  cmp.w ip, #0
  bne 1f
  b.w 0x3eb990
1:
  b.w 0x148dfc
