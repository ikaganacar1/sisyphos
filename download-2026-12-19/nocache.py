from exercise import *
from profiles_final import setup
from recall import recall
from tooltest import tooltest
setup('agent')
assert chat('agent',88,0,512)[-1]
tooltest('agent')
wave('agent',2,4,384)
recall('agent',260800)
snapshot('agent')
unload('agent')
