import logging

POOL_BODY = {"model": "alpha-pool", "messages": []}


def forwarded_models(fake):
    import json
    return [json.loads(body)["model"] for method, path, _, body in fake.requests
            if method == "POST" and path == "/v1/chat/completions"]


def test_pool_rotates_while_config_is_valid(panel):
    for _ in range(2):
        assert panel.post("/v1/chat/completions", json=POOL_BODY).status_code == 200
    assert forwarded_models(panel.fake) == ["alpha", "beta"]


def test_invalid_yaml_keeps_last_good_pool_and_logs_once(panel, caplog):
    assert panel.post("/v1/chat/completions", json=POOL_BODY).status_code == 200
    panel.module.CONFIG.write_text("models: [unclosed\n  - : :")
    with caplog.at_level(logging.WARNING):
        for _ in range(3):
            assert panel.post("/v1/chat/completions", json=POOL_BODY).status_code == 200
    # Still rotating over the old pool, never a 500.
    assert forwarded_models(panel.fake) == ["alpha", "beta", "alpha", "beta"]
    assert len([r for r in caplog.records if "pool settings" in r.getMessage()]) == 1


def test_missing_config_keeps_last_good_pool(panel):
    assert panel.post("/v1/chat/completions", json=POOL_BODY).status_code == 200
    panel.module.CONFIG.unlink()
    assert panel.post("/v1/chat/completions", json=POOL_BODY).status_code == 200
    assert forwarded_models(panel.fake) == ["alpha", "beta"]


def test_valid_file_is_picked_up_again(panel):
    panel.post("/v1/chat/completions", json=POOL_BODY)
    panel.module.CONFIG.write_text("not: [valid")
    panel.post("/v1/chat/completions", json=POOL_BODY)
    panel.module.CONFIG.write_text("models:\n  gamma: {cmd: x}\n  delta: {cmd: y}\nselectors:\n  g-pool:\n"
                                   "    targets: [gamma, delta]\n    metadata: {sisyphos_round_robin: 1}\n")
    panel.fake.requests.clear()
    panel.post("/v1/chat/completions", json={"model": "g-pool", "messages": []})
    assert forwarded_models(panel.fake) == ["gamma"]


def test_never_good_serves_without_pools(panel):
    panel.module.CONFIG.write_text("not: [valid")
    panel.module.app.state.pool_signature = None
    panel.module.app.state.inference_pools = {}
    response = panel.post("/v1/chat/completions", json=POOL_BODY)
    assert response.status_code == 200
    assert forwarded_models(panel.fake) == ["alpha-pool"]
