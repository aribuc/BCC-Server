"""bcc-api – one backend for the websites (Verwaltung, NAS, Fotos, Kalender) and the apps."""
import os
import threading
import time
from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.responses import JSONResponse

from . import config, db, push, routes_accounts, routes_admin, routes_alerts, routes_browser, routes_calendar, routes_deploy, routes_ha, routes_keys, routes_store, routes_vpn, safety, system, routes_edit


def _housekeeping(stop: threading.Event) -> None:
    """Hourly: drop expired sessions, empty old trash items."""
    while not stop.wait(5):
        try:
            now = int(time.time())
            db.conn().execute("DELETE FROM sessions WHERE (app = 'admin' AND (? - last_seen > ? OR ? - created_at > ?))"
                              f" OR (app IN ('nas', 'dev', 'pcsync', 'photos', 'alerts', 'calendar', 'browser') AND ? - last_seen > ? AND NOT {db.RINGS})",
                              (now, config.ADMIN_IDLE, now, config.ADMIN_MAX, now, config.NAS_IDLE))
        except Exception:  # noqa: BLE001
            pass
        try:
            routes_store.cleanup()       # encrypted store: trash 30 days, unfinished uploads 24 h
        except Exception:  # noqa: BLE001
            pass
        try:
            routes_calendar.purge()      # calendar trash: 30 days
        except Exception:  # noqa: BLE001
            pass
        stop.wait(3600)


@asynccontextmanager
async def lifespan(app: FastAPI):
    routes_calendar.conn()
    stop, sender = threading.Event(), push.sender
    threads = [threading.Thread(target=system.sampler, args=(stop,), daemon=True),
               threading.Thread(target=_housekeeping, args=(stop,), daemon=True),
               threading.Thread(target=sender.run, args=(stop,), daemon=True)]
    for t in threads:
        t.start()
    yield
    stop.set()
    sender.wake.set()           # it may sleep for a minute otherwise
    for t in threads:
        t.join(timeout=2)


app = FastAPI(title="BCC API", version="1.0", lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)


@app.exception_handler(FileNotFoundError)
async def nas_offline(request, exc: FileNotFoundError):
    """The USB SSD dropped out (bcc-nas-heal brings it back): a clear 503 instead of a 500 traceback."""
    path = str(exc.filename or "")
    roots = [r for r in (config.NAS_MOUNT, config.STORE, os.path.dirname(config.NAS_USERS)) if r]
    if any(path == r or path.startswith(r.rstrip("/") + "/") for r in roots):
        return JSONResponse({"detail": "Die NAS-Platte ist gerade nicht erreichbar. Sie wird automatisch wieder eingebunden – bitte in ein paar Minuten nochmal versuchen."}, status_code=503)
    raise exc

app.add_middleware(safety.RateLimit)
app.include_router(routes_admin.router)
app.include_router(routes_edit.router)
app.include_router(routes_accounts.router)
app.include_router(routes_calendar.router)
app.include_router(routes_alerts.router)
app.include_router(routes_ha.router)
app.include_router(routes_deploy.router)
app.include_router(routes_vpn.admin)
app.include_router(routes_vpn.router)
app.include_router(routes_keys.srp_router)
app.include_router(routes_keys.keys_router)
app.include_router(routes_store.router)
app.include_router(routes_browser.router)


@app.get("/api/health")
def health():
    return {"ok": True}
