import sys,struct
b=b''
for l in open(sys.argv[1]):
    if len(l)>5 and l[4]==':': b+=bytes.fromhex(l[5:].replace(' ','').strip())
ver,ln,cmd=struct.unpack_from('<HHH',b,0); print('ver %#x len %d cmd %d'%(ver,ln,cmd))
o=6; end=6+ln; macs={}
own=bytes.fromhex(sys.argv[2]) if len(sys.argv)>2 else b''
def m(ea):
    if ea==b'\0'*6: return 'zero'
    if ea==b'\xff'*6: return 'bcast'
    if ea==bytes.fromhex('622232'+'38ea2a'): return 'ART-BSSID'
    if ea[0]&1: return 'mcast'
    return macs.setdefault(ea,'mac%d'%len(macs))
while o+4<=end:
    i,l=struct.unpack_from('<HH',b,o); d=b[o+4:o+4+l]
    if i==2: print('\nidx %3d'%struct.unpack_from('<H',d)[0],end='')
    elif i==3: print(' attr=%#06x ea=%s'%(struct.unpack_from('<H',d)[0],m(d[2:8])),end='')
    elif i==4: print(' aft=%s'%d.hex(),end='')
    elif i==5: print(' fft mng=%#06x ctl=%#06x data=%#06x ext=%#06x'%struct.unpack_from('<HHHH',d),end='')
    elif i==6: print(' info=%#06x'%struct.unpack_from('<H',d)[0],end='')
    else: print(' x%d:%s'%(i,d.hex()),end='')
    o+=4+((l+3)&~3)
print()
