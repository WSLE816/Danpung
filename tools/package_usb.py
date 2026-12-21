"""공개 저장소의 입력으로 설치 USB, 안전 모드 USB, 순정 추출 USB를 재현한다."""
import argparse
import importlib.util
import json
import os
import re
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

if __name__ == '__main__' and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import package_format as fmt
from v040_inputs import check_v040_inputs
from asm_extensions import extension_rows
import asm_package_rows
import native_audio_formats
import ev6_codec
import outer_sources
from vehicle_port import (REFERENCE, ROOT, check_stock, delta_result, dump, read_json,
                          relative_file, require_reviewed_delta, validate_id)


def template_engine():
    path = ROOT / 'tools/build-lp-danpung.py'
    spec = importlib.util.spec_from_file_location('lp_build', path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


V040_ID = "hyundai/neev/kor/261103"
V040_PRODUCT = "NEEV.KOR.0000.V040.001.261103"
AX1_ID = "hyundai/ax1/kor/260902"


def v040_profile(profile_id=V040_ID):
    return read_json(ROOT / "profiles" / profile_id / "profile.json")


def ax1_profile():
    return read_json(ROOT / "profiles" / AX1_ID / "profile.json")


TEMPLATE_PINS = {
    "src/kr-livepatch/prebuilt/lp-danpung.tpl": ROOT / "src/kr-livepatch/prebuilt/lp-danpung.tpl",
    "src/kr-livepatch/prebuilt/native-porter/lp-native-porter.tpl":
        ROOT / "src/kr-livepatch/prebuilt/native-porter/lp-native-porter.tpl",
}

# Single repo-path -> outer source/ mapping table (C-06 · C-25); kept here as aliases for callers/tests.
D_NATIVE_ROOTS = outer_sources.D_NATIVE_ROOTS
D_NATIVE_SUPPORT_FILES = outer_sources.D_NATIVE_SUPPORT_FILES
D_NATIVE_REQUIRED = outer_sources.D_NATIVE_REQUIRED


def d_native_sources(root=None):
    """Rust 소스와 빌드·검증 입력 및 저작자 고지를 저장소 상대 경로로 동봉한다."""
    return outer_sources.d_native_sources(root)


_BUILD_D_NATIVE_MOD = None


def _build_d_native():
    global _BUILD_D_NATIVE_MOD
    if _BUILD_D_NATIVE_MOD is None:
        path = ROOT / 'tools/build-d-native.py'
        d_native_dir = str(ROOT / 'tools/d_native')
        prev_build = sys.modules.pop('build', None)
        inserted = d_native_dir not in sys.path
        if inserted:
            sys.path.insert(0, d_native_dir)
        try:
            spec = importlib.util.spec_from_file_location('danpung_build_d_native', path)
            module = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(module)
            _BUILD_D_NATIVE_MOD = module
        finally:
            if prev_build is not None:
                sys.modules['build'] = prev_build
            else:
                sys.modules.pop('build', None)
            if inserted and d_native_dir in sys.path:
                sys.path.remove(d_native_dir)
    return _BUILD_D_NATIVE_MOD


def d_native_runtime(directory, active_d_libs, pins):
    """지정한 빌드 결과 또는 build-d-native --output의 지문별 결과에서 현재 소스·웨이브·핀이 검증된 런타임을 읽는다."""
    directory = Path(directory or os.environ.get('DANPUNG_D_NATIVE_DIR') or ROOT / 'build/d-native')
    names = ('bin/DCore', *active_d_libs)
    directory = _build_d_native().verify_d_native_dir(
        directory, pins=pins, required_names=names, repo=ROOT, require_pins=True,
    )
    core = (directory / 'bin/DCore').read_bytes()
    libs = {}
    for name in active_d_libs:
        data = (directory / name).read_bytes()
        libs[fmt.d_lib_member(fmt.LABEL, name, data)] = data
    return core, libs


def audit_binaries(staged, pins, *, overrides=()):
    """패키지 경로를 배포 핀 키에 대응시킨다. D 런타임은 시험본에서도 원본 핀과 현재 소스 해시를 강제한다."""
    saw_d_native = False
    for name, data in staged.items():
        if name == 'bin/DCore':
            pin_key = 'd-native/bin/DCore'
            saw_d_native = True
        elif name.startswith('files/lib/'):
            match = fmt.D_LIB_MEMBER_RE.fullmatch(name)
            if not match:
                raise ValueError(f'등록되지 않은 D-native 라이브러리 경로 {name}')
            pin_key = 'd-native/' + match.group(2)
            saw_d_native = True
        elif name in pins and not name.startswith(('d-native/', 'src/', 'profiles/')):
            if name in overrides:
                continue
            pin_key = name
        elif re.fullmatch(r'files/porter(?:-v039|-v040)?/fp/[A-Za-z0-9._-]+\.zip', name):
            fmt.validate_porter_fp_zip(data, name)
            continue
        elif name.startswith('bin/') or (not name.endswith('.lpd') and (
                data.startswith((b'PK\x03\x04', b'\x7fELF', b'dex\n', b'dey\n'))
                or name.endswith(('.apk', '.so', '.odex', '.jar', '.dex', '.zip')))):
            raise ValueError(f'배포 목록 밖의 바이너리 {name}')
        else:
            continue
        if pin_key not in pins:
            raise ValueError(f'배포 목록 밖의 바이너리 {name} ({pin_key})')
        if fmt.sha256(data) != pins[pin_key]:
            raise ValueError(f'프로젝트 바이너리 해시 불일치 {name} ({pin_key})')
    if saw_d_native and 'd_native_source_sha256' in pins:
        current_src = _build_d_native().d_native_source_digest(ROOT)
        if pins.get('d_native_source_sha256') != current_src:
            raise ValueError(
                'packaging/binary-pins.json의 d_native_source_sha256이 현재 D-native 소스 해시와 일치하지 않습니다 '
                f'(핀={str(pins.get("d_native_source_sha256"))[:12]}, 현재={current_src[:12]})'
            )


def _variant_key(receipt):
    return (receipt.get('package_variant'), bool(receipt.get('test_build')), tuple(receipt.get('vehicles') or ()))


def check_same_patch_tools(members, receipt, references):
    """Runtime-only rebuild guard: NEMESIS chain-key inputs must equal the matching previous install ZIP.

    Compares lp-danpung/lp-native-porter bytes, files/lp/ tables, fragment packs, porter pack, odex
    deltas, every [patch.N] section and package-version. Any difference means re-porting would run.
    """
    want = _variant_key(receipt)
    for ref in references:
        with zipfile.ZipFile(ref) as outer:
            ref_receipt = json.loads(outer.read('BUILD_RECEIPT.json'))
            if _variant_key(ref_receipt) != want:
                continue
            ref_members = fmt.read_zip(outer.read('packages/danpung.zip'))
        before, after = fmt.patch_tool_surface(ref_members), fmt.patch_tool_surface(members)
        if before != after:
            changed = sorted(k for k in set(before) | set(after) if before.get(k) != after.get(k))
            raise ValueError(f'--expect-same-patch-tools: 패치 도구 표면 변경 {changed[:6]} (재포팅 발생)')
        return
    raise ValueError(f'--expect-same-patch-tools: {want} 변형의 기준 설치 ZIP이 없습니다.')


AUDIO_RECIPE = native_audio_formats.FEATURE
AUDIO_KEY = 'libCarPlayAudio.so'


def native_bundle_for(features, *, include_adapter=False, core_build=None):
    if core_build is None or 'carplay-core' not in features:
        return asm_package_rows.portable_bundle(features, include_adapter=include_adapter)
    import projection_source_plans
    other = [f for f in features if f != 'carplay-core']
    members, stamp, definitions = (asm_package_rows.portable_bundle(other, include_adapter=include_adapter)
                                   if other else ({}, b'', {}))
    feature = 'carplay-core'
    core, core_stamp = projection_source_plans.bundle(feature, folder=core_build / 'core/plan')
    if (core_build / 'recipes/carplay-core/recipe.json').read_bytes() != core['files/native-porter/carplay-core/recipe.json']:
        raise ValueError('NEEV Core 빌드와 포터 레시피 불일치')
    members.update(core)
    return members, stamp + core_stamp, definitions


def native_feature_output(feature, stock_data, *, include_adapter=False, core_build=None):
    """Run exactly the ARM executable and upstream recipe used by the installed package."""
    members, manifest, _ = native_bundle_for([feature], include_adapter=include_adapter, core_build=core_build)
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        exe = asm_package_rows.stage_portable_tool(work, manifest)
        for member, data in members.items():
            path = work / member
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        src, dst = work / 'input.so', work / 'output.so'
        src.write_bytes(stock_data)
        qemu = template_engine().find_qemu(None)
        result = subprocess.run([qemu, exe, 'fragment', feature, src, dst],
                                cwd=work, capture_output=True, timeout=60)
        if result.returncode or not dst.is_file():
            reason = result.stderr.decode("utf-8", errors="replace").strip()
            raise ValueError(f'ARM 네이티브 포터가 {feature} 입력을 거부했습니다: {reason}')
        return dst.read_bytes()


def approved_audio_output(stock_data):
    row = next(r for r in read_json(REFERENCE)['patches'] if r['key'] == AUDIO_KEY)
    return row, native_audio_formats.bundle()[0], native_feature_output(native_audio_formats.FEATURE, stock_data)


def _resolve_porter_dir(profile_dir: Path, explicit: Path | None) -> Path:
    if explicit is not None:
        resolved = explicit.resolve()
        if not resolved.is_dir():
            raise ValueError(f'porter 지문 팩 디렉터리가 없습니다: {resolved}')
        return resolved
    for cand in (profile_dir / 'porter', REFERENCE.parent / 'porter'):
        if cand.is_dir():
            return cand.resolve()
    raise ValueError('NEMESIS 1.17.2 engine=dex용 porter 지문 팩(--porter-dir 또는 <profile>/porter)이 필요합니다.')


def _load_porter_app(porter_dir: Path, app: str) -> tuple[dict[str, bytes], str]:
    """Load and audit one app's NEMESIS 1.17.2 fingerprint pack entries."""
    required = (
        f'fp/{app}.zip',
        f'fp/{app}.ids',
        f'delta/{app}.delta',
        f'ref/{app}.res',
    )
    loaded: dict[str, bytes] = {}
    for rel in required:
        p = relative_file(porter_dir, rel)
        if not p.is_file() or p.stat().st_size == 0:
            raise ValueError(f'porter 지문 팩 누락 또는 빈 파일: {rel}')
        data = p.read_bytes()
        if rel.endswith('.zip'):
            fmt.validate_porter_fp_zip(data, f'files/porter/{rel}')
        elif rel.endswith(('.ids', '.res')):
            if b'\r' in data or data.startswith(b'\xef\xbb\xbf'):
                raise ValueError(f'porter 텍스트 파일은 LF UTF-8이어야 합니다: {rel}')
            data.decode('utf-8')
        loaded[f'files/porter/{rel}'] = data

    ov_dir = porter_dir / 'overrides' / app
    if ov_dir.is_dir():
        for ov in sorted(ov_dir.glob('*.smali')):
            data = ov.read_bytes()
            if b'\r' in data or data.startswith(b'\xef\xbb\xbf'):
                raise ValueError(f'porter override는 LF UTF-8이어야 합니다: {ov.name}')
            data.decode('utf-8')
            loaded[f'files/porter/overrides/{app}/{ov.name}'] = data

    manifest_blob = ''.join(f'{k}:{fmt.sha256(loaded[k])}\n' for k in sorted(loaded)).encode('ascii')
    return loaded, fmt.sha256(manifest_blob)


def _load_fast_deltas(
    fast_deltas_dir: Path,
    profiles: list[dict],
    stock_root: Path | None,
    *,
    backend_sources_sha256: str | None = None,
    stock040: Path | None = None,
    ax1_stock: Path | None = None,
    ax1040_stock: Path | None = None,
) -> tuple[dict[str, bytes], list[dict]]:
    """선택한 프로필의 모든 고유 순정 ODEX에 대응하는 Fast LPD1을 검증한다."""
    fdir = Path(fast_deltas_dir).resolve()
    manifest_path = fdir / 'fast-deltas-manifest.json'
    if not fdir.is_dir() or not manifest_path.is_file():
        raise ValueError(f'Fast 델타 매니페스트가 없습니다: {manifest_path}')
    doc = read_json(manifest_path)
    if (not isinstance(doc, dict) or doc.get('schema') != 1
            or doc.get('kind') != 'danpung-fast-odex-deltas'):
        raise ValueError('fast-deltas-manifest.json 스키마 오류')
    if doc.get('package_version') != fmt.PACKAGE_VERSION:
        raise ValueError(
            f"fast-deltas-manifest.json package_version 불일치: got {doc.get('package_version')!r}, want {fmt.PACKAGE_VERSION!r}"
        )
    if backend_sources_sha256 is not None:
        got_backend = doc.get('backend_sources_sha256')
        if got_backend != backend_sources_sha256:
            raise ValueError(
                "fast-deltas-manifest.json backend_sources_sha256 불일치 "
                "(현재 소스로 Fast 델타 재빌드 필요): "
                f"got {str(got_backend)[:16]!r}, want {backend_sources_sha256[:16]!r}"
            )
    expected_pairs: set[tuple[str, str]] = set()
    for vehicle in profiles:
        for prow in vehicle['patches']:
            if prow['kind'] == 'odex':
                expected_pairs.add((prow['key'], prow['stock_md5']))
    raw_rows = doc.get('rows')
    if not isinstance(raw_rows, list) or len(raw_rows) != len(expected_pairs):
        raise ValueError(
            f'Fast 델타 행 수 불일치: got {len(raw_rows) if isinstance(raw_rows, list) else None}, want {len(expected_pairs)}'
        )

    local_stocks: dict[tuple[str, str], bytes] = {}
    extra_systems = [s for s in (stock040, ax1_stock, ax1040_stock) if s is not None]
    for system in (stock_root, *extra_systems):
        if system is None:
            continue
        for app in fmt.PORTER_APPS:
            sp = system / 'app' / f'{app}.odex'
            if sp.is_file():
                sb = sp.read_bytes()
                local_stocks[(app, fmt.md5(sb))] = sb

    if extra_systems and set(local_stocks) != expected_pairs:
        raise ValueError(f"시험 대상 ODEX {len(expected_pairs)}개 실물 필요")

    members: dict[str, bytes] = {}
    rows_out: list[dict] = []
    seen_pairs: set[tuple[str, str]] = set()
    for entry in raw_rows:
        if not isinstance(entry, dict) or entry.get('kind') != 'odex':
            raise ValueError('Fast 델타 매니페스트에 비-odex 행이 포함되어 있습니다.')
        app = entry.get('key', '')
        stock_md5 = entry.get('stock_md5', '')
        out_md5 = entry.get('out_md5', '')
        pkg_delta = entry.get('pkg_delta', '')
        delta_sha = entry.get('delta_sha256', '')
        if (app not in fmt.PORTER_APPS
                or not re.fullmatch(r'[0-9a-f]{32}', str(stock_md5))
                or not re.fullmatch(r'[0-9a-f]{32}', str(out_md5))
                or not re.fullmatch(r'[0-9a-f]{64}', str(delta_sha))):
            raise ValueError(f'Fast 델타 행 형식 오류: {entry!r}')
        pair = (app, stock_md5)
        if pair in seen_pairs:
            raise ValueError(f'Fast 델타 중복 순정 지문: {pair}')
        if pair not in expected_pairs:
            raise ValueError(f'Fast 델타 미등록 순정 지문: {pair}')
        seen_pairs.add(pair)
        expected_rel = f'patches/{app}.{stock_md5[:8]}.lpd'
        if pkg_delta != expected_rel:
            raise ValueError(f'Fast 델타 경로 형식 오류: {pkg_delta!r} != {expected_rel!r}')
        delta_path = relative_file(fdir, pkg_delta)
        if not delta_path.is_file():
            raise ValueError(f'Fast 델타 파일 누락: {delta_path}')
        delta_bytes = delta_path.read_bytes()
        if require_reviewed_delta(delta_bytes) != delta_sha:
            raise ValueError(f'Fast 델타 SHA-256 불일치: {pkg_delta}')
        hdr = fmt.parse_lpd_header(delta_bytes, pkg_delta)
        if hdr['src_md5'] != stock_md5 or hdr['out_md5'] != out_md5:
            raise ValueError(f'Fast 델타 LPD1 헤더 MD5 불일치: {pkg_delta}')
        if pair in local_stocks:
            rebuilt = delta_result(local_stocks[pair], delta_bytes)
            if not rebuilt.startswith(b'dex\n035\x00'):
                raise ValueError(f'Fast 델타 복원 결과가 DEX035가 아닙니다: {pkg_delta}')
            if fmt.md5(rebuilt) != out_md5:
                raise ValueError(f'Fast 델타 복원 MD5 불일치: {pkg_delta}')
            if (extra_systems or entry.get('output_sha256')) and fmt.sha256(rebuilt) != entry['output_sha256']:
                raise ValueError(f'Fast 델타 복원 SHA-256 불일치: {pkg_delta}')
        if pkg_delta in members:
            raise ValueError(f'중복 Fast 델타 경로: {pkg_delta}')
        members[pkg_delta] = delta_bytes
        rows_out.append({
            'kind': 'odex',
            'key': app,
            'stock_md5': stock_md5,
            'out_md5': out_md5,
            'pkg_delta': pkg_delta,
            'delta_sha256': delta_sha,
        })
    if seen_pairs != expected_pairs:
        raise ValueError('Fast 델타가 선택한 프로필의 순정 .odex 집합을 모두 포괄하지 않습니다.')
    rows_out.sort(key=lambda r: (fmt.PORTER_APPS.index(r['key']), r['stock_md5']))
    return members, rows_out


def _windows_native_host() -> bool:
    return sys.platform == 'win32'


def checked_rows(
    profile,
    directory,
    stock_root,
    allow_held_delta=False,
    porter_dir=None,
    extensions=None,
    *,
    include_porter=True,
    core_build=None,
    allow_static_native_verify=False,
):
    base = read_json(REFERENCE)
    rows = profile['patches']
    if len(rows) != 13 or not profile['selectors'] or len(set(profile['selectors'])) != len(profile['selectors']):
        raise ValueError('차량 선택값 또는 패치 수 오류')
    for product in [profile['stock_product'], profile['target_product'], *profile['selectors']]:
        validate_id(profile['model'], product)
    if not {profile['stock_product'], profile['target_product']}.issubset(profile['selectors']):
        raise ValueError('차량 식별자와 배포 선택값 불일치')

    resolved_porter = _resolve_porter_dir(directory, porter_dir) if include_porter else None
    members = {}
    porter_hashes = {}
    for row, original in zip(rows, base['patches']):
        # 이 빌더는 동일한 한국형 앱/라이브러리 인터페이스 세트를 대상으로 한다.
        for field in ('index', 'kind', 'key', 'target', 'stop', 'optional'):
            if row[field] != original[field]:
                raise ValueError(f'{row["key"]} 대상 인터페이스 불일치 — {field}')
        expected_path = original['stock_rel'].replace('onebin/neev_kr/', f'onebin/{profile["model"]}/')
        if row['stock_rel'] != expected_path:
            raise ValueError(f'{row["key"]} 순정 상대 경로 불일치')
        source = profile['stock'][row['stock_rel']]
        if row['stock_md5'] != source['md5']:
            raise ValueError(f'{row["key"]} 순정 지문 불일치')
        if row['index'] in fmt.NATIVE_TARGETS:
            name, feature = fmt.NATIVE_TARGETS[row['index']]
            if (name != row['key'] or row.get('native_recipe') != feature or row['pkg_delta'] is not None
                    or row['delta_sha256'] is not None or not row.get('out_md5') or not row.get('output_sha256')):
                raise ValueError(f'{name}: 어셈블리 포터 레시피 및 출력 지문 바인딩 필요')
            if stock_root is not None:
                stock_data = relative_file(stock_root, row['stock_rel']).read_bytes()
                if fmt.sha256(stock_data) != source['sha256'] or fmt.md5(stock_data) != source['md5']:
                    raise ValueError(f'{name}: 순정 바이너리 지문 불일치')
                if allow_static_native_verify:
                    # Windows fast-test 정적 검증: 레시피/소스/조각 매니페스트 무결성 + 커밋 프로필 핀 대조.
                    native_bundle_for([feature], include_adapter=ev6_codec.profile_uses_adapter(profile), core_build=core_build)
                    committed_prof = v040_profile(profile['id']) if profile['id'].endswith('/261103') else base
                    committed_row = next(r for r in committed_prof['patches'] if r['index'] == row['index'])
                    if (row['out_md5'] != committed_row['out_md5']
                            or row['output_sha256'] != committed_row['output_sha256']):
                        raise ValueError(
                            f'{name}: Windows 정적 검증에서 미승인 네이티브 출력 변경은 --linux-verify(Linux/WSL qemu-arm-static)가 필요합니다.'
                        )
                else:
                    if _windows_native_host():
                        raise ValueError(
                            f'{name}: 정식 출고(tier=official-release) 또는 --linux-verify 모드에서는 '
                            'qemu-arm-static 런타임 검증이 필수이므로 Linux/WSL 호스트에서 실행하세요.'
                        )
                    output = native_feature_output(feature, stock_data,
                                                   include_adapter=ev6_codec.profile_uses_adapter(profile), core_build=core_build)
                    if fmt.md5(output) != row['out_md5'] or fmt.sha256(output) != row['output_sha256']:
                        raise ValueError(f'{name}: 순정 입력에서 재현한 어셈블리 포터 출력 지문 불일치')
            elif (row['out_md5'] != original['out_md5'] or row['output_sha256'] != original['output_sha256']
                    or source['sha256'] != base['stock'][row['stock_rel']]['sha256']):
                raise ValueError(f'{name}: 새 포트에는 순정 입력 검사가 필요합니다.')
            continue
        if 'native_recipe' in row:
            raise ValueError('등록되지 않은 네이티브 레시피')
        if row['kind'] == 'cfg':
            if row['pkg_delta'] is not None:
                raise ValueError('설정 파일은 선택적 내장 변환만 지원합니다.')
            continue
        if row['kind'] == 'odex':
            if include_porter:
                # NEMESIS 1.17.2 (version=1.3): Universal 패키지는 files/porter 지문 팩으로 배포한다.
                app_members, app_digest = _load_porter_app(resolved_porter, row['key'])
                for k, v in app_members.items():
                    if k in members:
                        raise ValueError(f'중복 porter 파일 {k}')
                    members[k] = v
                porter_hashes[row['key']] = app_digest
            continue
        raise ValueError(f'지원하지 않는 r5 패치 종류: {row["kind"]}')

    extra_rows, extra_members = extensions if extensions is not None else extension_rows(profile, stock_root)
    if set(extra_members) & set(members):
        raise ValueError('추가 라이브러리의 패키지 파일 이름 충돌')
    if any(row["kind"] != "fragment" for row in extra_rows):
        raise ValueError("r5 추가 라이브러리에는 조각 포터가 필요합니다.")
    members.update(extra_members)

    # Universal: the danpung V2 table carries 0 rows and one porter-pack header over these app digests.
    return members, (porter_hashes if include_porter else None)


def safemode():
    names = ('NEMESIS.sh', 'NEMESIS.data', 'NEMESIS.emergency', 'README_KO.txt')
    files = {k: (ROOT / 'packaging/safemode' / k).read_bytes() for k in names}
    fmt.check_livepatch_scripts(files, ['NEMESIS.sh'])
    return fmt.make_zip(files, {'NEMESIS.sh'})


def stock_extract():
    names = ('NEMESIS.sh', 'NEMESIS.data', 'DANPUNG-STOCK-EXTRACT', 'README_KO.txt')
    files = {k: (ROOT / 'packaging/stock-extract' / k).read_bytes() for k in names}
    fmt.check_livepatch_scripts(files, ['NEMESIS.sh'])
    return fmt.make_zip(files, {'NEMESIS.sh'})


def build(
    profile_path,
    stock_root,
    allow_held_delta=False,
    binary_overrides=None,
    porter_dir=None,
    porter_pins_path=None,
    *,
    mode='universal',
    fast_deltas_dir=None,
    neev040_fast_test: bool = False,
    neev_fast_test: bool = False,
    neev_ax1_fast_test: bool = False,
    universal_test: bool = False,
    native_test_dir: Path | None = None,
    native_release_dir: Path | None = None,
    with_fast_test: bool = False,
    neev040_stock_dir: Path | None = None,
    ax1_stock_dir: Path | None = None,
    ax1040_stock_dir: Path | None = None,
    v040_porter_dir: Path | None = None,
    v040_porter_pins: Path | None = None,
    v040_porter_reference: Path | None = None,
    expected_patch_tools=None,
    d_native_dir: Path | None = None,
    linux_verify: bool = False,
    verification_only: bool = False,
):
    native = mode == 'native'
    native_test = native_test_dir is not None
    native_release = native_release_dir is not None
    native_dir = native_test_dir if native_test else native_release_dir
    if mode not in ('universal', 'fast', 'both', 'native'):
        raise ValueError(f'지원하지 않는 패키징 모드: {mode!r}')
    if (int(native_test) + int(native_release) != int(native)
            or native and (universal_test or with_fast_test or fast_deltas_dir is not None)):
        raise ValueError('Native는 --mode native와 정식 또는 시험 조립 디렉터리 한 개만 사용합니다.')
    full_trial = universal_test or native_test
    fast_flags = [
        flag for enabled, flag in (
            (neev040_fast_test, '--neev040-fast-test'),
            (neev_fast_test, '--neev-fast-test'),
            (neev_ax1_fast_test, '--neev-ax1-fast-test'),
        ) if enabled
    ]
    if len(fast_flags) > 1:
        raise ValueError(f'{", ".join(fast_flags)}는 함께 사용할 수 없습니다.')
    is_fast_test = bool(fast_flags)
    if native_release and (sys.platform != 'linux' or is_fast_test or binary_overrides or allow_held_delta
                           or not all((stock_root, porter_dir, v040_porter_dir))
                           or any(p is not None for p in (porter_pins_path, v040_porter_pins, v040_porter_reference))):
        raise ValueError('정식 Native에는 Linux 전체 체인의 순정 입력과 두 세대의 기준 지문 팩이 필요합니다.')
    if with_fast_test and not (universal_test and mode == 'both' and fast_deltas_dir is not None):
        raise ValueError('--with-fast-test에는 --universal-test, --mode both와 전체 Fast 델타가 필요합니다.')
    if full_trial:
        if is_fast_test or (not with_fast_test and (mode not in ('universal', 'native') or fast_deltas_dir is not None)):
            raise ValueError('--universal-test는 Fast 옵션과 함께 사용할 수 없습니다.')
        if (sys.platform != 'linux' or not stock_root or binary_overrides or allow_held_delta
                or not all((porter_dir, porter_pins_path, v040_porter_dir, v040_porter_pins, v040_porter_reference))):
            raise ValueError('--universal-test에는 Linux 전체 체인의 순정 입력과 두 세대의 검증된 지문 팩이 필요합니다.')
    resolved_profile = profile_path.resolve()
    in_repo = resolved_profile.is_relative_to(ROOT.resolve())
    if allow_held_delta and in_repo:
        raise ValueError('--allow-held-delta는 공개 저장소 밖의 비공개 프로필에서만 사용할 수 있습니다.')
    if binary_overrides and in_repo and not is_fast_test:
        raise ValueError('--override-binary는 공개 저장소 밖의 비공개 프로필에서만 사용할 수 있습니다.')
    if porter_pins_path is not None and in_repo:
        raise ValueError('--porter-pins는 공개 저장소 밖의 비공개 프로필에서만 사용할 수 있습니다.')
    core_build = None
    profile = read_json(profile_path)
    ref_profile = read_json(REFERENCE)
    stock040 = None
    stock_ax1 = stock_ax1040 = None
    profile040 = None
    profile_ax1 = profile_ax1040 = None
    if neev040_fast_test:
        v040_ref = v040_profile()
        if (mode != 'fast' or profile['id'] != V040_ID
                or profile['model'] != 'neev_kr' or profile['selectors'] != v040_ref['selectors']):
            raise ValueError('--neev040-fast-test에는 NEEV V040 프로필과 --mode fast가 필요합니다.')
        stock040 = neev040_stock_dir or stock_root
        if stock040 is None:
            raise ValueError('NEEV V040 시험 패키지는 --neev040-stock-dir 또는 --stock 입력이 필요합니다.')
        if os.environ.get('DANPUNG_NEEV_CORE_BUILD'):
            core_build = Path(os.environ['DANPUNG_NEEV_CORE_BUILD'])
        check_v040_inputs(stock040)
        profile040 = profile
        check_stock(profile040, stock040)
        stock_root = stock040
    elif is_fast_test:
        flag = '--neev-ax1-fast-test' if neev_ax1_fast_test else '--neev-fast-test'
        if (mode != 'fast' or profile['id'] != 'hyundai/neev/kor/260902'
                or profile['model'] != 'neev_kr' or profile['selectors'] != ref_profile['selectors']):
            raise ValueError(f'{flag}에는 NEEV V039 프로필과 --mode fast가 필요합니다.')
        if stock_root is None:
            raise ValueError("NEEV 시험 패키지는 V039 --stock 입력이 필요합니다.")
        check_stock(ref_profile, stock_root)
        if os.environ.get('DANPUNG_NEEV_CORE_BUILD'):
            core_build = Path(os.environ['DANPUNG_NEEV_CORE_BUILD'])
        stock040 = neev040_stock_dir or stock_root.parent.parent / "261103/system"
        check_v040_inputs(stock040)
        profile040 = v040_profile()
        check_stock(profile040, stock040)
        if neev_ax1_fast_test:
            stock_ax1 = ax1_stock_dir or stock_root.parents[3] / "ax1/kor/260902/system"
            profile_ax1 = ax1_profile()
            check_stock(profile_ax1, stock_ax1)
            stock_ax1040 = ax1040_stock_dir or stock_ax1.parent.parent / "261103/system"
            ax1040_id = fmt.OFFICIAL_PROFILES["ax1040"]
            check_v040_inputs(stock_ax1040, ax1040_id)
            profile_ax1040 = v040_profile(ax1040_id)
            check_stock(profile_ax1040, stock_ax1040)
        if neev_fast_test:
            core, = (r for r in profile['patches'] if r['index'] == 3)
            approved, = (r for r in profile040['patches'] if r['index'] == 3)
            if core['stock_md5'] != approved['stock_md5']:
                raise ValueError("NEEV V039/V040 Core 순정 지문 불일치")
    else:
        is_reference = resolved_profile == REFERENCE and fmt.sha256(profile_path.read_bytes()) == (
            ROOT / 'packaging/reference.sha256').read_text().strip()
        if native_release and not is_reference:
            raise ValueError('정식 Native는 등록된 기준 프로필로만 조립할 수 있습니다.')
        if not is_reference and not stock_root:
            raise ValueError('새 포트 또는 변경한 기준 프로필에는 --stock이 필요합니다.')
    if stock_root:
        check_stock(profile, stock_root)
    adapter = ev6_codec.profile_uses_adapter(profile)
    if adapter:
        if stock_root is None:
            raise ValueError('EV6 변환기는 해당 차종의 실제 --stock 입력이 필요합니다.')
        ev6_codec.check_adapter_stock(stock_root)
    extensions = extension_rows(profile, stock_root)
    is_bundled_multi = profile['id'] in fmt.MULTI_VEHICLE_PROFILE_IDS
    unified = is_bundled_multi and not extensions[0] and not adapter
    if full_trial and (not unified or profile != dict(ref_profile, reference=False)
                           or read_json(v040_porter_reference) != v040_profile()):
        raise ValueError('Universal 시험본의 V039·V040 기준 프로필이 다릅니다.')
    if mode in ('fast', 'both'):
        if not unified:
            raise ValueError('Fast(exec) 패키지는 등록 차종 통합 프로필에서만 생성할 수 있습니다.')
        if fast_deltas_dir is None:
            raise ValueError('--mode fast/both에는 --fast-deltas-dir가 필요합니다.')

    # Native also verifies both sets of source edits. Only the compiled
    # instructions will be staged in its installation archive.
    want_universal = mode in ('universal', 'both', 'native')
    want_fast = mode in ('fast', 'both')
    host_os = 'windows-native' if _windows_native_host() else 'linux'
    allow_static_native_verify = _windows_native_host() and is_fast_test and not linux_verify
    if _windows_native_host() and linux_verify:
        raise ValueError('--linux-verify는 qemu-arm-static이 있는 Linux/WSL 호스트에서만 실행할 수 있습니다.')
    qemu_arm_verified = not allow_static_native_verify

    base_members, universal_porter_hashes = checked_rows(
        profile,
        profile_path.parent,
        stock_root,
        allow_held_delta=allow_held_delta,
        porter_dir=porter_dir,
        extensions=extensions,
        include_porter=want_universal, core_build=core_build,
        allow_static_native_verify=allow_static_native_verify,
    )
    for member, src in read_json(ROOT / 'packaging/files.json').items():
        data = relative_file(ROOT, src).read_bytes()
        if member in base_members:
            raise ValueError(f'중복 패키지 파일 {member}')
        base_members[member] = data
    pins = read_json(ROOT / 'packaging/binary-pins.json')
    porter_pins_key = 'profiles/hyundai/neev/kor/260902/porter-pins.json'
    overrides = {}
    if binary_overrides:
        for member, src_path in binary_overrides.items():
            if member not in pins or member not in base_members or member.startswith(('d-native/', 'src/', 'profiles/')):
                raise ValueError(f'허용되지 않는 바이너리 덮어쓰기 대상 {member}')
            overrides[member] = Path(src_path).resolve().read_bytes()
            base_members[member] = overrides[member]

    from cp_history_check import backend_digest, checkout_commit
    backend_sha = backend_digest()
    commit = checkout_commit()
    revisions = dict.fromkeys(('commit', 'product_commit', 'test_commit'), commit)

    if want_universal:
        # [P2-4 & P2-5] Verify 28-file porter fingerprint pack provenance, backend digest, & PACKAGE_VERSION cache lock
        porter_members = {k: v for k, v in base_members.items() if k.startswith('files/porter/')}
        if porter_pins_path is not None:
            pins_file = Path(porter_pins_path).resolve()
            if full_trial:
                # The trial uses this checkout's backend. Every other field is release-pinned.
                for live, frozen in ((pins_file, REFERENCE.parent / 'porter-pins.json'),
                                     (v040_porter_pins, ROOT / 'profiles' / V040_ID / 'porter-pins.json')):
                    if (fmt.sha256(frozen.read_bytes()) != pins[frozen.relative_to(ROOT).as_posix()]
                            or read_json(live) != dict(read_json(frozen), backend_sources_sha256=backend_sha)):
                        raise ValueError(f'Universal 시험 지문 팩과 기준 핀 불일치: {frozen}')
            if not pins_file.is_file():
                raise ValueError(f'porter-pins.json을 찾을 수 없습니다: {pins_file}')
            check_ref = profile if profile['id'] == ref_profile['id'] else ref_profile
            fmt.validate_porter_pins(
                porter_members, read_json(pins_file), check_ref, fmt.PACKAGE_VERSION,
                backend_sources_sha256=backend_sha,
            )
        elif is_bundled_multi:
            committed_pins_file = REFERENCE.parent / 'porter-pins.json'
            if not committed_pins_file.is_file():
                raise ValueError(f'기준 porter-pins.json이 없습니다: {committed_pins_file}')
            pinned_porter_sha = pins.get(porter_pins_key)
            if not pinned_porter_sha or fmt.sha256(committed_pins_file.read_bytes()) != pinned_porter_sha:
                raise ValueError('packaging/binary-pins.json의 porter-pins.json 해시 불일치')
            fmt.validate_porter_pins(
                porter_members, read_json(committed_pins_file), ref_profile, fmt.PACKAGE_VERSION,
                backend_sources_sha256=backend_sha,
            )
        elif (profile_path.parent / 'porter-pins.json').is_file():
            ext_pins = read_json(profile_path.parent / 'porter-pins.json')
            fmt.validate_porter_pins(
                porter_members,
                ext_pins,
                profile,
                fmt.PACKAGE_VERSION,
                backend_sources_sha256=backend_sha if 'backend_sources_sha256' in ext_pins else None,
            )

    dual_pack_members = {}
    if want_universal and unified:
        reference_dir = ROOT / 'profiles' / V040_ID
        if in_repo and (v040_porter_pins or v040_porter_reference):
            raise ValueError("V040 임시 지문 팩 핀은 공개 저장소 밖의 전파용 프로필에서만 사용할 수 있습니다.")
        v040_reference = read_json(v040_porter_reference or reference_dir / 'profile.json')
        if v040_reference['id'] != V040_ID or v040_reference['stock'] != v040_profile()['stock']:
            raise ValueError("V040 기준 프로필 순정 지문 불일치")
        pins_file = v040_porter_pins or reference_dir / 'porter-pins.json'
        if not v040_porter_pins and fmt.sha256(pins_file.read_bytes()) != pins.get(f'profiles/{V040_ID}/porter-pins.json'):
            raise ValueError("V040 porter-pins.json 바이너리 핀 불일치")
        canonical = {}
        for app in fmt.PORTER_APPS:
            loaded, _ = _load_porter_app(v040_porter_dir or reference_dir / 'porter', app)
            canonical.update(loaded)
        fmt.validate_porter_pins(canonical, read_json(pins_file), v040_reference, fmt.PACKAGE_VERSION,
                                 backend_sources_sha256=backend_sha)
        for tree, source in zip(fmt.PORTER_PACK_DIRS, (base_members, canonical)):
            dual_pack_members.update({tree + '/' + k.removeprefix('files/porter/'): data
                                      for k, data in source.items() if k.startswith('files/porter/')})
        dual_pack_members[fmt.PORTER_PACK_INDEX] = fmt.porter_pack_index(dual_pack_members)

    lp = template_engine()
    template = lp.TEMPLATE_PATH.read_bytes()
    manifest = read_json(lp.MANIFEST_PATH)
    if (
        fmt.sha256(template) != manifest['template_sha256']
        or manifest['builder_sha256'] != fmt.sha256(Path(lp.__file__).read_bytes())
        or manifest['source_sha256'] != lp.source_hashes()
        or manifest.get('sentinel') != fmt.LP_MANIFEST_SENTINEL[:-1].decode('ascii')
    ):
        raise ValueError('ARM 도구와 소스 지문 불일치')
    # C-06: the two role-split executor templates are pinned in packaging/binary-pins.json.
    for pin_key, pin_path in TEMPLATE_PINS.items():
        if pins.get(pin_key) != fmt.sha256(pin_path.read_bytes()):
            raise ValueError(f'packaging/binary-pins.json의 실행기 템플릿 핀 불일치: {pin_key}')

    portable = [fid for _, fid in fmt.NATIVE_TARGETS.values()] + [r["feature"] for r in extensions[0] if r["kind"] == "fragment"]
    native_bundle: dict[str, bytes] = {}
    native_tool_bytes: bytes | None = None
    if portable:
        native_bundle, fragment_table, _ = native_bundle_for(portable, include_adapter=adapter, core_build=core_build)
        native_tool_bytes, native_table = asm_package_rows.portable_tool(fragment_table)
    # Strip non-runtime sources from files/native-porter/ before staging into the inner package.
    native_runtime, _native_sources = fmt.split_native_sources(native_bundle)
    for name in native_runtime:
        if not name.startswith('files/native-porter/'):
            raise ValueError(f'네이티브 포터 런타임 경로가 허용 목록 밖입니다: {name}')

    for i, name, expected in fmt.PERMISSION_SPECS:
        if fmt.md5(base_members['files/permissions/' + name]) != expected:
            raise ValueError(f'기능 선언 지문 불일치 {name}')
    dcore, d_lib_members = d_native_runtime(d_native_dir, fmt.ACTIVE_D_LIBS, pins)
    if 'bin/DCore' in base_members or base_members.keys() & d_lib_members.keys():
        raise ValueError('D-native 런타임 패키지 경로가 중복됩니다.')
    farm_sources = {**base_members, **native_runtime, **d_lib_members}
    perms = [{'index': i, 'source': src, 'target': target, 'md5': fmt.md5(farm_sources[src])}
             for i, (src, target) in enumerate(fmt.farmed_file_bindings(adapter, tuple(d_lib_members)), 1)]

    rows = [dict(r, kind='fragment', feature=fmt.NATIVE_TARGETS[r['index']][1])
            if r['index'] in fmt.NATIVE_TARGETS else r for r in profile['patches']] + extensions[0]

    profiles = []
    integrity_pairs = {}
    if neev040_fast_test:
        profiles = [profile040]
    elif neev_ax1_fast_test:
        profiles = [profile, profile040, profile_ax1, profile_ax1040]
    elif neev_fast_test:
        profiles = [profile, profile040]
    elif unified:
        profiles = [
            profile if pid == profile['id'] else read_json(ROOT / 'profiles' / pid / 'profile.json')
            for pid in sorted(fmt.MULTI_VEHICLE_PROFILE_IDS)
        ]
    if unified and not native_release and linux_verify and (is_fast_test or verification_only):
        # checked_rows verified the primary input and ARM output. Only select the same
        # reviewed pair for the other registered profiles, without replacing caller data.
        if stock_root is None or fmt.verification_profile(profile, linux_verify=True, strict=False) != profile:
            raise ValueError("시험용 CarPlay Core는 순정 입력과 검증된 프로필이 필요합니다.")
        profiles = [fmt.verification_profile(p, linux_verify=True, strict=False) for p in profiles]
    if unified:
        for index, (name, feature) in fmt.NATIVE_TARGETS.items():
            by_stock = {}
            for vehicle in profiles:
                row = next(r for r in vehicle['patches'] if r['index'] == index)
                source, output = row['stock_md5'], row['out_md5']
                if (row['key'] != name or row['native_recipe'] != feature
                        or not all(re.fullmatch('[0-9a-f]{32}', h or '') for h in (source, output))
                        or by_stock.setdefault(source, output) != output):
                    raise ValueError(f'{name}: 차종별 순정/출력 지문 불일치')
            if len(by_stock) > 1 or (is_fast_test and index == 3):
                integrity_pairs[name] = [f'{source}:{by_stock[source]}' for source in sorted(by_stock)]

    livepatch_targets_bytes = fmt.render_livepatch_targets(rows, perms, asm_pairs=integrity_pairs)
    safe = None if (neev_ax1_fast_test or neev040_fast_test) else safemode()
    profile_sha = fmt.sha256(profile_path.read_bytes())

    def finalize_variant(variant: str) -> tuple[str, bytes]:
        is_fast = variant == 'fast'
        is_native = variant == 'native'
        universal_trial = universal_test and not is_fast
        full_fast_trial = with_fast_test and is_fast
        if is_native:
            members = {k: v for k, v in base_members.items() if not k.startswith('files/porter/')}
            fast_rows = []
            dex_lines = []
            names = {fmt.DEX_NATIVE_TOOL, fmt.DEX_NATIVE_INDEX, *fmt.DEX_NATIVE_RULES}
            if set(p.relative_to(native_dir).as_posix() for p in native_dir.rglob('*') if p.is_file()) != names:
                raise ValueError('Native 조립 디렉터리에는 ARM 포터와 지문 목록, 14개 규칙만 허용됩니다.')
            for name in sorted(names):
                members[name] = relative_file(native_dir, name).read_bytes()
            index = fmt.native_dex_index(members)
            if (members[fmt.DEX_NATIVE_INDEX] != index or fmt.sha256(index) != pins.get(fmt.DEX_NATIVE_INDEX)
                    or fmt.sha256(members[fmt.DEX_NATIVE_TOOL]) != pins.get(fmt.DEX_NATIVE_TOOL)):
                raise ValueError('Native 포터 또는 세대별 편집 규칙 지문 불일치')
            porter_pack = fmt.sha256(index)
        elif is_fast:
            members = {k: v for k, v in base_members.items() if not k.startswith('files/porter/')}
            fast_lpd_members, fast_rows = _load_fast_deltas(
                fast_deltas_dir, profiles, stock_root, backend_sources_sha256=backend_sha,
                stock040=stock040 if is_fast_test else None,
                ax1_stock=stock_ax1, ax1040_stock=stock_ax1040,
            )
            # The logical digest in each stamped row remains the original LPD1 digest.
            for k, v in fmt.share_fast_deltas(fast_lpd_members).items():
                if k in members:
                    raise ValueError(f'중복 Fast 델타 파일 {k}')
                members[k] = v
            dex_lines, porter_pack = lp.dex_rows(fast_rows), None
        else:
            members = dict(base_members)
            fast_rows = []
            dex_lines, porter_pack = [], lp.porter_pack_digest(universal_porter_hashes)
            if dual_pack_members:
                members = {k: v for k, v in members.items() if not k.startswith('files/porter/')}
                members.update(dual_pack_members)
                porter_pack = fmt.sha256(members[fmt.PORTER_PACK_INDEX])
        members['bin/DCore'] = dcore
        members.update(d_lib_members)
        audit_binaries(members, pins, overrides=overrides)
        # DANPUNG_LP_MANIFEST_V2: lp-danpung only carries the dex table digest (C-06).
        members['bin/lp-danpung'], members[fmt.LP_ROLES['danpung'][1]] = lp.stamp_role(
            template, lp.ROLE_DEX, fmt.LABEL, fmt.PACKAGE_VERSION, dex_lines, porter_pack=porter_pack)

        if portable:
            members.update(native_runtime)
            members['bin/lp-native-porter'] = native_tool_bytes
            members[fmt.LP_ROLES['native-porter'][1]] = native_table

        if is_fast:
            if any(k.startswith('files/porter/') for k in members):
                raise ValueError('Fast 설치 패키지에 files/porter/가 포함되어 있습니다.')
            lpd_set = {k for k in members if k.endswith('.lpd')}
            expected_lpds = {r['pkg_delta'] for r in fast_rows}
            if lpd_set != expected_lpds:
                raise ValueError('Fast 설치 패키지에 승인되지 않은 .lpd가 포함되어 있습니다.')
        else:
            if any(k.endswith('.lpd') for k in members):
                raise ValueError(f'{variant} 설치 패키지에 .lpd가 포함되어 있습니다.')

        members['dp-manager/livepatch-targets.txt'] = livepatch_targets_bytes
        if neev040_fast_test:
            os_ids = list(fmt.NEEV040_SELECTORS)
            models_str = profile['model']
            desc = '현대 아이오닉 5 NEEV V040 전용 실차 시험 고속 설치 패키지 Fast. 무선 Android Auto·CarPlay, 계기판 길안내와 공조 연동. NEMESIS LivePatch 1.17.2 이상이 필요합니다.'
        elif neev_ax1_fast_test:
            os_ids = list(fmt.NEEV_AX1_SELECTORS)
            models_str = fmt.NEEV_AX1_MODELS
            desc = '현대 아이오닉 5(NEEV V039/V040)·캐스퍼(AX1 V039/V040) 실차 시험용 고속 설치 패키지 Fast. 무선 Android Auto·CarPlay, 계기판 길안내와 공조 연동. NEMESIS LivePatch 1.17.2 이상이 필요합니다.'
        elif neev_fast_test:
            os_ids = list(fmt.NEEV_SELECTORS)
            models_str = profile['model']
            desc = '현대 아이오닉 5 NEEV 실차 시험용 고속 설치 패키지 Fast. 무선 Android Auto·CarPlay, 계기판 길안내와 공조 연동. NEMESIS LivePatch 1.17.2 이상이 필요합니다.'
        elif unified:
            if is_fast:
                os_ids = list(fmt.MULTI_VEHICLE_SELECTORS)
                models_str = fmt.MULTI_VEHICLE_MODELS
                desc = '현대 아이오닉 5·아이오닉 6·캐스퍼·투싼 하이브리드 및 기아 EV6 V040 등록 펌웨어 전용 고속 설치 패키지(Fast). 무선 Android Auto·CarPlay, 계기판 길안내와 공조 연동. NEMESIS LivePatch 1.17.2 이상이 필요합니다.'
            else:
                os_ids = list(fmt.NATIVE_SELECTORS if is_native else fmt.UNIVERSAL_SELECTORS)
                models_str = fmt.UNIVERSAL_MODELS
                desc = '현대 아이오닉 5·아이오닉 6·캐스퍼·투싼 하이브리드·기아 EV6 V040 및 국내형 Gen5W V039·V040용 무선 Android Auto·CarPlay, 계기판 길안내와 공조 연동(Universal). NEMESIS LivePatch 1.17.2 이상이 필요합니다.'
        else:
            os_ids = list(profile['selectors'])
            models_str = profile['model']
            desc = f'{profile["name"]}용 무선 Android Auto·CarPlay, 계기판 길안내와 공조 연동. NEMESIS LivePatch 1.17.2 이상이 필요합니다.'
        if native_release:
            desc = '국내형 Gen5W Native 범용 설치본. V039·V040 등록 조합 외에는 순정 파일 호환성 검사 후 적용합니다. NEMESIS LivePatch 1.17.2 이상이 필요합니다.'
        elif is_native:
            desc = '국내형 Gen5W Native 실차 시험본(S2). V039·V040 등록 조합 외에는 순정 파일 호환성을 검사하며 결과가 불명확하면 중단합니다. NEMESIS LivePatch 1.17.2 이상이 필요합니다.'
        elif universal_test:
            desc = '실차 시험용(S2). ' + desc
        if any(c in desc for c in '\r\n|'):
            raise ValueError('차종 이름에 허용되지 않는 문자가 있습니다.')
        dex_engine = 'exec' if is_fast or is_native else 'dex'
        members['NEMESIS.data'] = fmt.render_inner_descriptor(
            fmt.PACKAGE_VERSION, rows, perms, os_ids, models_str, desc, dex_engine=dex_engine, native_dex=is_native
        )
        build_tier = 'fast-test' if is_fast_test or full_trial else 'official-release'
        trial_marker = ' native_test=1' if native_test else ' universal_test=1' if universal_trial else ''
        members['BUILD'] = (f'{fmt.LABEL} target={profile["target_product"]} variant={variant} '
                            f'tier={build_tier}{trial_marker} livepatch=1.17.2 wave={fmt.WAVE}\n').encode('ascii')
        if commit:
            # 기기에서 읽는 첫 줄을 보존하고, 내부 패키지만 있어도 출고 리비전을 대조할 수 있게 한다.
            members['BUILD'] += (' '.join(f'{k}={v}' for k, v in revisions.items()) + '\n').encode('ascii')
        if members['scripts/pre.sh'].splitlines() != [
            b'#!/system/bin/sh',
            b'chmod 0755 ./bin/DCore 2>/dev/null',
            b'exec ./bin/DCore hook pre "$@"',
        ]:
            raise ValueError('설치 전 훅은 패키지의 DCore hook pre로 위임해야 합니다.')
        meta = fmt.validate_nemesis_meta(members['NEMESIS.data'], members)
        if any(k.startswith('files/native-porter/') and k.rsplit('/', 1)[-1] not in fmt.NATIVE_RUNTIME_NAMES
               for k in members):
            raise ValueError('내부 설치 패키지에 네이티브 대응 소스가 남아 있습니다.')
        if meta['dex_engine'] != dex_engine:
            raise ValueError(f'검증된 dex_engine 불일치: {meta["dex_engine"]!r} != {dex_engine!r}')
        fmt.check_livepatch_scripts(members, meta['hooks'])
        fmt.settings_contract(
            None,
            members['scripts/preun.sh'],
            members['files/settings-default.conf'],
        )
        inner = fmt.make_zip(members)
        receipt = {
            **revisions,
            'label': fmt.LABEL,
            'backend_sources_sha256': backend_sha,
            'profile': profile['id'],
            'target': profile['target_product'],
            'version': fmt.VERSION,
            'wave': fmt.WAVE,
            'build_tier': build_tier,
            'package_variant': variant,
            **({'host_os': host_os, 'qemu_arm_verified': qemu_arm_verified} if is_fast_test or full_trial or is_native else {}),
            **({'native_rule_count': len(fmt.DEX_NATIVE_RULES), 'fast_delta_count': 0} if is_native else {}),
            **({'test_build': True, 'native_test': True} if native_test else {}),
            **({'test_build': True, 'universal_test': True} if universal_trial else {}),
            **({'test_build': True, 'all_fast_test': True, 'vehicles': list(fmt.OFFICIAL_PROFILES)}
               if full_fast_trial else {}),
            **({'test_build': True, 'neev040_fast_test': True, 'vehicles': ['neev040']} if neev040_fast_test
               else {'test_build': True, 'vehicles': ['neev', 'ax1']} if neev_ax1_fast_test
               else {'test_build': True, 'vehicles': ['neev']} if neev_fast_test else {}),
            'dex_engine': dex_engine,
            **({'fast_delta_count': len(fast_rows)} if is_fast_test or is_fast else {}),
            'profile_sha256': profile_sha,
            'package_sha256': fmt.sha256(inner),
            'payload_sha256': fmt.payload_sha256(members),
            **({'safemode_sha256': fmt.sha256(safe)} if safe is not None else {}),
            'outer_sources': 0,
            'source_repository': 'Danpung public repository (same version and commit)',
            'members': {n: fmt.sha256(d) for n, d in sorted(members.items())},
        }
        if expected_patch_tools is not None:
            check_same_patch_tools(members, receipt, expected_patch_tools)
        if is_native:
            fmt.native_receipt(receipt)
            fmt.validate_native_build(members['BUILD'], build_tier)
        outer_files = {
            'NEMESIS.data': b'[nemesis]\nversion=1.0\ntype=install\npath=packages/danpung.zip\n',
            'packages/danpung.zip': inner,
            'BUILD_RECEIPT.json': dump(receipt),
        }
        fmt.verify_no_outer_sources(outer_files)
        outer = fmt.make_zip(outer_files)
        if neev040_fast_test:
            zip_name = f'Danpung_{fmt.VERSION}_NEEV_V040_Fast_Install.zip'
        elif neev_ax1_fast_test:
            zip_name = f'Danpung_{fmt.VERSION}_NEEV_AX1_Fast_Install.zip'
        elif neev_fast_test:
            zip_name = f'Danpung_{fmt.VERSION}_NEEV_Fast_Install.zip'
        elif unified:
            tag = 'Native' if is_native else 'Fast' if is_fast else 'Universal'
            if full_trial:
                tag += '_Test'
            zip_name = f'Danpung_{fmt.VERSION}_{tag}_Install.zip'
        else:
            zip_name = f'Danpung_{fmt.VERSION}_Install.zip'
        return zip_name, outer

    outputs: dict[str, bytes] = {}
    if want_fast:
        name, data = finalize_variant('fast')
        outputs[name] = data
    if want_universal:
        name, data = finalize_variant('native' if native else 'universal')
        outputs[name] = data
    if safe is not None:
        outputs[fmt.SAFEMODE_NAME] = safe
    return outputs


def _qualify_installs(installs, ledger):
    """Qualify each staged archive before the caller publishes the directory."""
    def check(install, env=None):
        lower = install.name.lower()
        suffix = next(('-' + v for v in ('fast', 'universal', 'native') if f'_{v}_' in lower), '')
        receipt = install.with_name('cp-history-receipt' + suffix + '.json')
        result = subprocess.run([sys.executable, '-I', '-B', ROOT / 'tools/cp_history_check.py',
                                 '--strict-all-engines', '--archive', install, '--ledger', ledger,
                                 '--receipt', receipt], env=env)
        if not receipt.is_file():
            raise ValueError(f'{install.name}: CarPlay 출고 영수증 누락 (rc={result.returncode})')
        report = read_json(receipt)
        if (result.returncode or report['status'] != 'PASS' or report['failed'] or report['missing']
                or report['skipped'] or report['archive_sha256'] != fmt.sha256(install.read_bytes())):
            raise ValueError(f"{install.name}: CarPlay 출고 검증 {report['status']} "
                             f"(rc={result.returncode}), 실패 {report['failed']}, "
                             f"누락 {report['missing']}, skip {report['skipped']}")
        return receipt

    def isolated_check(install):
        with tempfile.TemporaryDirectory(prefix='danpung-cp-package-') as scratch:
            env = dict(os.environ, TMPDIR=scratch, CARGO_TARGET_DIR=str(Path(scratch) / 'cargo-target'))
            return check(install, env)

    pair = {f'Danpung_{fmt.VERSION}_{tag}_Install.zip' for tag in ('Fast', 'Universal')}
    raw_cp_jobs = os.environ.get('DANPUNG_CP_JOBS', '1').strip().lower()
    cp_jobs = (os.cpu_count() or 1) if raw_cp_jobs == 'auto' else int(raw_cp_jobs)
    if (sys.platform == 'linux' and {p.name for p in installs} == pair
            and cp_jobs > 1):
        with ThreadPoolExecutor(max_workers=2) as pool:
            receipts = list(pool.map(isolated_check, installs))
    else:
        receipts = [check(install) for install in installs]
    # Keep the historical default receipt (last archive in sorted order).
    last = receipts[-1]
    default = last.with_name('cp-history-receipt.json')
    if last != default:
        default.write_bytes(last.read_bytes())


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--profile', type=Path)
    cli.add_argument('--d-native-dir', type=Path,
                     help='D-native 산출물 디렉터리 또는 build-d-native.py --output 경로 (기본 build/d-native)')
    cli.add_argument('--neev040-stock-dir', type=Path, help='NEEV V040 순정 system')
    cli.add_argument('--ax1040-stock-dir', type=Path, help='캐스퍼 AX1 V040 순정 system')
    cli.add_argument('--ax1-stock-dir', type=Path, help='캐스퍼 AX1 V039 순정 system')
    cli.add_argument('--stock', type=Path, help='해당 펌웨어의 로컬 system 디렉터리')
    cli.add_argument('--porter-dir', type=Path, help='NEMESIS 1.17.2 engine=dex용 porter 지문 팩 디렉터리')
    cli.add_argument('--v040-porter-dir', type=Path, help='V040 전용 지문 팩')
    cli.add_argument('--v040-porter-pins', type=Path, help='전파 빌드의 V040 지문 팩 핀')
    cli.add_argument('--v040-porter-reference', type=Path, help='전파 빌드의 V040 기준 DEX 출력 지문')
    cli.add_argument('--porter-pins', type=Path, help='공개 저장소 밖의 --propagate 전파 시 임시 porter-pins.json 지정')
    native_dirs = cli.add_mutually_exclusive_group()
    native_dirs.add_argument('--native-test-dir', type=Path, help='Native 시험용(S2) ARM DEX 포터와 세대별 규칙')
    native_dirs.add_argument('--native-release-dir', type=Path, help='Native 정식 구성용 ARM DEX 포터와 세대별 규칙 (새 설치 시 CarPlay 공조·테마 켜짐)')
    cli.add_argument('--mode', choices=('universal', 'fast', 'both', 'native'), default=None,
                     help=f'native는 단풍 ARM 포터, universal은 Java 포터, fast는 등록 {len(fmt.OFFICIAL_PROFILES)}조합 델타, both는 Fast와 Universal 조립')
    cli.add_argument('--fast-deltas-dir', type=Path,
                     help=f'Fast(exec) 델타 디렉터리 (시험용 NEEV V040 7개 / NEEV 14개 / NEEV+AX1 28개 또는 등록 {len(fmt.OFFICIAL_PROFILES)}프로필 {fmt.OFFICIAL_FAST_DELTA_COUNT}개)')
    cli.add_argument('--output', type=Path, required=True, help='새 결과 디렉터리')
    cli.add_argument('--cp-history-ledger', type=Path, help='출고 시 독립 대조할 비공개 접속 시험 목록')
    cli.add_argument('--verification-only', action='store_true', help='출고 전 시험용 아카이브만 생성')
    cli.add_argument('--linux-verify', action='store_true',
                     help='fast-test에서도 qemu-arm-static 런타임 검증 강제 (Windows 네이티브 미지원 시 거부)')
    cli.add_argument('--with-fast-test', action='store_true',
                     help='--universal-test와 함께 등록 전체 Fast 시험본도 별도 검증')
    mode = cli.add_mutually_exclusive_group()
    mode.add_argument('--universal-test', action='store_true',
                      help='국내형 V039·V040 전체 Universal 실차 시험본(S2, Linux 전체 검증)')
    mode.add_argument('--neev040-fast-test', action='store_true',
                      help='실차 시험용 NEEV V040 단일 4-선택자·7-델타 Fast(engine=exec) 설치 USB만 최단 생성(SafeMode·릴리스 게이트 생략)')
    mode.add_argument('--neev-fast-test', action='store_true',
                      help='실차 시험용 NEEV V039/V040 14-델타 Fast(engine=exec) 설치 USB만 빠르게 생성(릴리스 게이트 생략)')
    mode.add_argument('--neev-ax1-fast-test', action='store_true',
                      help='실차 시험용 NEEV V039/V040 + AX1 V039/V040 28-델타 Fast(engine=exec) 설치 USB만 빠르게 생성(릴리스 게이트 생략)')
    mode.add_argument('--safemode-only', action='store_true', help='독립적인 안전 모드 USB만 생성')
    mode.add_argument('--stock-extract-only', action='store_true', help='독립적인 순정 /system 추출 USB만 생성')
    mode.add_argument('--native-fragment', action='append', metavar='FEATURE',
                      help='등록한 지문과 .S로 독립 NEMESIS USB 생성. 기능마다 반복 지정')
    cli.add_argument('--fragment-version', metavar='VERSION',
                     help=f'조각 팩의 NEMESIS 버전을 명시적으로 지정 (기본 단풍 {fmt.PACKAGE_VERSION})')
    cli.add_argument('--allow-held-delta', action='store_true',
                     help='공개 저장소 밖의 비공개 프로필에서만 보류 iAP2 델타를 허용')
    cli.add_argument('--override-binary', action='append', default=[], metavar='MEMBER=PATH',
                     help='공개 저장소 밖의 비공개 프로필에서 재빌드한 프로젝트 바이너리 교체')
    cli.add_argument('--expect-same-patch-tools', action='append', type=Path, metavar='PREVIOUS_INSTALL_ZIP',
                     help='런타임 단독 재빌드: 같은 변형의 이전 설치 ZIP과 패치 실행기·표·델타·[patch.N]이 같아야 함(반복 지정)')
    args = cli.parse_args()
    if (args.native_test_dir or args.native_release_dir or args.mode == 'native') and (
            args.native_fragment or args.stock_extract_only or args.safemode_only):
        cli.error('Native DEX는 독립 도구와 함께 조립할 수 없습니다.')
    if args.fragment_version is not None and not args.native_fragment:
        cli.error('--fragment-version은 --native-fragment에서 사용합니다.')
    if args.native_fragment and any((args.stock, args.porter_dir, args.porter_pins,
                                     args.fast_deltas_dir, args.mode is not None,
                                     args.allow_held_delta, args.override_binary)):
        cli.error('독립 조각 팩에는 순정 전체·DEX·완성 델타·실행 파일 교체 인자를 사용하지 않습니다.')
    if args.expect_same_patch_tools and (args.safemode_only or args.stock_extract_only or args.native_fragment):
        cli.error('--expect-same-patch-tools는 danpung 설치 패키지(Fast/NEEV Fast/NEEV+AX1 Fast/Universal) 조립에서만 사용합니다.')
    is_fast_test = args.neev040_fast_test or args.neev_fast_test or args.neev_ax1_fast_test
    if _windows_native_host() and args.linux_verify:
        raise ValueError(
            '--linux-verify는 qemu-arm-static이 있는 Linux/WSL 호스트에서만 실행할 수 있습니다.'
        )
    if is_fast_test and args.mode not in (None, 'fast'):
        cli.error('--neev040-fast-test/--neev-fast-test/--neev-ax1-fast-test에는 --mode fast만 허용됩니다.')
    effective_mode = args.mode or ('fast' if is_fast_test or args.fast_deltas_dir is not None else 'universal')
    if args.with_fast_test and not (args.universal_test and effective_mode == 'both' and args.fast_deltas_dir):
        cli.error('--with-fast-test에는 --universal-test, --mode both, --fast-deltas-dir가 필요합니다.')
    if args.universal_test and not args.with_fast_test and effective_mode != 'universal':
        cli.error('--universal-test에는 --mode universal만 허용됩니다.')
    if effective_mode == 'universal' and args.fast_deltas_dir is not None:
        cli.error('--fast-deltas-dir는 --mode fast 또는 both와 함께 사용하세요.')
    if effective_mode in ('fast', 'both') and args.fast_deltas_dir is None:
        cli.error('--mode fast/both에는 --fast-deltas-dir가 필요합니다.')
    if args.neev_ax1_fast_test or args.neev040_fast_test:
        rebuilt_plans = args.fast_deltas_dir.resolve().parent / 'source-plans'
        if rebuilt_plans.is_dir():
            os.environ.setdefault('DANPUNG_NATIVE_PLANS', str(rebuilt_plans))
    overrides = {}
    for item in args.override_binary:
        if '=' not in item:
            raise ValueError(f'--override-binary 형식은 MEMBER=PATH입니다: {item!r}')
        member, src_path = item.split('=', 1)
        overrides[member] = Path(src_path)
    if args.safemode_only:
        files = {fmt.SAFEMODE_NAME: safemode()}
    elif args.stock_extract_only:
        files = {'Danpung_StockExtract_USB.zip': stock_extract()}
    elif args.native_fragment:
        import package_native_fragments
        files = package_native_fragments.build(args.native_fragment, args.profile, args.fragment_version)
    else:
        default_profile = (ROOT / 'profiles' / V040_ID / 'profile.json') if args.neev040_fast_test else REFERENCE
        files = build(
            args.profile or default_profile,
            args.stock,
            allow_held_delta=args.allow_held_delta,
            binary_overrides=overrides or None,
            porter_dir=args.porter_dir, v040_porter_dir=args.v040_porter_dir,
            v040_porter_pins=args.v040_porter_pins, v040_porter_reference=args.v040_porter_reference,
            porter_pins_path=args.porter_pins,
            mode=effective_mode,
            fast_deltas_dir=args.fast_deltas_dir,
            neev040_fast_test=args.neev040_fast_test,
            neev_fast_test=args.neev_fast_test,
            neev_ax1_fast_test=args.neev_ax1_fast_test,
            universal_test=args.universal_test,
            native_test_dir=args.native_test_dir,
            native_release_dir=args.native_release_dir,
            with_fast_test=args.with_fast_test,
            neev040_stock_dir=args.neev040_stock_dir,
            ax1_stock_dir=args.ax1_stock_dir, ax1040_stock_dir=args.ax1040_stock_dir,
            expected_patch_tools=args.expect_same_patch_tools,
            d_native_dir=args.d_native_dir,
            linux_verify=args.linux_verify,
            verification_only=args.verification_only,
        )
    if args.output.exists():
        raise ValueError('새 결과 디렉터리를 지정하세요.')
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as temp:
        ready = Path(temp) / 'usb'
        ready.mkdir()
        for name, data in files.items():
            (ready / name).write_bytes(data)
        installs = sorted(ready.glob('*_Install.zip'))
        if installs and not args.native_fragment:
            if args.verification_only:
                for install in installs:
                    renamed = install.name.replace('_Install.zip', '_Verification.zip')
                    install.rename(ready / renamed)
                    files[renamed] = files.pop(install.name)
            elif not is_fast_test:
                ledger = args.cp_history_ledger or (Path(os.environ['DANPUNG_CP_HISTORY_LEDGER'])
                                                     if os.environ.get('DANPUNG_CP_HISTORY_LEDGER') else None)
                if ledger is None:
                    raise ValueError('설치 후보의 --cp-history-ledger가 필요합니다. 중간 검증은 --verification-only를 사용하세요.')
                if _windows_native_host():
                    raise ValueError(
                        '정식 출고 빌드(tier=official-release)는 Windows 네이티브에서 실행할 수 없습니다. '
                        'Linux/WSL 호스트에서 qemu-arm-static 및 cp_history_check --strict-all-engines 검증을 실행하세요.'
                    )
                _qualify_installs(installs, ledger)
        if args.neev_ax1_fast_test or args.neev040_fast_test:
            if len(installs) != 1 or len(files) != 1:
                raise ValueError('실차 시험용 설치 ZIP 한 개가 필요합니다.')
            with zipfile.ZipFile(ready / next(iter(files))) as outer:
                receipt_data = outer.read('BUILD_RECEIPT.json')
            (ready / 'BUILD_RECEIPT.json').write_bytes(receipt_data)
            files['BUILD_RECEIPT.json'] = receipt_data
        sums = ''.join(f'{fmt.sha256(data)}  {name}\n' for name, data in sorted(files.items()))
        (ready / 'SHA256SUMS').write_bytes(sums.encode())
        ready.rename(args.output)
    print(sums, end='')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, KeyError, struct.error, zlib.error, OSError) as error:
        sys.exit(f'패키지 생성 중단 — {error}')
