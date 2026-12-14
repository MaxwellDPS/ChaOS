.syntax unified
.thumb
.global _start
@ wlc_recv(wlc=r0, p=r1) entry hook: in monitor mode, send management frames from the
@ classify FIFO up the monitor path (single-MPDU), everything else takes the stock path.
_start:
  ldr.w ip, [r0, #284]          @ wlc->monitor
  cmp.w ip, #0
  beq orig
  push {r0, r1, r4, r5, r6, r7, r8, lr}
  sub sp, #40                   @ info[16] at sp+0, rssi out at sp+16
  mov r4, r0
  mov r5, r1
  ldr r3, [r5, #16]
  lsls r3, r3, #18
  ite mi
  addmi r6, r5, #120
  addpl r6, r5, #64             @ r6 = rx status in pkttag
  ldr r3, [r6, #12]
  ldrh r7, [r3, #4]
  ubfx r7, r7, #3, #1
  lsls r7, r7, #1               @ pad
  ldr r0, [r4, #20]
  bl 0x3ebe40                   @ wlc_rx_hwrxoff(hw)
  add r7, r0
  ldr r3, [r5, #12]             @ PKTDATA
  ldrb r3, [r3, r7]             @ fc[0]
  tst r3, #0x0c                 @ type != mgmt ?
  bne passthru
  ldm r6, {r0, r1, r2, r3}
  stm sp, {r0, r1, r2, r3}      @ info = rx status
  ldrb r3, [r6, #2]
  tst r3, #2
  beq 1f
  ldr r0, [r4, #28]
  mov r1, sp
  add r2, sp, #16
  bl 0xcce6c                    @ phy_rssi_compute_rssi_api
  b 2f
1:
  movs r3, #0
  strb r3, [sp, #4]
2:
  ldrh r3, [r5, #20]
  cbnz r3, 3f
  bl 0x3e1fa4                   @ bcm_alloc_rxcplinfo
  cbz r0, drop
  ldrh r3, [r0, #0]
  ubfx r3, r3, #0, #13
  strh r3, [r5, #20]
3:
  ldr r3, [r5, #16]
  orr r3, r3, #0x100000
  orr r3, r3, #0x80
  str r3, [r5, #16]
  mov r0, r4
  mov r1, sp
  mov r2, r5
  movs r3, #2
  bl 0x3ba95c                   @ wlc_monitor_su_processing
  cbz r0, done
drop:
  ldr r0, [r4, #4]
  mov r1, r5
  movs r2, #0
  bl 0x2b1df4                   @ hnd_pkt_free(osh, p, 0)
done:
  add sp, #40
  add sp, #8                    @ drop saved r0, r1
  pop {r4, r5, r6, r7, r8, pc}
passthru:
  add sp, #40
  pop {r0, r1, r4, r5, r6, r7, r8, lr}
orig:
  push {r4, r5, r6, r7, lr}
  sub sp, #68
  b.w 0x3f7a94
