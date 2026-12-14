.syntax unified
.thumb
.global _start
_start:
  push {r0, r1, r2, r3}
  movw ip, #0x501c
  movt ip, #0x42
  ldr r2, [ip]
1:
  cbz r1, 2f
  adds r2, #1
  ldr r1, [r1, #28]
  b 1b
2:
  str r2, [ip]
  pop {r0, r1, r2, r3}
  stmdb sp!, {r4, r5, r6, r7, r8, r9, sl, fp, lr}
  b.w 0x3bac20
