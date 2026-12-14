.syntax unified
.thumb
.global _start
_start:
  push {r4, r5, r6, r7, r8, r9, sl, lr}
  mov r4, r0
  mov r5, r1
  mov r6, r2
  mov r7, r3
  ldr r1, [r5, #12]
  ldr r0, [r4, #20]
  bl 0x3ebe40
  ldr r1, [r5, #12]
  ldrh r1, [r1, #4]
  ubfx r1, r1, #3, #1
  add r0, r0, r1, lsl #1
  ldr r1, [r6, #12]
  ldrb r8, [r1, r0]
  ubfx r8, r8, #2, #2
  mov r0, r4
  mov r1, r5
  mov r2, r6
  mov r3, r7
  bl 0x3ba95c
  movw ip, #0x5024
  movt ip, #0x42
  cmp r0, #0
  it ne
  addne ip, ip, #16
  ldr r1, [ip, r8, lsl #2]
  adds r1, #1
  str r1, [ip, r8, lsl #2]
  pop {r4, r5, r6, r7, r8, r9, sl, pc}
