from exercise import *
from recall import recall
from tooltest import tooltest
if sys.argv[1]=='safe':
 profiles['agent']=(2,131072,2,4096,.88)
 setup('agent')
 assert chat('agent',88,0,512)[-1]
 tooltest('agent')
 wave('agent',2,4,384)
 recall('agent',129000)
else:
 recall('agent',196000)
snapshot('agent')
subprocess.run(['cp','agent-verified.log','agent-'+sys.argv[1]+'.log'])
unload('agent')
