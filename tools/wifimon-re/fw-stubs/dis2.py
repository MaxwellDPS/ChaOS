import sys,re,bisect
syms=[]
for l in open('fw_bcmdhd.map_4390_b1'):
    p=l.split()
    if len(p)==3: syms.append((int(p[0],16),p[2]))
d={}
for a,n in syms: d.setdefault(a,n)
code=sorted(a for a,n in syms)
name=sys.argv[1]
start=[a for a,n in syms if n==name][0]
i=bisect.bisect_right(code,start); end=code[i] if i<len(code) else start+0x400
if len(sys.argv)>2: end=start+int(sys.argv[2],16)
out=[]
for l in open('full.dis'):
    m=re.match(r'^\s*([0-9a-f]+):',l)
    if not m: continue
    a=int(m.group(1),16)
    if a<start: continue
    if a>=end: break
    s=l.rstrip()
    mm=re.search(r'\b(bl|b\.w|blx|b)\s+0x([0-9a-f]+)',l)
    if mm and int(mm.group(2),16) in d: s+='   <'+d[int(mm.group(2),16)]+'>'
    print(s)
