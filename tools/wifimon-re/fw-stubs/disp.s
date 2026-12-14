.syntax unified
.thumb
.global _start
_start:
  ldr ip, [r2, #0]
  cmp.w ip, #0xAB00AB00
  beq 3f
  movw r3, #0xAB01
  movt r3, #0xAB00
  cmp ip, r3
  bne 2f
  ldr r1, [r2, #4]
  ldr r3, [r2, #8]
  str r3, [r1]
  movs r0, #0
  bx lr
3:
  push {r4, lr}
  ldr r4, [sp, #8]
  ldr r1, [r2, #4]
  ldr r2, [r2, #8]
  cbnz r1, 1f
  mov r1, r0
1:
  ldr r3, [r1], #4
  str r3, [r4], #4
  subs r2, #4
  bgt 1b
  movs r0, #0
  pop {r4, pc}
2:
  stmdb sp!, {r4, r5, r6, r7, r8, lr}
  b.w 0x35b64c
