from exercise import *
from recall import recall
from tooltest import tooltest
for name in sys.argv[1:]:
 report('BEGIN '+name)
 r=chat(name,0,0,512)
 snapshot(name)
 tooltest(name)
 if name=='agent':
  for count in [31200,64200,129000,196000,260800]:recall(name,count)
 else:
  wave(name,profiles[name][2],profiles[name][2]*2,384)
  recall(name,64200 if name=='fast' else 31200)
  if name=='throughput': wave(name,16,32,3840)
 assert chat(name,60,0,512)[-1]
 snapshot(name)
 unload(name)
