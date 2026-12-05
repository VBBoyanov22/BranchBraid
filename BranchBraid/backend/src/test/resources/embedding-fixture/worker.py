"""Deterministic stdio child for lifecycle tests; no ML packages required."""
import argparse
import json
import os
from pathlib import Path
import struct
import sys
import time

parser = argparse.ArgumentParser()
parser.add_argument('--serve', action='store_true')
parser.add_argument('--model', type=Path, required=True)
root = parser.parse_args().model
with (root / 'starts').open('a') as log:
    print(os.getpid(), file=log)
while header := sys.stdin.buffer.read(4):
    length, = struct.unpack('>I', header)
    request = json.loads(sys.stdin.buffer.read(length))
    mode, texts = request['mode'], request['texts']
    if texts == ['crash-once'] and not (root / 'crash-marker').exists():
        (root / 'crash-marker').touch()
        os._exit(10)
    if texts == ['crash-always']:
        os._exit(10)
    if texts == ['block']:
        (root / 'blocked').touch()
        time.sleep(20)
    current = 'e5-onnx-' + ('b' if (root / 'swap-profile').exists() else 'a') * 64
    reply = {'profile': current} if mode == 'profile' else {'result': {'profile': current, 'vectors': [[1.0, 0.0]], 'truncated': False}}
    payload = json.dumps(reply).encode()
    sys.stdout.buffer.write(struct.pack('>I', len(payload)) + payload)
    sys.stdout.buffer.flush()
