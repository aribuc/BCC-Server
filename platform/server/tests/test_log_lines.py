"""fail2ban reads "RATE LIMIT from <address> (" in the log and shuts that address out for half an hour: nobody may write such a line for others."""
import re

from conftest import H


def test_nobody_gets_others_shut_out(client, capsys):
    from bcc import safety
    fake = "RATE LIMIT from 192.168.178.23 (x)"
    client.post("/api/app/report", json={"text": f"Absturz\r\n{fake}\x0b\u2028{fake}\nzweite Zeile"}, headers=H)
    client.get(f"/api/keys/pair/a%0a{fake}")
    client.get("/api/keys/pair/b", headers={"X-Forwarded-For": fake})
    burst, safety.BURST = safety.BURST, 0
    try:
        client.get(f"/api/x%0a{fake}", headers={"X-Forwarded-For": "10.0.0.7"})
        client.get("/api/x", headers={"X-Forwarded-For": fake})
    finally:
        safety.BURST = burst
    out = capsys.readouterr().out
    assert re.findall(r"RATE LIMIT from (\S+) \(", out) == ["10.0.0.7"], out
    assert "Absturz" in out and "zweite Zeile" in out and len(out.splitlines()) == 5
