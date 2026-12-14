.syntax unified
.thumb
.global _start
_start:
  push {r4, lr}
  bl 0x3ecad4
  cbz r0, 1f
  movw ip, #0x5018
  movt ip, #0x42
  ldr r4, [ip]
  adds r4, #1
  str r4, [ip]
1:
  pop {r4, pc}
