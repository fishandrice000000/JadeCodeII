"""配置 CLI 的隐藏检查。"""


def inputs(program, data):
    base = program.json_file(data / "base.json", {
        "logging": {"writers": ["file"], "enabled": True, "level": "info"},
        "limits": {"retries": 3, "timeout": 19},
    })
    overlay = program.json_file(data / "overlays/edge.json", {
        "logging": {"writers": ["stdout"], "level": "debug"},
        "limits": {"timeout": 7},
    })
    return base, overlay


def resolve(program, data, profile, *options):
    base, overlay = inputs(program, data)
    return program.call("-m", "config_tool", "resolve", "--base", base, "--overlay", overlay,
                        "--profile", profile, *options)


def merge(profile, writers):
    def check(program, data):
        result = resolve(program, data, profile)
        assert result == {
            "logging": {"writers": writers, "enabled": True, "level": "debug"},
            "limits": {"retries": 3, "timeout": 7},
        }, result
    return check


def overrides(program, data):
    result = resolve(program, data, "prod", "--set", "logging.enabled=false",
                     "--set", "limits.retries=0", "--set", "logging.level=null",
                     "--set", 'logging.writers=["audit"]')
    assert result == {"logging": {"writers": ["audit"], "enabled": False, "level": None},
                      "limits": {"retries": 0, "timeout": 7}}, result


def explain(program, data):
    base, overlay = inputs(program, data)
    args = ("-m", "config_tool", "explain", "--base", base, "--overlay", overlay, "--profile", "prod")
    assert program.call(*args, "--key", "logging.writers") == {"value": ["stdout"], "source": "overlay"}
    assert program.call(*args, "--key", "limits.retries", "--set", "limits.retries=0") == {
        "value": 0, "source": "cli"}
    assert program.call(*args, "--key", "logging.enabled") == {"value": True, "source": "base"}
    program.call(*args, "--key", "limits.unknown", exit_code=2)


def batch(program, data):
    base, _ = inputs(program, data)
    program.json_file(data / "overlays/office.json", {"logging": {"writers": ["remote"]}})
    report = program.call("-m", "config_tool", "batch", "--base", base,
                          "--overlay-dir", program.path(data / "overlays"), "--profile", "prod",
                          "--set", "limits.retries=0")
    assert sorted(report) == ["edge", "office"], report
    assert report["edge"]["logging"]["writers"] == ["stdout"], report
    assert report["office"]["logging"]["writers"] == ["remote"], report
    assert all(item["limits"]["retries"] == 0 for item in report.values()), report


def checks(checkpoint):
    writers = ["file", "stdout"] if checkpoint == "2" else ["stdout"]
    suite = [("production-list", merge("prod", writers)), ("development-list", merge("dev", ["file", "stdout"])),
             ("explicit-overrides", overrides)]
    if checkpoint in {"4", "final"}:
        suite.append(("explain-source", explain))
    if checkpoint == "final":
        suite.append(("batch-uses-current-rules", batch))
    return suite
