import asyncio,sys,time,json
from pathlib import Path
sys.path.insert(0,str(Path(__file__).parent/'admin'))
from loading import Loading, Startup
s=Startup("muse-agent",{"cmd":"vllm serve"})
s.start=time.mktime(time.strptime("2026-12-21 16:43:42","%Y-%m-%d %H:%M:%S"))
for line in (Path(__file__).parent/"download-2026-12-19/agent-live.log").read_text().splitlines():
 s.line(line)
print([(e["text"],e["detail"]) for e in s.events])
assert any("5 / 5" in e['detail'] for e in s.events)
assert not any("1,472" in e["detail"] for e in s.events[:-5])
s.line('Out of memory --token=hidden')
assert 'hidden' not in json.dumps(s.view())
assert 'Bellek' in s.view()['stage']
async def run():
 t=Loading()
 t.update(None,[dict(model="X",state="starting",cmd="llama-server")])
 first=t.jobs["X"]
 first.line("offloaded 54/54 layers to GPU")
 assert "54 / 54" in first.events[-1]['detail']
 t.update(None,[dict(model="X",state="ready")])
 assert first.state=="ready"
 t.update(None,[dict(model="X",state="starting",cmd="vllm")])
 t.update(None,[])
 assert t.jobs['X'].state=="failed"
 t.jobs['X'].end-=31
 t.update(None,[])
 assert not t.jobs
asyncio.run(run())
