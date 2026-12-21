from finish import *
from ruamel.yaml import YAML
import sys
alias='qwen3.8-27b'
current=request(PANEL,'/api/config')
before=YAML(typ='safe').load(current['text'])['models'][alias]
after=dict(before)
after['cmd']=before['cmd'].replace('--max-num-batched-tokens 8192','--max-num-batched-tokens 2048')
assert before!=after
publish(alias,after,before)
