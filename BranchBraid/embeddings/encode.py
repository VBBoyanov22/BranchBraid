"""Encode a bounded request using a local E5-compatible ONNX model and tokenizer."""
import argparse
import hashlib
import json
import struct
import sys
from pathlib import Path

import numpy as np
import onnxruntime as ort
import tokenizers
from tokenizers import Tokenizer


def profile(directory):
    fingerprint = hashlib.sha256(f'e5-mean-l2-v1/512/{ort.__version__}/{tokenizers.__version__}/{np.__version__}'.encode())
    for path in sorted(directory.rglob('*')):
        if path.is_file():
            fingerprint.update(path.relative_to(directory).as_posix().encode() + b'\0')
            with path.open('rb') as stream:
                fingerprint.update(hashlib.file_digest(stream, 'sha256').digest())
    return 'e5-onnx-' + fingerprint.hexdigest()


def model_files(directory):
    # The model mount is immutable. Check stable file identities cheaply between calls.
    result = []
    for path in sorted(directory.rglob('*')):
        if path.is_file():
            info = path.stat()
            result.append((path.relative_to(directory), info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns))
    return result


class ModelChanged(Exception):
    pass


class Encoder:
    def __init__(self, directory):
        self.directory = directory
        self.files = model_files(directory)
        self.profile_id = profile(directory)
        self.tokenizer = Tokenizer.from_file(str(directory / 'tokenizer.json'))
        self.tokenizer.enable_truncation(max_length=512)
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 1
        opts.inter_op_num_threads = 1
        self.model = ort.InferenceSession(str(directory / 'model.onnx'), sess_options=opts, providers=['CPUExecutionProvider'])
        self.requested = {item.name for item in self.model.get_inputs()}
        self.check_model()

    def check_model(self):
        if self.files != model_files(self.directory):
            raise ModelChanged()

    def encode(self, request):
        mode, texts = request['mode'], request['texts']
        if mode not in {'query', 'passage'} or not 1 <= len(texts) <= (1 if mode == 'query' else 256):
            raise ValueError('Invalid embedding batch')
        if any(not isinstance(text, str) or not text or len(text) > 4000 for text in texts):
            raise ValueError('Invalid embedding input')
        self.check_model()
        vectors = []
        truncated = False
        for start in range(0, len(texts), 8):
            batch = self.tokenizer.encode_batch([mode + ': ' + text for text in texts[start:start + 8]])
            truncated |= any(item.overflowing for item in batch)
            width = max(len(item.ids) for item in batch)
            # Preserve the tokenizer's configured padding ID if supplied by the model exporter.
            pad = (self.tokenizer.padding or {}).get('pad_id', 0)
            ids = np.array([item.ids + [pad] * (width - len(item.ids)) for item in batch], dtype=np.int64)
            mask = np.array([item.attention_mask + [0] * (width - len(item.ids)) for item in batch], dtype=np.int64)
            inputs = {'input_ids': ids, 'attention_mask': mask, 'token_type_ids': np.zeros_like(ids)}
            hidden, = self.model.run(['last_hidden_state'], {key: inputs[key] for key in self.requested})
            if hidden.ndim != 3 or hidden.shape[:2] != ids.shape or not 1 <= hidden.shape[2] <= 1536:
                raise ValueError('Unsupported embedding shape')
            pooled = (hidden * mask[:, :, None]).sum(axis=1) / mask.sum(axis=1)[:, None]
            norms = np.linalg.norm(pooled, axis=1, keepdims=True)
            if not np.isfinite(norms).all() or (norms == 0).any():
                raise ValueError('Invalid model output')
            vectors.extend((pooled / norms).astype(np.float32).tolist())
        self.check_model()
        return {'profile': self.profile_id, 'vectors': vectors, 'truncated': truncated}


def serve(directory, source, destination):
    encoder = Encoder(directory)
    while True:
        header = source.read(4)
        if not header:
            return
        if len(header) != 4:
            raise ValueError('Incomplete encoder frame')
        size, = struct.unpack('>I', header)
        if not 0 < size <= 4 * 1024 * 1024:
            raise ValueError('Invalid encoder frame size')
        data = source.read(size)
        if len(data) != size:
            raise ValueError('Incomplete encoder request')
        try:
            request = json.loads(data)
            if request.get('mode') == 'profile':
                encoder.check_model()
                reply = {'profile': encoder.profile_id}
            else:
                reply = {'result': encoder.encode(request)}
        except ModelChanged:
            reply = {'error': 'profile_changed'}
        except (ValueError, KeyError, TypeError, RuntimeError):
            reply = {'error': 'invalid_request_or_model'}
        frame = json.dumps(reply, allow_nan=False, separators=(',', ':')).encode()
        if len(frame) > 16 * 1024 * 1024:
            raise ValueError('Encoder response is too large')
        destination.write(struct.pack('>I', len(frame)))
        destination.write(frame)
        destination.flush()


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--model', type=Path, required=True)
    parser.add_argument('--serve', action='store_true')
    parser.add_argument('--input', type=Path)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    if args.serve:
        serve(args.model, sys.stdin.buffer, sys.stdout.buffer)
    elif args.input and args.output:
        result = Encoder(args.model).encode(json.loads(args.input.read_text(encoding='utf-8')))
        args.output.write_text(json.dumps(result, allow_nan=False), encoding='utf-8')
    else:
        parser.error('Pass --serve or both --input and --output')
