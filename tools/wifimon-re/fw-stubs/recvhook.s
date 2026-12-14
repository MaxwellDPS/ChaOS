.syntax unified
.thumb
.global _start
_start:
  ldr.w ip, [r0, #284]
  cmp.w ip, #0
  beq 1f
  b.w 0x3bac1c
1:
  push {r4, r5, r6, r7, lr}
  sub sp, #68
  b.w 0x3f7a94
