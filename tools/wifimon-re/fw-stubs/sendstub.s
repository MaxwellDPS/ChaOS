.syntax unified
.thumb
.global _start
_start:
  ldr r0, [r0, #28]
  push {r4, lr}
  mov r4, r1
  ldr r1, [r0, #36]
  mov r2, r4
  ldr r3, [r1, #24]
  ldr r3, [r3, #12]
  blx r3
  movw ip, #0x5044
  movt ip, #0x42
  cmp r0, #0
  it ne
  addne ip, ip, #4
  ldr r3, [ip]
  adds r3, #1
  str r3, [ip]
  cmp r0, #0
  bne 1f
  pop {r4, pc}
1:
  b.w 0x34a6da
