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


async def _enter(gate, model, log, name, hold):
    async with gate.slot(model):
        log.append(name)
        await hold.wait()


@pytest.mark.anyio
async def test_waiting_other_model_is_not_starved_by_same_model_arrivals():
    gate = ModelGate(per_model=2)
    log, hold = [], asyncio.Event()
    first = asyncio.create_task(_enter(gate, "a", log, "a1", hold))
    await asyncio.sleep(0.01)
    # b queues; an "a" slot is still free but a2 must not jump the queue
    b = asyncio.create_task(_enter(gate, "b", log, "b", hold))
    await asyncio.sleep(0.01)
    a2 = asyncio.create_task(_enter(gate, "a", log, "a2", hold))
    await asyncio.sleep(0.01)
    assert log == ["a1"]
    hold.set()
    await asyncio.gather(first, b, a2)
    assert log.index("b") < log.index("a2")


@pytest.mark.anyio
async def test_double_cancel_inside_slot_does_not_wedge_the_gate():
    gate = ModelGate(per_model=1)
    inside = asyncio.Event()

    async def holder():
        async with gate.slot("a"):
            inside.set()
            await asyncio.sleep(10)

    task = asyncio.create_task(holder())
    await inside.wait()
    task.cancel()
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    assert gate.busy_model is None
    async with asyncio.timeout(1):
        async with gate.slot("b"):
            assert gate.busy_model == "b"


@pytest.mark.anyio
async def test_cancelled_queued_waiter_is_skipped():
    gate = ModelGate(per_model=1)
    log, hold = [], asyncio.Event()
    holder = asyncio.create_task(_enter(gate, "a", log, "a", hold))
    await asyncio.sleep(0.01)
    first = asyncio.create_task(_enter(gate, "b", log, "b1", hold))
    second = asyncio.create_task(_enter(gate, "c", log, "c", hold))
    await asyncio.sleep(0.01)
    first.cancel()
    await asyncio.sleep(0)
    hold.set()
    await asyncio.wait_for(asyncio.gather(holder, second), 1)
    assert log == ["a", "c"]
    assert gate.busy_model is None


@pytest.mark.anyio
async def test_cancelled_head_waiter_does_not_block_a_free_slot():
    gate = ModelGate(per_model=2)
    log, hold = [], asyncio.Event()
    holder = asyncio.create_task(_enter(gate, "a", log, "a1", hold))
    await asyncio.sleep(0.01)
    other = asyncio.create_task(_enter(gate, "b", log, "b", hold))
    await asyncio.sleep(0.01)
    other.cancel()
    await asyncio.sleep(0)
    async with asyncio.timeout(1):
        late = asyncio.create_task(_enter(gate, "a", log, "a2", hold))
        while "a2" not in log:
            await asyncio.sleep(0.01)
    hold.set()
    await asyncio.gather(holder, late)


@pytest.mark.anyio
async def test_free_for_says_whether_a_slot_would_be_granted_at_once():
    gate = ModelGate(per_model=1)
    assert gate.free_for("a") and gate.free_for("b")
    async with gate.slot("a"):
        assert not gate.free_for("a") and not gate.free_for("b")
        waiter = asyncio.create_task(gate.slot("a").__aenter__())
        await asyncio.sleep(0.01)
    await waiter
    assert not gate.free_for("a")  # the waiter was admitted and holds the slot
