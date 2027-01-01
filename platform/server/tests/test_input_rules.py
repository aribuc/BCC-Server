"""Rules for what comes from outside end with \\Z: "$" would let a line break at the end through ("anna\\n"), also to the root helper."""
import glob
import os
import re

ROOT = os.path.join(os.path.dirname(__file__), "..", "..")
FILES = [*glob.glob(f"{ROOT}/server/bcc/routes_*.py"), f"{ROOT}/server/bcc/auth.py", f"{ROOT}/helper/bcc-priv",
         *(f"{ROOT}/deploy/{f}" for f in ("bcc-app-publish", "bcc-dev", "bcc-dns-filter", "setup/plan.py"))]


def test_no_rule_lets_a_line_break_through():
    found, open_end = 0, []
    for path in FILES:
        with open(path, encoding="utf-8") as f:
            for n, line in enumerate(f, 1):
                if "p.stdout" in line:       # reads the output of a program
                    continue
                for rule in re.findall(r're\.(?:compile|match)\(r"(\^[^"]*)"', line):
                    found += 1
                    if not rule.endswith(r"\Z"):
                        open_end.append(f"{os.path.basename(path)}:{n} {rule}")
    assert found >= 25 and not open_end, open_end
