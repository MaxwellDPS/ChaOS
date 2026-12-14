import sys,re,bisect
syms=[]
for l in open('fw_bcmdhd.map_4390_b1'):
    p=l.split()
    if len(p)==3: syms.append((int(p[0],16),p[2]))
d={}
for a,n in sorted(syms):
    if a not in d or d[a].endswith('bcmromfn') or d[a].startswith('__'): d[a]=n
s=int(sys.argv[1],16); e=int(sys.argv[2],16)
for l in open('all.dis'):
    m=re.match(r'^\s*([0-9a-f]+):',l)
    if not m: continue
    a=int(m.group(1),16)
    if a<s: continue
    if a>=e: break
    o=l.rstrip()
    mm=re.search(r'\b(bl|b\.w|blx|b)\s+0x([0-9a-f]+)',l)
    if mm and int(mm.group(2),16) in d: o+='   <'+d[int(mm.group(2),16)]+'>'
    print(o)
