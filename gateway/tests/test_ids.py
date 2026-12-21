import pytest
import time

from sisyphos_gateway.ids import ALPHABET, new_id


def test_new_id_shape():
    value = new_id()
    assert len(value) == 26
    assert set(value) <= set(ALPHABET)


def test_new_id_sorts_by_time():
    first = new_id()
    time.sleep(0.002)
    assert new_id() > first


def test_new_id_is_unique():
    assert len({new_id() for _ in range(1000)}) == 1000


@pytest.fixture(autouse=True)
def isolated_counter(monkeypatch):
    """The monotonic state is process-wide: keep fixed test clocks from leaking into other tests' ids."""
    from sisyphos_gateway import ids
    monkeypatch.setattr(ids, "_last", 0)


def test_ids_made_in_the_same_millisecond_sort_in_creation_order():
    made = [new_id(now_ms=1_800_000_000_000) for _ in range(200)]
    assert made == sorted(made) and len(set(made)) == 200


def test_a_clock_step_back_does_not_break_the_order():
    later = new_id(now_ms=1_900_000_000_000)
    earlier_clock = new_id(now_ms=1_899_999_999_000)
    assert earlier_clock > later
