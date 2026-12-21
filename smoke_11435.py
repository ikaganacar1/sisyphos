import httpx,asyncio,time,sys
async def main():
 async with httpx.AsyncClient(base_url='http://127.0.0.1:11435',timeout=360,trust_env=False) as c:
  model=sys.argv[1]
  async def one(i):
   t=time.monotonic()
   r=await c.post('/v1/chat/completions',json=dict(model=model,messages=[dict(role='user',content=f'Answer with a number only. What is {i}+2?')],max_tokens=128,temperature=0,chat_template_kwargs={'enable_thinking':False}))
   if r.status_code!=200:print(r.status_code,r.text[:240]);r.raise_for_status()
   ans=r.json()['choices'][0]['message']['content']
   print(i,r.status_code,round(time.monotonic()-t,3),repr(ans)[:60])
   assert ans and str(i+2) in ans
  await one(0)
  if '4B-Q8' in model:
   for i in range(1,11):await one(i)
   await asyncio.gather(*(one(i) for i in range(11,23)))
   r=await c.post('/v1/chat/completions',json=dict(model=model,messages=[dict(role='user',content='Say hello')],stream=True,max_tokens=20))
   assert r.status_code==200 and 'data: [DONE]' in r.text and '"content":' in r.text
   print('SSE OK')
  r=await c.post('/api/models/unload',headers={'X-Llama-Swap-Admin':'1'},json={'model':model})
  print('unload',r.status_code)
asyncio.run(main())
