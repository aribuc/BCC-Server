"""This server's address in the home network. deploy/net.sh finds it from the default route and saves it in
/etc/bcc/net.conf (BCC_IP=..., BCC_LAN=...). Defaults: the first BCC server."""
import ipaddress

NET_CONF = "/etc/bcc/net.conf"


def _read(path: str = NET_CONF) -> dict:
    out = {}
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                k, sep, v = line.strip().partition("=")
                if sep:
                    out[k] = v.strip().strip('"')
    except OSError:
        pass
    return out


_conf = _read()
IP: str = _conf.get("BCC_IP") or "192.168.178.89"
try:
    LAN = ipaddress.ip_network(_conf.get("BCC_LAN") or "192.168.178.0/24", strict=False)
except ValueError:
    LAN = ipaddress.ip_network("192.168.178.0/24")
