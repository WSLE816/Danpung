"""차종별 순정 입력 조회, 프로필 생성, 패키지용 델타 검증."""
import argparse
from contextlib import contextmanager
from functools import lru_cache
import hashlib
import json
import os
import re
import struct
import sys
import tempfile
import time
import zlib
from pathlib import Path, PurePosixPath

if os.name == 'posix':
    import fcntl
else:
    import msvcrt


if __name__ == '__main__' and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

ROOT = Path(__file__).resolve().parents[1]
REFERENCE = ROOT / 'profiles/hyundai/neev/kor/260902/profile.json'
HELD_DELTA = 'a3e880b064627b9b31656a9a0daa8829c80e3be04880103ce8adc50bf60eb5b3'
HELD_DELTAS = frozenset({
    HELD_DELTA,
})


def require_reviewed_delta(data):
    fingerprint = hashlib.sha256(data).hexdigest()
    if fingerprint == HELD_DELTA or fingerprint in HELD_DELTAS:
        raise ValueError('구형 미수리 iAP2 결함 델타입니다. 상위 TLV 경계 검사가 통합된 libiap2session.tbt.lpd만 바인딩할 수 있습니다.')
    return fingerprint


def read_json(path):
    return json.loads(path.read_text(encoding='utf-8'))


def dump(value):
    return (json.dumps(value, ensure_ascii=False, indent=2) + '\n').encode()


def relative_file(base, name):
    rel = PurePosixPath(name)
    if rel.is_absolute() or not rel.parts or '..' in rel.parts or '\\' in name or ':' in name:
        raise ValueError(f'허용되지 않는 상대 경로 {name!r}')
    path = (base / rel).resolve()
    if not path.is_relative_to(base.resolve()):
        raise ValueError(f'입력 폴더 밖의 파일 {name!r}')
    return path


def identity(data):
    return {'size': len(data), 'md5': hashlib.md5(data).hexdigest(),
            'sha256': hashlib.sha256(data).hexdigest()}


def check_stock(profile, stock):
    differences = []
    for name, expected in profile['stock'].items():
        path = relative_file(stock, name)
        if not path.is_file():
            differences.append(f'{name} — 파일 없음')
        elif identity(path.read_bytes()) != expected:
            differences.append(f'{name} — 크기 또는 해시 다름')
    if differences:
        raise ValueError('\n'.join(differences))


def delta_result(stock, delta):
    """LPD1을 메모리에서 적용하고 엔진의 크기 상한과 두 파일 지문을 검사한다."""
    if (os.environ.get('DANPUNG_LPD_CACHE') == '1' and type(stock) is bytes and type(delta) is bytes
            and len(delta) >= 28):
        # Bound the retained input and verified output bytes, including unusually large ports.
        output_size = struct.unpack_from('<I', delta, 24)[0]
        if len(stock) + len(delta) + output_size <= 8 << 20:
            return _cached_delta_result(stock, delta)
    return _apply_delta(stock, delta)


def _apply_delta(stock, delta):
    if len(stock) > 8 << 20 or not 52 <= len(delta) <= 6 << 20 or delta[:4] != b'LPD1':
        raise ValueError('LPD1 입력 형식 또는 크기 오류')
    size = struct.unpack_from('<I', delta, 24)[0]
    compression, payload_size = struct.unpack_from('<II', delta, 44)
    if len(stock) != struct.unpack_from('<I', delta, 4)[0] or hashlib.md5(stock).digest() != delta[8:24]:
        raise ValueError('델타와 순정 입력 불일치')
    if size > 12 << 20 or payload_size != len(delta)-52 or compression not in (0, 1):
        raise ValueError('델타 헤더 오류')
    body = delta[52:]
    if compression:
        inflater = zlib.decompressobj(-15)
        body = inflater.decompress(body, (16 << 20) + 1)
        if len(body) > 16 << 20 or not inflater.eof or inflater.unused_data:
            raise ValueError('압축 데이터 범위 오류')
    n = struct.unpack_from('<I', body)[0]
    end = 4 + 12*n
    if end + 8 > len(body):
        raise ValueError('델타 제어표 범위 오류')
    diff_len = struct.unpack_from('<I', body, end)[0]
    extra_off = end + 4 + diff_len
    extra_len = struct.unpack_from('<I', body, extra_off)[0]
    if extra_off + 4 + extra_len != len(body):
        raise ValueError('델타 데이터 길이 오류')
    dp, ep, old = end + 4, extra_off + 4, 0
    result = bytearray()
    for x, y, jump in struct.iter_unpack('<iii', body[4:end]):
        if min(x,y) < 0 or dp+x > extra_off or ep+y > len(body) or len(result)+x+y > size:
            raise ValueError('델타 구간 범위 오류')
        result.extend((body[dp+i]+(stock[old+i] if 0 <= old+i < len(stock) else 0)) & 255 for i in range(x))
        result.extend(body[ep:ep+y])
        old += x+jump
        dp += x
        ep += y
    if dp != extra_off or ep != len(body) or len(result) != size or hashlib.md5(result).digest() != delta[28:44]:
        raise ValueError('델타 복원 결과 불일치')
    return bytes(result)


