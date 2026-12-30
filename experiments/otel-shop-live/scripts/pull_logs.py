"""Gather one CSV that every job printed in its log: pull_logs.py LOGDIR name.csv OUT.csv"""
import sys,glob,re
d,name,out=sys.argv[1:4]; head=None; rows=[]
for f in sorted(glob.glob(d+"/*.log")):
    on=False
    for l in open(f,encoding="utf-8",errors="replace"):
        l=re.sub(r"^\ufeff?\S+Z ","",l.rstrip("\n"))
        if l=="--- "+name: on=True; first=True; continue
        if l=="--- end": on=False
        if on:
            if first: head=l; first=False
            else: rows.append(l)
open(out,"w").write("\n".join([head]+rows)+"\n"); print(out,len(rows))
