"""Run fixed English/Bulgarian retrieval queries against public CPython 3.12.10 source."""
import argparse
import base64
from contextlib import ExitStack
from functools import partial
import difflib
import functools
import gzip
import hashlib
import inspect
import ipaddress
import json
import math
import os
import platform
from pathlib import Path
import shutil
import statistics
import subprocess
import struct
import sys
import tempfile
import textwrap
import time
import uuid
import zipfile


# Select the targets and freeze the questions before running the model. Relevance is the named function.
DOCUMENTS = [textwrap.dedent, functools.lru_cache, shutil.copytree, zipfile.is_zipfile, json.loads,
             gzip.compress, ipaddress.ip_network, base64.b64decode, uuid.uuid5, difflib.get_close_matches]
QUESTIONS = [
    ('en', 'Remove leading indentation common to every nonempty line of a multiline string.', textwrap.dedent),
    ('bg', 'Как да премахна общия отстъп в началото на всеки ред от многострочен низ?', textwrap.dedent),
    ('en', 'Avoid recomputing a function, evicting older cached calls when space runs out.', functools.lru_cache),
    ('bg', 'Коя функция копира рекурсивно директорията, включително вложените папки?', shutil.copytree),
    ('en', 'Does this file have the signature of a ZIP archive?', zipfile.is_zipfile),
    ('bg', 'Как да преобразувам текстов JSON документ в речник на Python?', json.loads),
    ('en', 'Compress a byte string to a gzip representation in memory.', gzip.compress),
    ('bg', 'От CIDR текст ми трябва обект за IPv4 или IPv6 мрежа.', ipaddress.ip_network),
    ('en', 'Recover binary data from text encoded in Base64.', base64.b64decode),
    ('bg', 'Търся детерминистичен UUID, получен от име чрез хеширане с SHA-1.', uuid.uuid5),
    ('en', 'Find the closest spelling suggestions among several candidate strings.', difflib.get_close_matches),
    ('bg', 'Как да намеря думите от даден списък, които най-много приличат на въведената дума?', difflib.get_close_matches),
]


def label(function):
    return function.__module__ + '.' + function.__qualname__


