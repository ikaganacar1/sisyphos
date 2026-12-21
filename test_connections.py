import httpx,asyncio
async def main():
 async with httpx.AsyncClient(base_url="http://127.0.0.1:18435",limits=httpx.Limits(max_connections=130),timeout=5) as c:
  async def open_feed():
   return await c.send(c.build_request("GET","/api/inflight"),stream=True)
  feeds=await asyncio.gather(*(open_feed() for i in range(100)))
  print("events",sum(f.status_code==200 for f in feeds))
  for path in ["/api/status","/v1/models","/health"]:
   try:
    r=await c.get(path,timeout=1)
    print(path,r.status_code,r.elapsed)
   except httpx.TimeoutException:print(path,"timeout")
  await asyncio.gather(*(f.aclose() for f in feeds))
asyncio.run(main())
