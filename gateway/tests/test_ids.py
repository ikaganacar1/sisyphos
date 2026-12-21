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
