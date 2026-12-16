"""Build a non-installable DEX evaluation ZIP bound to the packaged ARM executable."""
import argparse
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))
from prepare import ARCHIVES, COMMIT, components, fmt, inputs, require


def assemble(bundle, vault, binary, replay, out):
    # Verify original carrier bytes and reconstruct logical Fast deltas from them.
    files, catalog, _ = components(bundle, vault)
    fast, _, _ = inputs(bundle)
    tool = binary.read_bytes()
    require(tool[:7] == b'\x7fELF\x01\x01\x01' and tool[18:20] == b'\x28\x00',
            'need the 32-bit ARM build')
    require(fmt.sha256(catalog).encode() in tool and b'/system/bin/dexopt' in tool,
            'wrong catalog pin or replay-only executable')
    evidence = json.loads(replay.read_bytes())
    expected = {(x[1], x[3]): x[6] for row in catalog.decode('ascii').splitlines()
                if (x := row.split('\t'))[0] == 'app'}
    got = {(x['profile'], x['app']): x['dex'] for x in evidence['rows']}
    require(evidence['catalog'] == fmt.sha256(catalog)
            and evidence['fast'] == evidence['port'] == len(evidence['rows']) == 56
            and expected == got, 'missing dual-path replay')
    exe = 'bin/danpung-single-exec'
    files.update({exe: tool, 'bin/DCore': fast['bin/DCore'], 'catalog.tsv': catalog})
    # Preserve the seven real targets and original stop semantics for bench tests.
    # Do not issue a LivePatch install descriptor or queue operation.
    sections = fmt.parse_ini_strict(fast['NEMESIS.data'].decode('utf-8'))[0]
    jobs = []
    for i, app in enumerate(fmt.PORTER_APPS, 5):
        job = sections[f'patch.{i}']
        require(job['engine'] == 'exec' and job['args'] == 'odex ' + app
                and job['target'] == f'/system/app/{app}.odex', 'unexpected stock target')
        jobs.append(dict(job, tool=exe))
    data = dict(schema=1, installable=False, product_base=COMMIT, inputs=ARCHIVES, jobs=jobs,
                porter='1.17.2', evidence_sha256=fmt.sha256(replay.read_bytes()),
                sha256={p: fmt.sha256(b) for p, b in sorted(files.items())})
    files['EXEC_PLAN.json'] = (json.dumps(data, indent=2, sort_keys=True) + '\n').encode()
    raw = fmt.make_zip(files, executable_names={exe, 'bin/DCore'})
    require(fmt.read_zip(raw) == files, 'round-trip mismatch')
    with out.open('xb') as f:
        f.write(raw)
    print(fmt.sha256(raw), out.name)


if __name__ == '__main__':
    cli = argparse.ArgumentParser(description=__doc__)
    for key in ('bundle', 'vault', 'binary', 'replay', 'out'):
        cli.add_argument('--' + key, type=Path, required=True)
    assemble(**vars(cli.parse_args()))
