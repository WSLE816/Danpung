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
from pathlib import Path

if __name__ == '__main__' and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import package_format as fmt
from v040_inputs import check_v040_inputs
from asm_extensions import extension_rows
import asm_package_rows
import ev6_codec
import outer_sources
from vehicle_port import REFERENCE, ROOT, check_stock, dump, read_json, relative_file, validate_id


def template_engine():
    path = ROOT / 'tools/build-lp-danpung.py'
    spec = importlib.util.spec_from_file_location('lp_build', path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


V040_ID = "hyundai/neev/kor/261103"


def v040_profile(profile_id=V040_ID):
    return read_json(ROOT / "profiles" / profile_id / "profile.json")


TEMPLATE_PINS = {
    "src/kr-livepatch/prebuilt/lp-danpung.tpl": ROOT / "src/kr-livepatch/prebuilt/lp-danpung.tpl",
    "src/kr-livepatch/prebuilt/native-porter/lp-native-porter.tpl":
        ROOT / "src/kr-livepatch/prebuilt/native-porter/lp-native-porter.tpl",
}


def check_templates():
    """lp-danpung 템플릿의 소스와 두 실행기 템플릿의 핀을 확인한다. 네이티브 포터의 소스는 portable_tool이 확인한다."""
    lp = template_engine()
    manifest = read_json(lp.MANIFEST_PATH)
    if (
        fmt.sha256(lp.TEMPLATE_PATH.read_bytes()) != manifest['template_sha256']
        or manifest['builder_sha256'] != fmt.sha256(Path(lp.__file__).read_bytes())
        or manifest['source_sha256'] != lp.source_hashes()
        or manifest.get('sentinel') != fmt.LP_MANIFEST_SENTINEL[:-1].decode('ascii')
    ):
        raise ValueError('ARM 도구와 소스 지문 불일치')
    pins = read_json(ROOT / 'packaging/binary-pins.json')
    # C-06: the two role-split executor templates are pinned in packaging/binary-pins.json.
    for pin_key, pin_path in TEMPLATE_PINS.items():
        if pins.get(pin_key) != fmt.sha256(pin_path.read_bytes()):
            raise ValueError(f'packaging/binary-pins.json의 실행기 템플릿 핀 불일치: {pin_key}')
    return lp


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
        elif re.fullmatch(r'files/porter/fp/[A-Za-z0-9._-]+\.zip', name):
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
    return receipt.get('package_variant'), bool(receipt.get('test_build'))


def check_same_patch_tools(members, receipt, references):
    """Runtime-only rebuild guard: NEMESIS chain-key inputs must equal the matching previous install ZIP.

    Compares lp-danpung/lp-native-porter/lp-dex-porter bytes, files/lp/ tables, fragment packs, app rules or
    porter pack, every [patch.N] section and package-version. Any difference means re-porting would run.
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


def native_bundle_for(features, *, include_adapter=False):
    return asm_package_rows.portable_bundle(features, include_adapter=include_adapter)


def native_feature_output(feature, stock_data, *, include_adapter=False):
    """Run exactly the ARM executable and upstream recipe used by the installed package."""
    members, manifest, _ = native_bundle_for([feature], include_adapter=include_adapter)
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


def _windows_native_host() -> bool:
    return sys.platform == 'win32'


def checked_rows(profile, directory, stock_root, porter_dir=None, extensions=None, *, allow_static_native_verify=False):
    base = read_json(REFERENCE)
    rows = profile['patches']
    if len(rows) != 13 or not profile['selectors'] or len(set(profile['selectors'])) != len(profile['selectors']):
        raise ValueError('차량 선택값 또는 패치 수 오류')
    for product in [profile['stock_product'], profile['target_product'], *profile['selectors']]:
        validate_id(profile['model'], product)
    if not {profile['stock_product'], profile['target_product']}.issubset(profile['selectors']):
        raise ValueError('차량 식별자와 배포 선택값 불일치')

    resolved_porter = _resolve_porter_dir(directory, porter_dir)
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
                    # Windows 정적 검증: 레시피/소스/조각 매니페스트 무결성 + 커밋 프로필 핀 대조.
                    # qualify.py가 Linux에서 같은 ZIP을 다시 조립할 때 아래 QEMU 분기를 거친다.
                    native_bundle_for([feature], include_adapter=ev6_codec.profile_uses_adapter(profile))
                    committed_prof = v040_profile(profile['id']) if profile['id'].endswith('/261103') else base
                    committed_row = next(r for r in committed_prof['patches'] if r['index'] == row['index'])
                    if (row['out_md5'] != committed_row['out_md5']
                            or row['output_sha256'] != committed_row['output_sha256']):
                        raise ValueError(f'{name}: 네이티브 출력이 등록 프로필과 다릅니다. Linux에서 지문을 먼저 갱신하세요.')
                else:
                    if _windows_native_host():
                        raise ValueError(f'{name}: qemu-arm-static으로 출력을 대조해야 하므로 Linux에서 실행하세요.')
                    output = native_feature_output(feature, stock_data,
                                                   include_adapter=ev6_codec.profile_uses_adapter(profile))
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

    # external의 danpung V2 표는 행 0개와 이 앱별 지문을 묶은 porter-pack 머리글 하나를 가진다.
    return members, porter_hashes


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
    mode,
    native_test_dir: Path | None = None,
    native_release_dir: Path | None = None,
    v040_porter_dir: Path | None = None,
    v040_porter_pins: Path | None = None,
    v040_porter_reference: Path | None = None,
    expected_patch_tools=None,
    d_native_dir: Path | None = None,
    verification_only: bool = False,
):
    """native는 등록된 아홉 조합의 설치본을, external은 등록되지 않은 프로필 하나의 검증용 지문 팩(engine=dex) ZIP을 만든다."""
    if mode not in ('native', 'external'):
        raise ValueError(f'지원하지 않는 패키징 모드: {mode!r}')
    native = mode == 'native'
    native_test = native_test_dir is not None
    native_release = native_release_dir is not None
    native_dir = native_test_dir if native_test else native_release_dir
    if int(native_test) + int(native_release) != int(native):
        raise ValueError('Native는 --mode native와 정식 또는 시험 조립 디렉터리 한 개만 사용합니다.')
    v040_inputs = v040_porter_dir, v040_porter_pins, v040_porter_reference
    if native:
        # 두 호스트에서 같은 ZIP을 조립한다. Windows 후보에는 설치 이름을 붙이지 않는다.
        if _windows_native_host() and not verification_only:
            raise ValueError('Windows의 Native 조립은 --verification-only 후보까지만 만듭니다. '
                             '설치 ZIP은 Linux에서 toolchain/chain/qualify.py가 시험을 마친 뒤 만듭니다.')
        if (sys.platform not in ('linux', 'win32') or binary_overrides or allow_held_delta
                or not all((stock_root, porter_dir, v040_porter_dir))):
            raise ValueError('Native는 Linux나 Windows에서 전체 체인의 순정 입력과 두 세대의 지문 팩으로만 조립합니다.')
        given = [p is not None for p in (porter_pins_path, v040_porter_pins, v040_porter_reference)]
        if native_release and any(given) or native_test and not all(given):
            raise ValueError('정식 Native는 등록된 지문 팩 핀만, 시험용 Native는 체인이 만든 핀과 V040 기준을 사용합니다.')
    elif any(p is not None for p in v040_inputs):
        raise ValueError('V040 지문 팩은 Native 조립에서만 사용합니다.')
    resolved_profile = profile_path.resolve()
    if resolved_profile.is_relative_to(ROOT.resolve()):
        for used, option in ((allow_held_delta, '--allow-held-delta'), (binary_overrides, '--override-binary'),
                             (porter_pins_path is not None, '--porter-pins')):
            if used:
                raise ValueError(f'{option}는 공개 저장소 밖의 비공개 프로필에서만 사용할 수 있습니다.')
    profile = read_json(profile_path)
    ref_profile = read_json(REFERENCE)
    if native_release and (resolved_profile != REFERENCE or fmt.sha256(profile_path.read_bytes()) != (
            ROOT / 'packaging/reference.sha256').read_text().strip()):
        raise ValueError('정식 Native는 등록된 기준 프로필로만 조립할 수 있습니다.')
    if not native and profile['id'] in fmt.MULTI_VEHICLE_PROFILE_IDS:
        raise ValueError(f'{profile["id"]}은 등록된 조합이므로 --mode native로 조립하세요.')
    if not stock_root:
        raise ValueError('새 포트에는 --stock이 필요합니다.')
    check_stock(profile, stock_root)
    adapter = ev6_codec.profile_uses_adapter(profile)
    if adapter:
        ev6_codec.check_adapter_stock(stock_root)
    extensions = extension_rows(profile, stock_root)
    if native and (extensions[0] or adapter):
        raise ValueError('Native에는 추가 라이브러리나 EV6 변환기를 함께 넣을 수 없습니다.')
    if native_test and (profile != dict(ref_profile, reference=False)
                        or read_json(v040_porter_reference) != v040_profile()):
        raise ValueError('시험용 Native의 V039·V040 기준 프로필이 다릅니다.')

    # Native도 두 세대의 소스 편집(지문 팩)을 검사한다. 설치 ZIP에는 이를 변환한 규칙만 담는다.
    base_members, porter_hashes = checked_rows(
        profile, profile_path.parent, stock_root, porter_dir=porter_dir, extensions=extensions,
        allow_static_native_verify=native and _windows_native_host(),
    )
    porter_members = {k: v for k, v in base_members.items() if k.startswith('files/porter/')}
    for member, src in read_json(ROOT / 'packaging/files.json').items():
        data = relative_file(ROOT, src).read_bytes()
        if member in base_members:
            raise ValueError(f'중복 패키지 파일 {member}')
        base_members[member] = data
    pins = read_json(ROOT / 'packaging/binary-pins.json')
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

    if native:
        canonical = {}
        for app in fmt.PORTER_APPS:
            canonical.update(_load_porter_app(v040_porter_dir, app)[0])
        for members, given_pins, folder, reference in (
                (porter_members, porter_pins_path, REFERENCE.parent, profile),
                (canonical, v040_porter_pins, ROOT / 'profiles' / V040_ID, v040_profile())):
            frozen = folder / 'porter-pins.json'
            if fmt.sha256(frozen.read_bytes()) != pins.get(frozen.relative_to(ROOT).as_posix()):
                raise ValueError(f'packaging/binary-pins.json의 porter-pins.json 해시 불일치: {frozen}')
            # 시험본은 이 체크아웃의 백엔드로 만든 핀을 쓴다. 나머지 값은 등록된 핀과 같아야 한다.
            if native_test and read_json(given_pins) != dict(read_json(frozen), backend_sources_sha256=backend_sha):
                raise ValueError(f'시험용 Native의 지문 팩과 기준 핀 불일치: {frozen}')
            fmt.validate_porter_pins(members, read_json(given_pins or frozen), reference,
                                     backend_sources_sha256=backend_sha)
    elif porter_pins_path is not None:
        fmt.validate_porter_pins(porter_members, read_json(porter_pins_path), ref_profile,
                                 backend_sources_sha256=backend_sha)
    elif (profile_path.parent / 'porter-pins.json').is_file():
        own_pins = read_json(profile_path.parent / 'porter-pins.json')
        fmt.validate_porter_pins(porter_members, own_pins, profile,
                                 backend_sources_sha256=backend_sha if 'backend_sources_sha256' in own_pins else None)

    lp = check_templates()
    template = lp.TEMPLATE_PATH.read_bytes()

    portable = [fid for _, fid in fmt.NATIVE_TARGETS.values()] + [r["feature"] for r in extensions[0]]
    native_bundle, fragment_table, _ = native_bundle_for(portable, include_adapter=adapter)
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

    integrity_pairs = {}
    if native:
        profiles = [profile if pid == profile['id'] else read_json(ROOT / 'profiles' / pid / 'profile.json')
                    for pid in sorted(fmt.MULTI_VEHICLE_PROFILE_IDS)]
        for index, (name, feature) in fmt.NATIVE_TARGETS.items():
            by_stock = {}
            for vehicle in profiles:
                row = next(r for r in vehicle['patches'] if r['index'] == index)
                source, output = row['stock_md5'], row['out_md5']
                if (row['key'] != name or row['native_recipe'] != feature
                        or not all(re.fullmatch('[0-9a-f]{32}', h or '') for h in (source, output))
                        or by_stock.setdefault(source, output) != output):
                    raise ValueError(f'{name}: 차종별 순정/출력 지문 불일치')
            if len(by_stock) > 1:
                integrity_pairs[name] = [f'{source}:{by_stock[source]}' for source in sorted(by_stock)]

    members = {k: v for k, v in base_members.items() if not (native and k in porter_members)}
    if native:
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
    else:
        porter_pack = lp.porter_pack_digest(porter_hashes)
    members['bin/DCore'] = dcore
    members.update(d_lib_members)
    audit_binaries(members, pins, overrides=overrides)
    # DANPUNG_LP_MANIFEST_V2: lp-danpung only carries the dex table digest (C-06).
    members['bin/lp-danpung'], members[fmt.LP_ROLES['danpung'][1]] = lp.stamp_role(
        template, lp.ROLE_DEX, fmt.LABEL, fmt.PACKAGE_VERSION, [], porter_pack=porter_pack)
    members.update(native_runtime)
    members['bin/lp-native-porter'] = native_tool_bytes
    members[fmt.LP_ROLES['native-porter'][1]] = native_table
    if any(k.endswith('.lpd') for k in members):
        raise ValueError('설치 패키지에 .lpd가 포함되어 있습니다.')
    members['dp-manager/livepatch-targets.txt'] = fmt.render_livepatch_targets(rows, perms, asm_pairs=integrity_pairs)

    if native:
        os_ids, models_str = list(fmt.NATIVE_SELECTORS), fmt.UNIVERSAL_MODELS
        desc = ('국내형 Gen5W Native 실차 시험본(S2). V039·V040 등록 조합 외에는 순정 파일 호환성을 검사하며 결과가 불명확하면 중단합니다. '
                if native_test else
                '국내형 Gen5W Native 범용 설치본. V039·V040 등록 조합 외에는 순정 파일 호환성 검사 후 적용합니다. ')
    else:
        os_ids, models_str = list(profile['selectors']), profile['model']
        desc = f'{profile["name"]}용 무선 Android Auto·CarPlay, 계기판 길안내와 공조 연동. '
    desc += f'NEMESIS {fmt.NEMESIS_MIN} 이상이 필요합니다.'
    if any(c in desc for c in '\r\n|'):
        raise ValueError('차종 이름에 허용되지 않는 문자가 있습니다.')
    dex_engine = 'exec' if native else 'dex'
    variant = 'native' if native else 'universal'
    members['NEMESIS.data'] = fmt.render_inner_descriptor(
        fmt.PACKAGE_VERSION, rows, perms, os_ids, models_str, desc, dex_engine=dex_engine)
    build_tier = 'fast-test' if native_test else 'official-release'
    # 기기에서 읽는 첫 줄 뒤에, 내부 패키지만 있어도 출고 리비전을 대조할 수 있게 커밋을 적는다.
    members['BUILD'] = (f'{fmt.LABEL} target={profile["target_product"]} variant={variant} '
                        f'tier={build_tier}{" native_test=1" if native_test else ""} livepatch={fmt.NEMESIS_MIN} wave={fmt.WAVE}\n'
                        + (' '.join(f'{k}={v}' for k, v in revisions.items()) + '\n' if commit else '')).encode('ascii')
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
    fmt.settings_contract(None, members['scripts/preun.sh'], members['files/settings-default.conf'])
    inner = fmt.make_zip(members)
    safe = safemode()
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
        **({'receipt_format': fmt.RECEIPT_FORMAT, 'arm_tests': fmt.ARM_TESTS,
            'native_rule_count': len(fmt.DEX_NATIVE_RULES), 'fast_delta_count': 0} if native else {}),
        **({'test_build': True, 'native_test': True} if native_test else {}),
        'dex_engine': dex_engine,
        'profile_sha256': fmt.sha256(profile_path.read_bytes()),
        'package_sha256': fmt.sha256(inner),
        'payload_sha256': fmt.payload_sha256(members),
        'safemode_sha256': fmt.sha256(safe),
        'outer_sources': 0,
        'source_repository': 'Danpung public repository (same version and commit)',
        'members': {n: fmt.sha256(d) for n, d in sorted(members.items())},
    }
    if expected_patch_tools is not None:
        check_same_patch_tools(members, receipt, expected_patch_tools)
    if native:
        fmt.native_receipt(receipt)
        fmt.validate_native_build(members['BUILD'], build_tier)
    outer_files = {
        'NEMESIS.data': b'[nemesis]\nversion=1.0\ntype=install\npath=packages/danpung.zip\n',
        'packages/danpung.zip': inner,
        'BUILD_RECEIPT.json': dump(receipt),
    }
    fmt.verify_no_outer_sources(outer_files)
    tag = ('_Native_Test' if native_test else '_Native') if native else ''
    return {f'Danpung_{fmt.VERSION}{tag}_Install.zip': fmt.make_zip(outer_files), fmt.SAFEMODE_NAME: safe}


def _qualify_installs(installs, ledger, *, env=None, timeout=None):
    """Qualify each staged archive before the caller publishes the directory."""
    for install in installs:
        receipt = install.with_name('cp-history-receipt-native.json')
        result = subprocess.run([sys.executable, '-I', '-B', ROOT / 'tools/cp_history_check.py',
                                 '--strict-all-engines', '--archive', install, '--ledger', ledger,
                                 '--receipt', receipt], env=env, timeout=timeout)
        if not receipt.is_file():
            raise ValueError(f'{install.name}: CarPlay 출고 영수증 누락 (rc={result.returncode})')
        report = read_json(receipt)
        if (result.returncode or report['status'] != 'PASS' or report['failed'] or report['missing']
                or report['skipped'] or report['archive_sha256'] != fmt.sha256(install.read_bytes())):
            raise ValueError(f"{install.name}: CarPlay 출고 검증 {report['status']} "
                             f"(rc={result.returncode}), 실패 {report['failed']}, "
                             f"누락 {report['missing']}, skip {report['skipped']}")
        receipt.with_name('cp-history-receipt.json').write_bytes(receipt.read_bytes())


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('--mode', choices=('native', 'external'),
                     help='native는 등록 아홉 조합의 Native ZIP, external은 등록되지 않은 프로필 하나를 확인하는 지문 팩(engine=dex) ZIP')
    cli.add_argument('--profile', type=Path)
    cli.add_argument('--d-native-dir', type=Path,
                     help='D-native 산출물 디렉터리 또는 build-d-native.py --output 경로 (기본 build/d-native)')
    cli.add_argument('--stock', type=Path, help='해당 펌웨어의 로컬 system 디렉터리')
    cli.add_argument('--porter-dir', type=Path, help='앱 편집을 담은 porter 지문 팩 디렉터리')
    cli.add_argument('--porter-pins', type=Path, help='공개 저장소 밖의 프로필에 쓰는 임시 porter-pins.json')
    cli.add_argument('--v040-porter-dir', type=Path, help='Native에서 함께 검사할 V040 지문 팩')
    cli.add_argument('--v040-porter-pins', type=Path, help='시험용 Native의 V040 지문 팩 핀')
    cli.add_argument('--v040-porter-reference', type=Path, help='시험용 Native의 V040 기준 프로필')
    native_dirs = cli.add_mutually_exclusive_group()
    native_dirs.add_argument('--native-test-dir', type=Path, help='Native 시험용(S2) ARM DEX 포터와 세대별 규칙')
    native_dirs.add_argument('--native-release-dir', type=Path, help='Native 정식 구성용 ARM DEX 포터와 세대별 규칙 (새 설치 시 CarPlay 공조·테마 켜짐)')
    cli.add_argument('--output', type=Path, required=True, help='새 결과 디렉터리')
    cli.add_argument('--verification-only', action='store_true', help='시험 전 후보 ZIP만 생성 (--mode에 필수)')
    alone = cli.add_mutually_exclusive_group()
    alone.add_argument('--safemode-only', action='store_true', help='독립적인 안전 모드 USB만 생성')
    alone.add_argument('--stock-extract-only', action='store_true', help='독립적인 순정 /system 추출 USB만 생성')
    alone.add_argument('--native-fragment', action='append', metavar='FEATURE',
                       help='등록한 지문과 .S로 독립 NEMESIS USB 생성. 기능마다 반복 지정')
    cli.add_argument('--fragment-version', metavar='VERSION',
                     help=f'조각 팩의 NEMESIS 버전을 명시적으로 지정 (기본 단풍 {fmt.PACKAGE_VERSION})')
    cli.add_argument('--allow-held-delta', action='store_true',
                     help='공개 저장소 밖의 비공개 프로필에서만 보류 iAP2 델타를 허용')
    cli.add_argument('--override-binary', action='append', default=[], metavar='MEMBER=PATH',
                     help='공개 저장소 밖의 비공개 프로필에서 재빌드한 프로젝트 바이너리 교체')
    cli.add_argument('--expect-same-patch-tools', action='append', type=Path, metavar='PREVIOUS_INSTALL_ZIP',
                     help='런타임 단독 재빌드: 이전 설치 ZIP과 패치 실행기·표·규칙·[patch.N]이 같아야 함(반복 지정)')
    args = cli.parse_args()
    standalone = args.safemode_only or args.stock_extract_only or args.native_fragment
    if standalone and args.mode:
        cli.error('안전 모드·순정 추출·독립 조각 USB는 --mode 없이 생성합니다.')
    if standalone and (args.native_test_dir or args.native_release_dir or args.expect_same_patch_tools):
        cli.error('독립 USB에는 Native 조립 폴더나 --expect-same-patch-tools를 사용하지 않습니다.')
    if not standalone and not args.mode:
        cli.error('--mode native 또는 --mode external을 지정하세요.')
    if args.mode and not args.verification_only:
        cli.error('이 도구는 시험 전 후보만 만듭니다. --verification-only를 사용하세요. '
                  'Native 설치 ZIP은 toolchain/chain/qualify.py가 시험을 마친 뒤 만듭니다.')
    if args.fragment_version is not None and not args.native_fragment:
        cli.error('--fragment-version은 --native-fragment에서 사용합니다.')
    if args.native_fragment and any((args.stock, args.porter_dir, args.porter_pins,
                                     args.allow_held_delta, args.override_binary)):
        cli.error('독립 조각 팩에는 순정 전체·DEX·실행 파일 교체 인자를 사용하지 않습니다.')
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
        files = build(
            args.profile or REFERENCE,
            args.stock,
            allow_held_delta=args.allow_held_delta,
            binary_overrides=overrides or None,
            porter_dir=args.porter_dir, v040_porter_dir=args.v040_porter_dir,
            v040_porter_pins=args.v040_porter_pins, v040_porter_reference=args.v040_porter_reference,
            porter_pins_path=args.porter_pins,
            mode=args.mode,
            native_test_dir=args.native_test_dir,
            native_release_dir=args.native_release_dir,
            expected_patch_tools=args.expect_same_patch_tools,
            d_native_dir=args.d_native_dir,
            verification_only=args.verification_only,
        )
        files = {name.replace('_Install.zip', '_Verification.zip'): data for name, data in files.items()}
    if args.output.exists():
        raise ValueError('새 결과 디렉터리를 지정하세요.')
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as temp:
        ready = Path(temp) / 'usb'
        ready.mkdir()
        for name, data in files.items():
            (ready / name).write_bytes(data)
        sums = ''.join(f'{fmt.sha256(data)}  {name}\n' for name, data in sorted(files.items()))
        (ready / 'SHA256SUMS').write_bytes(sums.encode())
        ready.rename(args.output)
    print(sums, end='')


if __name__ == '__main__':
    try:
        main()
    except (ValueError, KeyError, struct.error, zlib.error, OSError) as error:
        sys.exit(f'패키지 생성 중단 — {error}')
