from bcc import netconf


def test_read_net_conf(tmp_path):
    p = tmp_path / "net.conf"
    p.write_text("BCC_IFACE=eth0\nBCC_IP=10.0.0.5\nBCC_LAN=10.0.0.0/24\nBCC_GW=10.0.0.1\n")
    c = netconf._read(str(p))
    assert c["BCC_IP"] == "10.0.0.5" and c["BCC_LAN"] == "10.0.0.0/24"


def test_missing_file_means_first_server(tmp_path):
    assert netconf._read(str(tmp_path / "nope")) == {}


def test_share_prefix_is_unc():
    from bcc import routes_admin
    assert routes_admin.SHARE_PREFIX == "\\\\" + netconf.IP + "\\"
