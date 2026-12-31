"""Writes vectors.json from channel.py (only when the format changes on purpose): python3 make_vectors.py"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import channel  # noqa: E402

CODE, SALT = "7K3QXB0ZM4T1W9HD", bytes(range(16))
keys = channel.derive(CODE, SALT)
messages = []
for i, (direction, path, text) in enumerate([
        ("C", "/api/state", ""), ("C", "/api/state", "{}"), ("S", "/api/state", '{"text":"Schön, dass du da bist – los geht’s"}'),
        ("C", "/api/plan", "x" * 31), ("C", "/api/plan", "y" * 32), ("S", "/api/plan", "z" * 33), ("C", "/api/start", "Ä" * 700)]):
    nonce = bytes((17 * i + j) % 256 for j in range(16))
    bound = bytes(range(100, 116)) if direction == "S" else b""
    messages.append({"direction": direction, "path": path, "text": text, "nonce": nonce.hex(), "bound": bound.hex(),
                     "sealed": channel.seal(keys, direction.encode(), path, text.encode(), bound, nonce).hex()})
json.dump({"code": CODE, "typed": " 7k3q-xbOz m4tI-w9hd ", "salt": SALT.hex(), "enc": keys[0].hex(), "mac": keys[1].hex(), "messages": messages},
          open(os.path.join(HERE, "vectors.json"), "w"), indent=1, ensure_ascii=False)
