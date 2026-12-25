import logging

import app


def kept(method: str, status: int, path: str = "/api/status") -> bool:
    record = logging.LogRecord("uvicorn.access", logging.INFO, "", 0, '%s - "%s %s HTTP/%s" %d',
                               ("10.0.0.5:4000", method, path, "1.1", status), None)
    return bool(logging.getLogger("uvicorn.access").filter(record))


def test_the_polling_of_the_pages_is_not_logged():
    assert not kept("GET", 200) and not kept("GET", 304) and not kept("POST", 200, "/api/health-report")
    assert kept("POST", 503, "/api/health-report")


def test_actions_and_refusals_keep_their_line_with_the_address():
    # The panel has no login: these lines are the only record of who used it.
    assert kept("POST", 200) and kept("DELETE", 200) and kept("GET", 403) and kept("GET", 404) and kept("GET", 500)


def test_opening_the_panel_leaves_a_trace():
    assert kept("GET", 200, "/") and kept("GET", 200, "/?tab=chat") and not kept("GET", 200, "/assets/app.js")


def test_a_record_of_another_shape_is_kept():
    assert logging.getLogger("uvicorn.access").filter(logging.LogRecord("uvicorn.access", logging.INFO, "", 0, "x", None, None))
