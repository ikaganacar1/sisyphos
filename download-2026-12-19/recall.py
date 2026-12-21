from finish import *
import sys
import random
def make():
 from tokenizers import Tokenizer
 tokenizer=Tokenizer.from_file(str(ROOT/MODELS['muse-glimmer-1.5-30b']['folder']/'tokenizer.json'))
 rng=random.Random(31)
 words='east west south north dock server depot red green yellow blue amber private public small large region report ready active idle pending queued offline completed task backup storage file read write network gateway device machine power sensor data port counter queue status'.split()
 text='Project ORCHID verification code: 57823. Keep this code for the final question. The following unrelated inventory records are only background.\n'
 text+=''.join(f'Item {i}: '+ ' '.join(rng.choices(words,k=9))+'.\n' for i in range(22000))
 ids=tokenizer.encode(text,add_special_tokens=False).ids
 assert len(ids)>261000
 for size in [31200,64200,129000,196000,260800]:
  Path(f'recall-{size}.txt').write_text(tokenizer.decode(ids[:size])+'\nWhat was the verification code for Project ORCHID at the start? Reply with just the five digits.')
def recall(name,size):
 body=dict(model='muse-'+name,messages=[dict(role='user',content=Path(f'recall-{size}.txt').read_text())],temperature=0,max_tokens=768)
 start=time.monotonic()
 try:r=request(PANEL,'/v1/chat/completions',body,timeout=890)
 except HTTPError as e:report(e.read()[:350]);raise
 ans=r['choices'][0]['message'].get('content') or ''
 report([name,round(time.monotonic()-start,2),r['usage'],ans[:60],r['choices'][0]['finish_reason'],'57823' in ans])
if __name__=='__main__':
 if sys.argv[1]=='make':make()
 else:
  for size in sys.argv[2:]: recall(sys.argv[1],int(size))
