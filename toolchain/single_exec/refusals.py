"""Negative replay against temporary copies. Never writes to the provided package or stock."""
import argparse
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from prepare import fmt, require


def check(exe, prepared, vault):
    app = 'Iap2ServerApp'
    with tempfile.TemporaryDirectory(prefix='single-exec-negative-') as tmp:
        case = Path(tmp)
        stock = case / 'system'
        original = vault / 'stock' / fmt.OFFICIAL_PROFILES['neev040'] / 'system'
        shutil.copytree(original / 'framework', stock / 'framework')
        (stock / 'app').mkdir()
        for name in fmt.PORTER_APPS:
            for ext in ('apk', 'odex'):
                shutil.copyfile(original / 'app' / f'{name}.{ext}', stock / 'app' / f'{name}.{ext}')
        pkg = case / 'package'
        shutil.copytree(prepared, pkg)
        source = stock / 'app' / f'{app}.odex'
        output = case / 'result.dex'
        binary = exe.resolve(strict=True)

        def run(profile='neev040', gen='V040', incoming=source, expect=None):
            result = subprocess.run([binary, 'replay', stock, gen, profile, app, incoming, output],
                                    capture_output=True, cwd=pkg, timeout=60)
            if expect is None:
                require(result.returncode == 0 and output.is_file(), 'control failed')
                output.unlink()
            else:
                require(result.returncode != 0 and expect.encode() in result.stderr and not output.exists(),
                        f'expected refusal: {expect}, got {result.stderr[-200:]!r}')
                print('refused', expect)

        def corrupt(file, reason, profile='neev040'):
            data = file.read_bytes()
            file.write_bytes(data[:-1] + bytes([data[-1] ^ 1]))
            try:
                run(profile, expect=reason)
            finally:
                file.write_bytes(data)

        run()
        run(gen='V041', expect='unsupported target')
        run(gen='V039', expect='wrong firmware')
        run(profile='other', expect='unrecognized profile')
        for lane in ('neev040', 'compat'):
            run(profile=lane, incoming=stock / 'app/HKMC_GPM.odex', expect='non-stock input')
        corrupt(stock / 'app/Bluetooth.odex', 'registered input changed')
        corrupt(stock / 'app/HKMC_DiPO.apk', 'registered input changed')
        corrupt(stock / 'framework/automotive.odex', 'registered framework changed')
        corrupt(pkg / 'catalog.tsv', 'wrong catalog')
        corrupt(pkg / 'fast' / app / (fmt.sha256(source.read_bytes()) + '.lpd'), 'package integrity failure')
        corrupt(pkg / 'pack/V040/delta/Bluetooth.delta', 'package integrity failure', 'compat')
        run()
        print('PASS, 11 refusals, 2 controls')


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for arg in ('exe', 'prepared', 'vault'):
        cli.add_argument('--' + arg, type=Path, required=True)
    check(**vars(cli.parse_args()))
