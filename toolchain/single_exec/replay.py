"""Exercise the compiled two-route exec on all r4 stock groups, keeping inputs read-only."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from prepare import fmt, require
from common import ToolEnv, default_cache_dir


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ('exe', 'prepared', 'vault', 'classes', 'out'):
        parser.add_argument('--' + name, type=Path, required=True)
    parser.add_argument('--jobs', type=int, choices=range(1, 9), default=2)
    args = parser.parse_args()
    exe = args.exe.resolve(strict=True)
    catalog = (args.prepared / 'catalog.tsv').read_bytes()
    expected = {(r[1], r[3]): r[6] for line in catalog.decode().splitlines()
                if (r := line.split('\t'))[0] == 'app'}
    require(len(expected) == 56, 'missing app reference')
    tools = ToolEnv(default_cache_dir())
    env = dict(os.environ, DANPUNG_REPLAY_CP=os.pathsep.join([str(args.classes.resolve()), tools.smali_cp]))
    subprocess.run([exe, 'verify'], check=True, cwd=args.prepared, timeout=60)
    args.out.mkdir(parents=True, exist_ok=False)

    def one(pair):
        key, app = pair
        root = (args.vault / 'stock' / fmt.OFFICIAL_PROFILES[key] / 'system').resolve()
        gen = 'V040' if key.endswith('040') else 'V039'
        stock = root / 'app' / (app + '.odex')
        data = []
        for name, profile in (('fast', key), ('port', 'compat')):
            # The compat lane simulates a new identity with the original, independently
            # verified files. It does not establish compatibility with another car.
            with tempfile.TemporaryDirectory(prefix='single-exec-') as temp:
                output = Path(temp) / 'out.dex'
                result = subprocess.run([exe, 'replay', root, gen, profile, app, stock, output],
                                        cwd=args.prepared, env=env, timeout=240, capture_output=True)
                if result.returncode or f'route={name} '.encode() not in result.stderr:
                    raise RuntimeError(f'{key} {app} {name}: {result.stderr[-700:]!r}')
                dex = output.read_bytes()
                require(fmt.sha256(dex) == expected[pair], f'{key} {app} {name} DEX mismatch')
                data.append(dex)
        require(data[0] == data[1], 'route mismatch')
        print(key, app, 'fast=port=reference', flush=True)
        return {'profile': key, 'app': app, 'dex': expected[pair]}

    with ThreadPoolExecutor(max_workers=args.jobs) as pool:
        rows = list(pool.map(one, sorted(expected)))
    proof = dict(sha256=hashlib.sha256(exe.read_bytes()).hexdigest(), catalog=fmt.sha256(catalog),
                 fast=len(rows), port=len(rows), fixture='host JVM, compat identity simulated', rows=rows)
    (args.out / 'replay.json').write_text(json.dumps(proof, indent=2) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main()