# Keys compare the complete immutable inputs. Only successful restorations enter the cache.
_cached_delta_result = lru_cache(maxsize=32)(_apply_delta)


def validate_id(model, product):
    if not re.fullmatch(r'[a-z0-9_]+', model) or not re.fullmatch(r'[A-Z0-9_]+\.KOR\.[A-Z0-9_.]+', product):
        raise ValueError('모델 코드 또는 한국형 펌웨어 문자열 형식 오류')


def create(args):
    base = read_json(REFERENCE)
    # DEX/config-only profiles can be drafted with this standalone script.
    # Native drafts also require the recipe. Changed inputs lose inherited outputs below.
    if any(row['kind'] == 'so' for row in base['patches']):
        if __package__:
            from .package_format import native_output_reference
        else:
            from package_format import native_output_reference
        base = native_output_reference(base)
    validate_id(args.model, args.product)
    validate_id(args.model, args.target)
    if args.output.exists():
        raise ValueError('새 프로필 디렉터리를 지정하세요.')
    if not re.fullmatch(r'[a-z0-9_-]+(/[a-z0-9_-]+){3}', args.id):
        raise ValueError('프로필 ID 형식은 제조사/모델/지역/펌웨어입니다.')
    old_model = base['model']
    base.update(id=args.id, name=args.name, stock_product=args.product, target_product=args.target,
                selectors=list(dict.fromkeys([args.product,args.target])), model=args.model, reference=False)
    # Include the shared image only for the registered model and both exact build strings.
    registered_path = ROOT / 'profiles' / args.id / 'profile.json'
    if registered_path.is_file():
        registered = read_json(registered_path)
        if all(registered[k] == base[k] for k in ('model', 'stock_product', 'target_product')):
            base['selectors'] = registered['selectors']
    old_stock = base['stock']
    base['stock'] = {}
    for key in old_stock:
        new = key.replace(f'onebin/{old_model}/',f'onebin/{args.model}/')
        base['stock'][new] = identity(relative_file(args.stock, new).read_bytes())
    reuse = {}
    for row in base['patches']:
        row['stock_rel'] = row['stock_rel'].replace(f'onebin/{old_model}/',f'onebin/{args.model}/')
        measured = base['stock'][row['stock_rel']]
        row['stock_md5'] = measured['md5']
        if row['kind'] == 'cfg':
            row['out_md5'] = None  # 실제 옵션은 키워드를 확인해 적용한다.
        elif row['kind'] == 'so':
            row.update(pkg_delta=None, delta_sha256=None)
            if measured != old_stock.get(row['stock_rel']):
                row['out_md5'] = None
                row.pop('output_sha256', None)
        elif (row['delta_sha256'] and measured == old_stock.get(row['stock_rel'])
              and relative_file(REFERENCE.parent,row['pkg_delta']).is_file()):
            data = relative_file(REFERENCE.parent,row['pkg_delta']).read_bytes()
            if require_reviewed_delta(data) != row['delta_sha256']:
                raise ValueError(f'{row["key"]} 기준 델타 지문 불일치')
            result = delta_result(relative_file(args.stock,row['stock_rel']).read_bytes(),data)
            if hashlib.md5(result).hexdigest() != row['out_md5']:
                raise ValueError(f'{row["key"]} 기준 복원 결과 불일치')
            reuse[row['pkg_delta']] = data
        else:
            row['out_md5'] = row['delta_sha256'] = None
            row.pop('output_sha256', None)
    args.output.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as scratch:
        draft = Path(scratch) / 'draft'
        draft.mkdir()
        for member,data in reuse.items():
            path = relative_file(draft,member)
            path.parent.mkdir(parents=True,exist_ok=True)
            path.write_bytes(data)
        (draft / 'profile.json').write_bytes(dump(base))
        draft.rename(args.output)
    print(f'프로필 생성. 순정 {len(base["stock"])}개, 동일 입력의 델타 {len(reuse)}개.')


