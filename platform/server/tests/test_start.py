"""Start and end of the service: several threads open the database at the same moment, and none of them stays behind."""
import threading
import time


def test_many_threads_open_a_new_database_at_once(tmp_path, monkeypatch):
    """Seen on the server: "duplicate column name", because two threads added the same column."""
    from bcc import config, routes_calendar, routes_store
    for n in range(12):
        monkeypatch.setattr(config, "DB_PATH", str(tmp_path / f"{n}.db"))
        wrong, go = [], threading.Barrier(8)

        def run():
            go.wait()
            try:
                routes_store.conn().execute("SELECT src FROM nodes").fetchall()
                routes_calendar.conn().execute("SELECT seq FROM cal_members").fetchall()
            except Exception as e:  # noqa: BLE001
                wrong.append(e)
        threads = [threading.Thread(target=run) for _ in range(8)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        assert not wrong


def test_no_thread_outlives_the_service(env):
    from fastapi.testclient import TestClient
    from bcc.main import app
    before, start = set(threading.enumerate()), time.monotonic()
    with TestClient(app, base_url="https://testserver") as c:
        assert c.get("/api/health").status_code == 200
    assert not [t for t in threading.enumerate() if t not in before and t.is_alive()]
    assert time.monotonic() - start < 5
