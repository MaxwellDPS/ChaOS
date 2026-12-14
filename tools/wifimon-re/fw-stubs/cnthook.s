.syntax unified
.thumb
.global _start
_start:
  movw ip, #0x5014
  movt ip, #0x0042
  push {r3}
  ldr r3, [ip]
  adds r3, #1
  str r3, [ip]
  pop {r3}
  push {r4, r5, r6, r7, lr}
  sub sp, #68
  b.w 0x3f7a94
