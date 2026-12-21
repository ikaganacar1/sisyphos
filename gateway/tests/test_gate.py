import asyncio

import pytest

from sisyphos_gateway.gate import ModelGate


@pytest.mark.anyio
async def test_same_model_shares_slots_and_other_model_waits():
    gate = ModelGate(per_model=2)
    order = []
    release = asyncio.Event()

    async def worker(model, name):
        async with gate.slot(model):
            order.append(("in", name))
            await release.wait()
            order.append(("out", name))

    tasks = [asyncio.create_task(worker(model, name))
             for model, name in (("a", 1), ("a", 2), ("a", 3), ("b", 4))]
    await asyncio.sleep(0.01)
    assert order == [("in", 1), ("in", 2)]
    assert gate.busy_model == "a"
    release.set()
    await asyncio.gather(*tasks)
    assert gate.busy_model is None
    entered_b = order.index(("in", 4))
    assert all(order.index(("out", n)) < entered_b for n in (1, 2, 3))


@pytest.mark.anyio
async def test_cancelled_waiter_does_not_leak_a_slot():
    gate = ModelGate(per_model=1)
    async with gate.slot("a"):
        waiter = asyncio.create_task(gate.slot("b").__aenter__())
        await asyncio.sleep(0.01)
        waiter.cancel()
        with pytest.raises(asyncio.CancelledError):
            await waiter
    async with gate.slot("b"):
        pass
