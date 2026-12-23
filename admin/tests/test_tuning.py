import json

ADMIN = {"X-Llama-Swap-Admin": "1"}
THREE = """\
models:
  alpha:
    cmd: /usr/bin/llama-server --model /m/alpha.gguf --port ${PORT}
  beta:
    cmd: /usr/bin/llama-server --model /m/beta.gguf --port ${PORT}
  gamma:
    cmd: /usr/bin/llama-server --model /m/gamma.gguf --port ${PORT}
selectors:
  alpha-pool:
    targets: [alpha, beta]
    metadata:
      sisyphos_round_robin: 1
"""


def tune(panel, model, values):
    response = panel.put("/api/tuning", headers=ADMIN, json={"model": model, "values": values})
    assert response.status_code == 200, response.text


def tuning(panel, model):
    return panel.get("/api/tuning", params={"model": model}).json()


def change(panel, action, payload):
    revision = panel.get("/api/config").json()["revision"]
    response = panel.put("/api/config", headers=ADMIN, json={"revision": revision, "action": action, "payload": payload})
    assert response.status_code == 200, response.text
    return response.json()


def test_rename_moves_the_tuning(panel):
    panel.module.CONFIG.write_text(THREE)
    tune(panel, "gamma", {"temperature": 0.3})
    change(panel, "model_yaml", {"old": "gamma", "name": "gamma2", "yaml": "cmd: /usr/bin/llama-server --model /m/g.gguf --port ${PORT}\n"})
    assert tuning(panel, "gamma2") == {"temperature": 0.3}
    assert tuning(panel, "gamma") == {}


def test_delete_removes_the_tuning_so_a_reused_name_starts_clean(panel):
    panel.module.CONFIG.write_text(THREE)
    tune(panel, "gamma", {"top_k": 5})
    change(panel, "delete", {"old": "gamma"})
    change(panel, "model_yaml", {"name": "gamma", "yaml": "cmd: /usr/bin/llama-server --model /m/g.gguf --port ${PORT}\n"})
    assert tuning(panel, "gamma") == {}


def test_a_model_taken_out_of_the_whole_file_takes_its_tuning_along(panel):
    panel.module.CONFIG.write_text(THREE)
    tune(panel, "gamma", {"top_k": 5})
    tune(panel, "beta", {"top_k": 7})
    change(panel, "raw", {"text": THREE.replace("  gamma:", "  delta:")})
    change(panel, "raw", {"text": THREE})
    assert tuning(panel, "gamma") == {} and tuning(panel, "beta") == {"top_k": 7}


def test_a_rename_replaces_the_tuning_an_earlier_model_of_that_name_left(panel):
    panel.module.CONFIG.write_text(THREE)
    tune(panel, "beta", {"top_k": 7})
    tune(panel, "gamma", {"top_k": 5})
    panel.module.CONFIG.write_text("models:\n  gamma:\n    cmd: /usr/bin/llama-server --model /m/g.gguf --port ${PORT}\n")
    change(panel, "model_yaml", {"old": "gamma", "name": "beta", "yaml": "cmd: /usr/bin/llama-server --model /m/g.gguf --port ${PORT}\n"})
    assert tuning(panel, "beta") == {"top_k": 5}


def test_config_view_marks_models_with_live_tuning(panel):
    panel.module.CONFIG.write_text(THREE)
    tune(panel, "gamma", {"top_p": 0.5})
    models = {row["name"]: row for row in panel.get("/api/config").json()["models"]}
    assert models["gamma"]["tuned"] is True
    assert models["alpha"]["tuned"] is False
    view = change(panel, "globals", {"ttl": 5, "healthCheckTimeout": 300})
    assert {row["name"]: row["tuned"] for row in view["models"]}["gamma"] is True


def test_tuning_applies_to_the_model_a_selector_picks(panel):
    panel.module.CONFIG.write_text(THREE)
    tune(panel, "alpha", {"temperature": 0.1})
    for _ in range(2):
        panel.post("/v1/chat/completions", json={"model": "alpha-pool", "messages": [], "temperature": 1.5})
    sent = [json.loads(body) for method, path, _, body in panel.fake.requests if method == "POST"]
    assert [row["model"] for row in sent] == ["alpha", "beta"]
    assert sent[0]["temperature"] == 0.1
    assert sent[1]["temperature"] == 1.5
