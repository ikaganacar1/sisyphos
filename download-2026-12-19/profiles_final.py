from finish import *
from ruamel.yaml import YAML
import sys
profiles={'agent':(2,262144,2,4096,.88),'fast':(1,65536,4,2048,.95),'throughput':(2,32768,16,4096,.88)}
def setup(name,eager=False):
 tp,ctx,seq,batch,mem=profiles[name]
 alias='muse-'+name
 old='muse-glimmer-1.5-30b-tp'+str(tp)
 models=YAML(typ='safe').load(request(PANEL,'/api/config')['text'])['models']
 entry=dict(models[old]); cmd=entry['cmd'];args=shlex.split(cmd)
 for key,val in [('served-model-name',alias),('max-model-len',ctx),('max-num-seqs',seq),('max-num-batched-tokens',batch),('gpu-memory-utilization',mem)]:args[args.index('--'+key)+1]=str(val)
 if not eager: args.remove('--enforce-eager')
 args+=['--no-enable-prefix-caching' if name=="agent" else '--enable-prefix-caching','--enable-per-request-metrics']
 entry.update(cmd=shlex.join(args),description=f'Muse Glimmer 1.5 · {name.title()} · TP{tp} · {ctx} tokens · {seq} seq',concurrencyLimit=seq)
 if alias in models and models[alias]==entry:return
 if alias in models:assert models[alias]['description'].startswith('Muse Glimmer 1.5 · ')
 publish(alias,entry,models.get(alias))
 wait_published(alias)
def chat(name,i=0,count=0,limit=128):
 start=time.monotonic()
 body=dict(model='muse-'+name,messages=[dict(role='user',content=f'The reference number is {87651+i}. '+(' blue'*count)+' What is the reference number? Respond only with the digits.')],temperature=0,max_tokens=limit)
 try:r=request(PANEL,'/v1/chat/completions',body,timeout=850)
 except HTTPError as e:report(e.read()[:300]);raise
 ans=r['choices'][0]['message'].get('content') or ''
 result=[round(time.monotonic()-start,3),r['usage']['prompt_tokens'],r['usage']['completion_tokens'],ans[:80],str(87651+i) in ans]
 report((name,i,result))
 return result
if __name__=='__main__':
 for n in sys.argv[1:]:setup(n.strip('+'),n.endswith('+'))
 chat(sys.argv[1].strip('+'))
