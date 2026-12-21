from profiles import *
from concurrent.futures import ThreadPoolExecutor
def wave(name,width,num,sz):
 start=time.monotonic()
 with ThreadPoolExecutor(width) as pool:
  results=list(pool.map(lambda i:chat(name,i+1,sz,512),range(num)))
 report(('wave',name,width,num,sz,round(time.monotonic()-start,2),sum(r[-1] for r in results)))
 if not all(r[-1] for r in results): report("Check failed responses")
def snapshot(name):
 subprocess.run(['bash','probe.sh',name],check=True)
 subprocess.run(['cp',name+'-live.log',name+'-verified.log'])
def unload(name):
 wait_idle()
 request(PANEL,'/api/models/unload',{'model':'muse-'+name},timeout=120)
 time.sleep(3)
 report(request(ROUTER,'/running')['running']==[])
 subprocess.run(['nvidia-smi','--query-compute-apps=pid,name,used_memory','--format=csv'])
if __name__=='__main__':
 for name in sys.argv[1:]:
  if name!='agent':assert chat(name)[-1]
  snapshot(name)
  from tooltest import tooltest
  tooltest(name)
  wave(name,profiles[name][2],profiles[name][2]*2,1024)
  r=chat(name,50,{'agent':32768,'fast':64600,'throughput':32000}[name])
  if name=='agent' and r[-1]:chat(name,55,261000)
  if name=='throughput':wave(name,16,64,3840)
  assert chat(name,60)[-1]
  snapshot(name)
  unload(name)
