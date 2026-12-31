from bcc import system


def _fake_rapl(tmp_path, monkeypatch, energy, rng=1_000_000_000):
    d = tmp_path / "rapl"
    d.mkdir(exist_ok=True)
    (d / "energy_uj").write_text(str(energy))
    (d / "max_energy_range_uj").write_text(str(rng))
    monkeypatch.setattr(system, "RAPL", str(d))
    return d


def test_power_watts_and_wraparound(tmp_path, monkeypatch):
    system.POWER.update({"watts": None, "energy_today_wh": 0.0, "day": None})
    d = _fake_rapl(tmp_path, monkeypatch, 1_000_000)
    p = system._power_step(None, 100.0)
    (d / "energy_uj").write_text(str(1_000_000 + 25_000_000))   # 25 J in 10 s = 2.5 W
    p = system._power_step(p, 110.0)
    assert system.POWER["watts"] == 2.5
    (d / "energy_uj").write_text(str(5_000_000))               # wrapped: 1e9 - 26e6 + 5e6 = 979 J
    system._power_step(p, 120.0)
    assert system.POWER["watts"] == 97.9


def test_power_unavailable(tmp_path, monkeypatch):
    monkeypatch.setattr(system, "RAPL", str(tmp_path / "missing"))
    assert system._power_step(None, 1.0) is None
    assert system.POWER["watts"] is None
