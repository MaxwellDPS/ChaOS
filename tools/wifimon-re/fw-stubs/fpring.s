.syntax unified
.thumb
.global _start
_start:
  push {r0, r1, r2, r3, r4, r5, r6, lr}
  mov r4, r0
  mov r5, r1
loop:
  cbz r5, done
  ldr r3, [r5, #16]
  lsls r3, r3, #18
  ite mi
  addmi r6, r5, #120
  addpl r6, r5, #64
  ldr r6, [r6, #12]
  cbz r6, next
  ldr r0, [r4, #20]
  mov r1, r6
  bl 0x3ebe40
  ldrh r2, [r6, #4]
  ubfx r2, r2, #3, #1
  add r0, r0, r2, lsl #1
  ldr r1, [r5, #12]
  add r1, r0
  ldrb r0, [r1, #0]
  lsls r0, r0, #24
  ldrb r2, [r1, #19]
  orr r0, r0, r2, lsl #16
  ldrb r2, [r1, #20]
  orr r0, r0, r2, lsl #8
  ldrb r2, [r1, #21]
  orr r0, r0, r2
  movw ip, #0x5020
  movt ip, #0x42
  ldr r2, [ip]
  adds r2, #1
  str r2, [ip]
  and r2, r2, #31
  add r2, ip, r2, lsl #2
  str r0, [r2, #4]
next:
  ldr r5, [r5, #28]
  b loop
done:
  pop {r0, r1, r2, r3, r4, r5, r6, lr}
  stmdb sp!, {r4, r5, r6, r7, r8, r9, sl, fp, lr}
  b.w 0x3bac20