@contextmanager
def profile_lock(profile_path):
    """Acquire an exclusive per-profile lock file across POSIX and Windows."""
    lock_path = profile_path.parent / '.profile.lock'
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    with lock_path.open('a+b') as handle:
        if os.name == 'posix':
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX)
            try:
                yield
            finally:
                fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        else:
            handle.seek(0, os.SEEK_END)
            if handle.tell() == 0:
                handle.write(b'\0')
                handle.flush()
            deadline = time.monotonic() + 60.0
            locked = False
            while True:
                handle.seek(0)
                try:
                    msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
                    locked = True
                    break
                except OSError:
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(0.01)
            try:
                yield
            finally:
                if locked:
                    handle.seek(0)
                    msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)


def bind(args):
    if args.profile.resolve() == REFERENCE:
        raise ValueError('새 차종 프로필을 지정하세요.')
    with profile_lock(args.profile):
        profile = read_json(args.profile)
        if profile.get('reference'):
            raise ValueError('새 차종 프로필을 지정하세요.')
        row = next((r for r in profile['patches'] if r['key'] == args.key and r['kind'] != 'cfg'), None)
        if row is None:
            raise ValueError('대상 목록에서 키를 찾을 수 없습니다.')
        if row['kind'] == 'so':
            raise ValueError('r5 네이티브 대상은 qualify-native로 검증하세요.')
        delta = args.delta.read_bytes()
        expected = args.expected.read_bytes()
        fingerprint = require_reviewed_delta(delta)
        stock = relative_file(args.stock, row['stock_rel']).read_bytes()
        if identity(stock) != profile['stock'][row['stock_rel']]:
            raise ValueError('순정 파일이 프로필과 다릅니다.')
        result = delta_result(stock, delta)
        if result != expected:
            raise ValueError('복원한 결과와 포팅 빌드 출력이 다릅니다.')
        if row['kind'] == 'odex' and not result.startswith(b'dex\n035\0'):
            raise ValueError('Dalvik DEX035 파일이 필요합니다.')
        if row['kind'] == 'so' and (result[:7] != b'\x7fELF\x01\x01\x01' or result[18:20] != b'\x28\0'):
            raise ValueError('ELF32 ARM 라이브러리가 필요합니다.')
        out_md5 = hashlib.md5(result).hexdigest()
        output_sha256 = hashlib.sha256(result).hexdigest()
        pkg_delta = 'patches/' + fingerprint + '.lpd'
        existing_delta = row.get('delta_sha256')
        existing_md5 = row.get('out_md5')
        existing_out_sha = row.get('output_sha256')
        if existing_delta is not None or existing_md5 is not None or existing_out_sha is not None:
            same = (
                existing_delta == fingerprint
                and existing_md5 == out_md5
                and existing_out_sha in (None, output_sha256)
            )
            if not same:
                raise ValueError(f'{args.key} 슬롯이 이미 다른 델타로 바인딩되어 있습니다.')
            out = relative_file(args.profile.parent, row.get('pkg_delta') or pkg_delta)
            need_profile_write = existing_out_sha != output_sha256 or not row.get('pkg_delta')
            if need_profile_write:
                row['output_sha256'] = output_sha256
                row['pkg_delta'] = row.get('pkg_delta') or pkg_delta
            need_delta_write = not out.is_file() or out.read_bytes() != delta
            if need_delta_write or need_profile_write:
                out.parent.mkdir(parents=True, exist_ok=True)
                with tempfile.TemporaryDirectory(dir=args.profile.parent) as scratch:
                    tmp = Path(scratch)
                    if need_delta_write:
                        (tmp / 'data').write_bytes(delta)
                        (tmp / 'data').replace(out)
                    if need_profile_write:
                        (tmp / 'profile').write_bytes(dump(profile))
                        (tmp / 'profile').replace(args.profile)
            print(f'{args.key} 순정 입력과 복원 출력을 확인했습니다.')
            return
        row.update(delta_sha256=fingerprint, out_md5=out_md5, output_sha256=output_sha256)
        # 해시 기반 이름을 써서 재실행 도중 중단되어도 기존 프로필은 계속 읽을 수 있다.
        row['pkg_delta'] = pkg_delta
        out = relative_file(args.profile.parent, row['pkg_delta'])
        out.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=args.profile.parent) as scratch:
            tmp = Path(scratch)
            (tmp / 'data').write_bytes(delta)
            (tmp / 'data').replace(out)
            (tmp / 'profile').write_bytes(dump(profile))
            (tmp / 'profile').replace(args.profile)
    print(f'{args.key} 순정 입력과 복원 출력을 확인했습니다.')


