import asyncio
import time

from loading import Loading


def starting(tracker, name="X"):
    tracker.update(None, [dict(model=name, state="starting", cmd="llama-server")])
    return tracker.jobs[name]


def test_vanishing_without_a_stop_is_a_failure():
    async def scenario():
        tracker = Loading()
        job = starting(tracker)
        tracker.update(None, [])
        return job
    job = asyncio.run(scenario())
    assert job.state == "failed"
    assert job.view()["stage"] == "Başlatma başarısız"


def test_a_requested_stop_is_not_a_failure():
    async def scenario():
        tracker = Loading()
        job = starting(tracker)
        tracker.expect_stop()
        tracker.update(None, [])
        return job
    job = asyncio.run(scenario())
    assert job.state == "stopped"
    assert job.view()["stage"] == "Yükleme durduruldu"


def test_a_stop_for_one_model_leaves_the_other_alone():
    async def scenario():
        tracker = Loading()
        tracker.update(None, [dict(model=name, state="starting", cmd="llama-server") for name in "XY"])
        first, second = tracker.jobs["X"], tracker.jobs["Y"]
        tracker.expect_stop("X")
        tracker.update(None, [])
        return first, second
    first, second = asyncio.run(scenario())
    assert (first.state, second.state) == ("stopped", "failed")


def test_an_old_stop_request_does_not_excuse_a_later_start():
    async def scenario():
        tracker = Loading()
        tracker.expect_stop()
        time.sleep(0.01)
        job = starting(tracker)
        tracker.update(None, [])
        return job
    assert asyncio.run(scenario()).state == "failed"
