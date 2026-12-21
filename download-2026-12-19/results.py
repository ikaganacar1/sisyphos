import ast,glob,csv
for f in ('exercise.log','validation.log','compare.log'):
 try: lines=open(f)
 except FileNotFoundError:continue
 for l in lines:
  if l[0:4]=='2026' and ('wave' in l or 'completion_tokens' in l or 'tool' in l or 'False' in l or 'BEGIN' in l):print(l[:230].strip())
rows=list(csv.reader(open('heat.csv'),skipinitialspace=True))
for i in ['0','1']:
 v=[r for r in rows if r[1]==i]
 print(i,max(int(r[2]) for r in v),max(int(r[4]) for r in v),set(r[-1] for r in v))
