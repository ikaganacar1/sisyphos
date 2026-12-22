import pytest

ADMIN = {"X-Llama-Swap-Admin": "1"}


def put(panel, action, payload, text=None):
    revision = panel.get("/api/config").json()["revision"]
    return panel.put("/api/config", headers=ADMIN, json={"revision": revision, "action": action, "payload": payload})


def test_delete_of_a_selector_target_names_the_selector_in_turkish(panel):
    before = panel.module.CONFIG.read_text()
    response = put(panel, "delete", {"old": "alpha"})
    assert response.status_code == 422
    detail = response.json()["detail"]
    assert "alpha-pool" in detail and "alpha" in detail
    assert "seçici" in detail
    assert "selectors" not in detail
    assert panel.module.CONFIG.read_text() == before


def test_rename_of_a_selector_target_is_refused_the_same_way(panel):
    response = put(panel, "model_yaml", {"old": "beta", "name": "beta2", "yaml": "cmd: /usr/bin/llama-server --port ${PORT}\n"})
    assert response.status_code == 422
    assert "alpha-pool" in response.json()["detail"]


def test_editing_a_selector_target_without_renaming_still_works(panel):
    response = put(panel, "model_yaml", {"old": "beta", "name": "beta", "yaml": "cmd: /usr/bin/llama-server --port ${PORT}\n"})
    assert response.status_code == 200


def test_non_text_env_item_is_refused_and_never_written(panel):
    before = panel.module.CONFIG.read_text()
    text = before.replace("  beta:\n", "  beta:\n    env:\n      - {nested: map}\n", 1)
    response = put(panel, "raw", {"text": text})
    assert response.status_code == 422
    assert panel.module.CONFIG.read_text() == before
    assert panel.get("/api/config").status_code == 200


def test_hand_edited_non_text_env_is_reported_not_a_500(panel):
    text = panel.module.CONFIG.read_text().replace("  beta:\n", "  beta:\n    env:\n      - 5\n", 1)
    panel.module.CONFIG.write_text(text)
    response = panel.get("/api/config")
    assert response.status_code == 503
    assert "env" in response.json()["detail"].lower() or "sequence item" in response.json()["detail"]