def sha256(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def measure(directory, model, mode, texts):
    source, result = directory / 'input.json', directory / 'output.json'
    source.write_text(json.dumps({'mode': mode, 'texts': texts}), encoding='utf-8')
    command = [sys.executable, '-I', str(Path(__file__).with_name('encode.py')), '--model', str(model),
               '--input', str(source), '--output', str(result)]
    begin = time.perf_counter()
    with subprocess.Popen(command, stdout=subprocess.DEVNULL, env={**os.environ, 'OPENBLAS_NUM_THREADS': '1', 'TOKENIZERS_PARALLELISM': 'false'}) as child:
        _, status, usage = os.wait4(child.pid, 0)
        child.returncode = os.waitstatus_to_exitcode(status)
        if child.returncode:
            raise subprocess.CalledProcessError(child.returncode, command)
    elapsed = round(1000 * (time.perf_counter() - begin), 1)
    rss = usage.ru_maxrss / (1024 ** 2 if sys.platform == 'darwin' else 1024)
    return json.loads(result.read_text()), {'elapsed_ms': elapsed, 'peak_rss_mib': round(rss, 1)}


class WarmWorker:
    def __init__(self, model):
        self.start = time.perf_counter()
        self.child = subprocess.Popen([sys.executable, '-I', str(Path(__file__).with_name('encode.py')),
                                      '--model', str(model), '--serve'], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            env={**os.environ, 'OPENBLAS_NUM_THREADS': '1', 'TOKENIZERS_PARALLELISM': 'false'})

    def measure(self, mode, texts):
        begin = self.start or time.perf_counter()
        self.start = None
        data = json.dumps({'mode': mode, 'texts': texts}).encode()
        self.child.stdin.write(struct.pack('>I', len(data)) + data)
        self.child.stdin.flush()
        size, = struct.unpack('>I', self.child.stdout.read(4))
        reply = json.loads(self.child.stdout.read(size))
        if 'error' in reply:
            raise ValueError(reply['error'])
        return reply['result'], {'elapsed_ms': round(1000 * (time.perf_counter() - begin), 1)}

    def close(self):
        self.child.stdin.close()
        self.child.stdout.close()
        _, status, usage = os.wait4(self.child.pid, 0)
        self.child.returncode = os.waitstatus_to_exitcode(status)
        self.peak_rss_mib = round(usage.ru_maxrss / (1024 ** 2 if sys.platform == 'darwin' else 1024), 1)
        if self.child.returncode:
            raise subprocess.CalledProcessError(self.child.returncode, self.child.args)


def cosine(left, right):
    return sum(a * b for a, b in zip(left, right, strict=True)) / math.sqrt(sum(x * x for x in left) * sum(y * y for y in right))


def main(args):
    if sys.version_info[:3] != (3, 12, 10):
        raise SystemExit('Use Python 3.12.10 for the pinned standard library corpus.')
    corpus, manifest = [], []
    for function in DOCUMENTS:
        lines, first = inspect.getsourcelines(function)
        excerpt = '\n'.join(''.join(lines).splitlines()[:12])[:1800]
        manifest.append({'target': label(function), 'start_line': first, 'excerpt_sha256': hashlib.sha256(excerpt.encode()).hexdigest()})
        corpus.append(excerpt)
    trials = []
    with ExitStack() as stack:
        if args.warm:
            worker = WarmWorker(args.model)
            stack.callback(worker.close)
            run = worker.measure
        else:
            work = stack.enter_context(tempfile.TemporaryDirectory())
            run = partial(measure, Path(work), args.model)
        docs, document_cost = run('passage', corpus)
        for language, question, target in QUESTIONS:
            output, cost = run('query', [question])
            if output['profile'] != docs['profile']:
                raise ValueError('Model profile changed during evaluation')
            scores = [cosine(output['vectors'][0], vector) for vector in docs['vectors']]
            order = sorted(range(len(scores)), key=lambda index: (-scores[index], manifest[index]['target']))
            trials.append({'language': language, 'question': question, 'target': label(target),
                           'rank': order.index(DOCUMENTS.index(target)) + 1, 'top_result': manifest[order[0]]['target'],
                           'top_cosine': round(scores[order[0]], 5), **cost})
    summary = {}
    for language in ('en', 'bg', 'all'):
        rows = [item for item in trials if language == 'all' or item['language'] == language]
        summary[language] = {'queries': len(rows), 'top_1': sum(item['rank'] == 1 for item in rows),
            'top_3': sum(item['rank'] <= 3 for item in rows), 'mrr': round(statistics.mean(1 / item['rank'] for item in rows), 4)}
    elapsed = sorted(item['elapsed_ms'] for item in trials)
    result = {'model_revision': args.revision, 'profile': docs['profile'], 'dimensions':len(docs['vectors'][0]),
              'model_files': {name: sha256(args.model / name) for name in ('model.onnx', 'tokenizer.json')},
              'corpus':'CPython v3.12.10, first 12 lines of each public function',
              'host':f'{platform.system()} {platform.release()} {platform.machine()}', 'documents': manifest,
              'document_batch':document_cost, ('warm_query_p50_ms' if args.warm else 'cold_query_p50_ms'):round(statistics.median(elapsed),1),
              ('warm_query_p95_ms' if args.warm else 'cold_query_p95_ms'):elapsed[math.ceil(0.95 * len(elapsed)) - 1],
              ('worker_peak_rss_mib' if args.warm else 'query_peak_rss_mib'):worker.peak_rss_mib if args.warm else max(item['peak_rss_mib'] for item in trials), 'summary':summary, 'trials':trials}
    args.output.write_text(json.dumps(result, indent=2, ensure_ascii=False) + '\n', encoding='utf-8')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--model', type=Path, required=True)
    parser.add_argument('--revision', required=True)
    parser.add_argument('--warm', action='store_true', help='Use one resident framed-stdio model process')
    parser.add_argument('--output', type=Path, required=True)
    main(parser.parse_args())