def qualify_native(args, *, audio_only=False):
    from package_format import NATIVE_TARGETS
    from package_usb import native_feature_output
    import ev6_codec
    if args.profile.resolve().is_relative_to((ROOT / 'profiles').resolve()):
        raise ValueError('외부 포팅 프로필을 지정하세요.')
    with profile_lock(args.profile):
        profile = read_json(args.profile)
        check_stock(profile, args.stock)
        adapter = ev6_codec.profile_uses_adapter(profile)
        if not audio_only:
            utils = relative_file(args.stock, "lib/" + ev6_codec.SONAME).read_bytes()
            if not adapter:
                try:
                    native_feature_output(ev6_codec.FEATURE, utils)
                except ValueError:
                    ev6_codec.check_adapter_stock(args.stock)
                    adapter = True
            else:
                ev6_codec.check_adapter_stock(args.stock)
        measured = []
        for index, (name, feature) in NATIVE_TARGETS.items():
            if audio_only and name != "libCarPlayAudio.so":
                continue
            row = next((r for r in profile["patches"] if r["index"] == index and r["key"] == name), None)
            if row is None or row["kind"] != "so":
                raise ValueError(f"{name}: r5 프로필 대상 계약 누락")
            original = relative_file(args.stock, row["stock_rel"]).read_bytes()
            result = identity(native_feature_output(feature, original,
                              include_adapter=adapter and feature == ev6_codec.FEATURE))
            if row.get("output_sha256") and result["sha256"] != row["output_sha256"]:
                raise ValueError(f"{name}: 이전 출력 지문과 불일치")
            row.update(native_recipe=feature, pkg_delta=None, delta_sha256=None, out_md5=result["md5"],
                       output_sha256=result["sha256"])
            measured.append(name)
        if adapter and not audio_only:
            profile["native_codec_adapter"] = "ev6aac"
        with tempfile.TemporaryDirectory(dir=args.profile.parent) as scratch:
            temp = Path(scratch) / "profile.json"
            temp.write_bytes(dump(profile))
            temp.replace(args.profile)
    print("어셈블리 포터 검증 완료: " + ", ".join(measured))


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    commands = cli.add_subparsers(dest='cmd',required=True)
    audit = commands.add_parser('check',help='순정 폴더를 프로필과 대조')
    audit.add_argument('--profile',type=Path,default=REFERENCE)
    audit.add_argument('--stock',type=Path,required=True)
    coverage = commands.add_parser('fast-coverage', help='순정 앱별 Fast 입력 재사용 범위 확인 (읽기 전용)')
    coverage.add_argument('--stock', type=Path, required=True, help='추출한 system 디렉터리')
    coverage.add_argument('--product', help='차량에서 확인한 ro.build.product (기본은 build.prop)')
    coverage.add_argument('--model', help='활성 모델 코드 또는 /system/onebin/ 하위 경로')
    coverage.add_argument('--json', action='store_true', help='경로와 차량 식별값을 제외한 JSON 출력')
    new = commands.add_parser('new',help='한국형 Gen5W의 새 프로필 작성')
    for flag in ('id','model','product','target','name'):
        new.add_argument('--'+flag,required=True)
    for flag in ('stock','output'):
        new.add_argument('--'+flag,type=Path,required=True)
    attach = commands.add_parser('bind',help='수정한 대상의 LPD를 실제 입력과 출력으로 검증')
    attach.add_argument('--key',required=True)
    for flag in ('profile','stock','delta','expected'):
        attach.add_argument('--'+flag,type=Path,required=True)
    audio = commands.add_parser('qualify-audio',help='실제 ARM 네이티브 포터로 새 차종의 오디오 레시피 검증·등록 (Linux)')
    for flag in ('profile','stock'):
        audio.add_argument('--'+flag,type=Path,required=True)
    native = commands.add_parser('qualify-native', help='실제 ARM 포터로 5종 재구성 및 조건부 AAC 공급자 검사 (Linux)')
    for flag in ('profile','stock'):
        native.add_argument('--'+flag,type=Path,required=True)
    args = cli.parse_args()
    if args.cmd == 'fast-coverage':
        if __package__:
            from .fast_coverage import report, summary
        else:
            from fast_coverage import report, summary
        try:
            data = report(args.stock, args.product, args.model)
        except (OSError, ValueError, KeyError, RuntimeError):
            cli.error('순정 폴더와 기준 프로필을 읽을 수 없습니다. 경로와 입력 파일을 확인하세요.')
        print(json.dumps(data, sort_keys=True) if args.json else summary(data))
    elif args.cmd == 'new':
        create(args)
    elif args.cmd == 'bind':
        bind(args)
    elif args.cmd == 'qualify-audio':
        qualify_native(args, audio_only=True)
    elif args.cmd == 'qualify-native':
        qualify_native(args)
    else:
        profile = read_json(args.profile)
        check_stock(profile,args.stock)
        print(f'순정 파일 {len(profile["stock"])}개 일치')


if __name__ == '__main__':
    try:
        main()
    except (OSError,ValueError,KeyError,struct.error,zlib.error) as exc:
        sys.exit(f'검증 중단 — {exc}')
