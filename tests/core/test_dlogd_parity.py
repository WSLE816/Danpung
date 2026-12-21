"""기본·상세 로그 필터(mksh 원본)와 Rust `DCore logd`의 바이트 단위 동등성 시험.

원본(oracle)은 `tests/fixtures/097r2/dp-manager/{logfilter.sh,detailfilter.sh,common.sh}`이며 수정하지 않는다.
원본 검사는 세 스크립트를 임시 디렉터리로 복사한 뒤 다음 경로 문자열만 임시 ROOT 아래로 바꾼다.
후속 버전 대조는 별도의 시험용 사본에 R3Oracle과 CP 세션 요약 규칙을 적용한다.

- `/proc/uptime`, `/proc/net/tcp`, `/proc/net/tcp6`, `/proc/sys/kernel/random/boot_id`
- `LL_ROOT=/data/nemesis/danpung-log`

`/proc/self/stat`(CPU 시간)은 바꾸지 않으며, 그 값(`filter_utime`·`filter_stime`)은 비교에서 뺀다.
PATH 맨 앞에는 가짜 `date`(환경 변수 `DANPUNG_LOGD_DATE`, 형식 `MM-DD HH:MM:SS`)와 아무 일도 하지 않는
`sync`를 둔다. `am`은 기본으로 두지 않고, btdev 시험에서만 고정 응답을 출력하는 가짜를 둔다.

Rust 쪽 계약(구현자가 맞춰야 하는 형태):

- `DCore logd basic|detail <SEGDIR> [SKIP_ARG [EPOCH_TOKEN MARKERS]]` — 스크립트와 같은 위치 인자 문법.
- `DCore logd basic|detail --seg DIR [--skip STAMP|N|-] [--epoch TOK --markers N]` — 플래그 형식.
- 환경: `DANPUNG_ROOT=ROOT`(장치 절대 경로를 ROOT 아래에서 해석: `/proc/uptime`, `/proc/net/tcp{,6}`,
  `/proc/sys/kernel/random/boot_id`, `/data/nemesis/danpung-log/{seg,faults,run}`),
  `DANPUNG_LOGD_DATE`(ROOT가 있을 때만 벽시계로 사용), 원본과 같은 PATH(`am`은 PATH로 실행), `LC_ALL=C`.
- SEGDIR는 두 엔진 모두 실제 호스트 경로로 받는다. 상세 필터의 장애 기록(`faults/`)은 SEGDIR가 문자 그대로
  `<ROOT>/data/nemesis/danpung-log/seg/sNNNNNN`이고 `<ROOT>/data/nemesis/danpung-log/faults`가 실제
  디렉터리일 때만 켜진다(원본의 `$LL_SEG/s[0-9]{6}` 비교와 같다).
- `DCore logd --spec`은 결정적인 JSON을 출력하고 0으로 끝난다.
- `DCore logd tee --shadow basic|detail --seg DIR [--shadow-dir SDIR]`은 stdin을 stdout으로 바이트 그대로 넘기고
  0으로 끝난다.

비교 규칙: 두 엔진이 만든 `<ROOT>/data/nemesis/danpung-log` 아래 모든 파일(이름+바이트), 종료 코드,
stdout·stderr(둘 다 비어 있어야 함)를 그대로 비교한다. 단 `filter.stats`의 `filter_utime`·`filter_stime`,
`detail.stats`의 `filter_utime`·`filter_stime`·`max_lag_s`, `live.kv`의 `up=` 행 값만 제외한다.
원본이 stderr에 무엇인가를 쓰는 경우는 기록해 두고 그 경우에 한해 Rust는 stdout만 비교한다.

실행:

- Windows: `python -B -m unittest tests/core/test_dlogd_parity.py -v` (WSL로 다시 실행한다)
- WSL/Linux: `PYTHONDONTWRITEBYTECODE=1 python3 -I -B tests/core/test_dlogd_parity.py -v`

환경 변수:

- `MKSH`: mksh R43 경로(기본 `~/.cache/danpung/privacy-mksh-R43/mksh`).
- `DANPUNG_DCORE_HOST_BIN`: 호스트용 DCore 경로. 없으면 `src/d-native`를 저장소 밖
  `~/.cache/danpung/dlogd-parity-target`에 `cargo build --release -p d-core --offline --locked
  --target i686-unknown-linux-musl`로 빌드한다(`~/.cache/danpung/rust-1.98.1`의 cargo와 `rust-lld`,
  `-Clinker-flavor=ld.lld`; rust-lld가 없으면 호스트 대상 빌드와 zig cc 래퍼로 대신한다).
- `DANPUNG_DCORE_BIN`을 지정하면 전수 차분·카나리 퍼즈와 ARM 표본 시험에 같은 ELF를 사용한다.
  실행에는 `qemu-arm-static`(또는 `DANPUNG_TEST_QEMU`)이 필요하다.
- `DANPUNG_DLOGD_FULL=1`: 장시간 모드. 퍼즈 100만 줄, 표본 20묶음×5,000줄.
- `DANPUNG_DLOGD_FUZZ_LINES`: 퍼즈 줄 수를 직접 지정(기본: 장시간 모드 1,000,000, 아니면 50,000).
- `DANPUNG_DLOGD_FUZZ_SEED`, `DANPUNG_DLOGD_FUZZ_BATCHES`, `DANPUNG_DLOGD_FUZZ_BATCH_LINES`,
  `DANPUNG_DLOGD_FUZZ_CHUNK`: 퍼즈 시드·표본 묶음 수·묶음 크기·전수 차분 조각 크기.

Rust 엔진이 아직 없거나 `logd`를 모르면 Rust 비교 시험은 건너뛰지 않고 실패한다. 원본 자체 점검 시험
(`OracleSelfCheckTest`)은 Rust 없이 실행된다.

한계: `/proc/uptime`을 고정하므로 가동 시간 차이에 기대는 경로(cplink `first`/`last`의 0이 아닌 값, btdev 재무장
20초, near·audiowant 2초 간격, crash sync 5초 간격, 에폭 단조 시계 비교)는 차이 0인 경우만 비교한다.
퍼즈의 두 엔진 실행은 회전으로 버려지는 줄이 없도록 기본 5,000줄 조각으로 나눠 모든 저장 줄을 검사한다.
"""
from concurrent.futures import ProcessPoolExecutor
from functools import lru_cache
import gzip
import hashlib
import json
import os
from pathlib import Path
import random
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest


REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO))
from tests.core.r2_oracle import read_script

RUNTIME = REPO / "packaging/runtime/dp-manager"
SCRIPTS = ("logfilter.sh", "detailfilter.sh", "common.sh")
LOG_REL = "data/nemesis/danpung-log"
BOOT_ID = "3f2c1a00-0000-4000-8000-00000000d10d"
UPTIME = "12345.67 23456.78\n"
DEFAULT_DATE = "12-01 09:00:00"
FULL = os.environ.get("DANPUNG_DLOGD_FULL") == "1"
FORWARD_ENV = ("MKSH", "DANPUNG_DCORE_HOST_BIN", "DANPUNG_DCORE_BIN", "DANPUNG_TEST_QEMU", "DANPUNG_DLOGD_FULL",
               "DANPUNG_DLOGD_FUZZ_LINES", "DANPUNG_DLOGD_FUZZ_SEED", "DANPUNG_DLOGD_FUZZ_BATCHES",
               "DANPUNG_DLOGD_FUZZ_BATCH_LINES", "DANPUNG_DLOGD_FUZZ_CHUNK")
# 원본이 stderr에 쓴 사례. 요약에 그대로 보고한다.
ORACLE_STDERR = []


# ---------------------------------------------------------------------------------------------------------------
# 원본 셸과 가짜 도구
# ---------------------------------------------------------------------------------------------------------------
def find_mksh():
    cached = Path.home() / ".cache/danpung/privacy-mksh-R43/mksh"
    found = os.environ.get("MKSH") or (str(cached) if cached.is_file() else shutil.which("mksh"))
    return found if found and Path(found).is_file() else None


# 장치 경로 문자열. 앞에 단어 문자나 '.', '/'가 붙은 경우(이미 바뀐 경로)는 다시 바꾸지 않는다.
DEVICE_PATH = re.compile(r"(?<![\w./])/(proc/uptime|proc/net/tcp6?|proc/sys/kernel/random/boot_id)(?![\w/])")
LL_ROOT_LINE = "LL_ROOT=/data/nemesis/danpung-log"


@lru_cache(maxsize=64)
def oracle_bytes(name, runtime=RUNTIME):
    """고정한 r2 오라클을 가져온다. 별도 후보 경로를 지정하면 그 파일을 사용한다."""
    if runtime != RUNTIME:
        return (runtime / name).read_bytes()
    return read_script("dp-manager/" + name)


def prepare_program(dest, root, runtime=RUNTIME):
    """세 스크립트를 dest로 복사하고 장치 경로만 root 아래로 바꾼다. 바꾼 개수를 돌려준다."""
    dest.mkdir(parents=True, exist_ok=True)
    counts = {}
    for name in SCRIPTS:
        text = oracle_bytes(name, runtime).decode("latin-1")
        text, n = DEVICE_PATH.subn(lambda m: str(root) + m.group(), text)
        counts[name] = n
        if name == "common.sh":
            if text.count(LL_ROOT_LINE) != 1:
                raise AssertionError("common.sh의 LL_ROOT 정의를 찾지 못했습니다")
            text = text.replace(LL_ROOT_LINE, "LL_ROOT=" + str(root) + "/data/nemesis/danpung-log")
            counts["LL_ROOT"] = 1
        if DEVICE_PATH.search(text):
            raise AssertionError(f"{name}: 바뀌지 않은 장치 경로가 남았습니다")
        (dest / name).write_bytes(text.encode("latin-1"))
    return counts


FAKE_DATE = """#!/bin/sh
# 시험용 date: DANPUNG_LOGD_DATE(MM-DD HH:MM:SS)만 출력한다.
v=${DANPUNG_LOGD_DATE:-}
[ -n "$v" ] || exit 1
t=${v#* }
case "$1" in
    '+%m-%d %H:%M:%S') printf '%s\\n' "$v" ;;
    '+%m-%d') printf '%s\\n' "${v%% *}" ;;
    '+%H %M %S') h=${t%%:*}; r=${t#*:}; m=${r%%:*}; s=${r#*:}; printf '%s %s %s\\n' "$h" "$m" "$s" ;;
    *) exit 1 ;;
esac
"""
FAKE_SYNC = "#!/bin/sh\nexit 0\n"


def fake_am(result):
    return f"#!/bin/sh\necho 'Broadcasting: Intent {{ act=kr.danpung.ppdev.NUMBER }}'\necho 'Broadcast completed: result={result}'\n"


TCP_HEADER = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
TCP_FIXTURE = TCP_HEADER + (
    "   0: 00000000:1B58 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 101 1\n"
    "   1: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 102 1\n")
TCP6_FIXTURE = TCP_HEADER + (
    "   0: 00000000000000000000000000000000:1B58 00000000000000000000000000000000:0000 01 00000000:00000000 "
    "00:00000000 00000000  1000        0 103 1\n"
    "   1: 00000000000000000000000000000000:1B58 00000000000000000000000000000000:0000 06 00000000:00000000 "
    "00:00000000 00000000  1000        0 104 1\n")


class World:
    """한 엔진이 보는 고정된 장치 세계(임시 ROOT)."""

    def __init__(self, base, *, date=DEFAULT_DATE, am=None, tcp=True, faults=True, run=True, boot=True,
                 runtime=RUNTIME):
        self.root = Path(base)
        self.runtime = runtime
        self.date = date
        self.log = self.root / LOG_REL
        self.bin = self.root / "fakebin"
        for d in (self.root / "proc/sys/kernel/random", self.root / "proc/net", self.log / "seg", self.bin):
            d.mkdir(parents=True, exist_ok=True)
        (self.root / "proc/uptime").write_text(UPTIME)
        if boot:
            (self.root / "proc/sys/kernel/random/boot_id").write_text(BOOT_ID + "\n")
        if tcp:
            (self.root / "proc/net/tcp").write_text(TCP_FIXTURE)
            (self.root / "proc/net/tcp6").write_text(TCP6_FIXTURE)
        if faults:
            (self.log / "faults").mkdir()
        if run:
            (self.log / "run").mkdir()
        tools = {"date": FAKE_DATE, "sync": FAKE_SYNC}
        if am is not None:
            tools["am"] = fake_am(am)
        for name, body in tools.items():
            (self.bin / name).write_text(body)
            (self.bin / name).chmod(0o755)
        self._prog = None

    def program(self):
        if self._prog is None:
            self._prog = self.root / "oracle-prog"
            prepare_program(self._prog, self.root, self.runtime)
        return self._prog

    def seg(self, name="s000001"):
        path = self.log / "seg" / name
        path.mkdir(parents=True, exist_ok=True)
        return path

    def env(self, rust):
        env = {"PATH": f"{self.bin}:/usr/bin:/bin", "LC_ALL": "C", "DANPUNG_LOGD_DATE": self.date}
        if rust:
            env["DANPUNG_ROOT"] = str(self.root)
        return env


# ---------------------------------------------------------------------------------------------------------------
# 엔진
# ---------------------------------------------------------------------------------------------------------------
class Outcome:
    def __init__(self, rc, out, err):
        self.rc, self.out, self.err = rc, out, err

    def __repr__(self):
        return f"Outcome(rc={self.rc}, out={self.out[:200]!r}, err={self.err[:400]!r})"


def _default_signals():
    signal.signal(signal.SIGINT, signal.SIG_DFL)
    signal.signal(signal.SIGTERM, signal.SIG_DFL)
    signal.signal(signal.SIGPIPE, signal.SIG_DFL)


class OracleEngine:
    name = "oracle"

    def __init__(self, mksh):
        self.mksh = mksh

    def argv(self, world, kind, seg, args, flag_form=False):
        script = "logfilter.sh" if kind == "basic" else "detailfilter.sh"
        return [self.mksh, str(world.program() / script), str(seg), *args]

    def run(self, world, kind, seg, args=(), data=b"", timeout=600, flag_form=False, cwd=None):
        res = subprocess.run(self.argv(world, kind, seg, args), input=data, env=world.env(False),
                             capture_output=True, timeout=timeout, cwd=cwd, preexec_fn=_default_signals)
        if res.stderr:
            ORACLE_STDERR.append((kind, res.returncode, res.stderr[:300]))
        return Outcome(res.returncode, res.stdout, res.stderr)

    def popen(self, world, kind, seg, args=()):
        return subprocess.Popen(self.argv(world, kind, seg, args), env=world.env(False), stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, preexec_fn=_default_signals)


def enable_cp_probe_reference(world):
    """고정 셸이 승인한 실시간 행만 사용해 r10 이후의 live.kv를 독립 계산한다.

    r2 분류기는 cpdiag 1..15만 승인한다. 실제 차로 집합(16)과 item 2(18)는
    별도의 test_cp_parked_probe_uses_received_sets_only에서 직접 검사한다.
    """
    path = world.program() / "logfilter.sh"
    basic = path.read_text(encoding="latin-1")
    note = "live_note() {\n"
    summary = "lane.summary=$LIVE_N/$LIVE_M\n"
    if basic.count(note) != 1 or basic.count(summary) != 1:
        raise AssertionError("CP 요약 대조용 기본 필터 지점 누락")
    probe = r'''
PROBE_ROW= PROBE_N=0 PROBE_LIVE=0
probe_note() {
    local _n _ev _w _h _edge _offer _en _mode _sg _sp _fresh _failed
    set -- $OUT
    case "$1" in
        cpsess)
            field_of n "$@"; _n=$FIELD
            field_of ev "$@"; _ev=$FIELD
            if [ "$_ev" = 1 ]; then
                # A wired start also clears the previous wireless snapshot.
                PROBE_ROW= PROBE_N=0 PROBE_LIVE=0 LIVE_DIRTY=1
                field_of tr "$@"; [ "$FIELD" = 1 ] || return 0
                PROBE_N=$_n PROBE_LIVE=1 PROBE_PHASE=0 PROBE_GUARD=0
                PROBE_SCREEN='0;0;0' PROBE_SETUP='-1;-1;-1'
                field_of why "$@"; [ "$FIELD" = 16 ] && PROBE_GUARD=1
            elif [ "$_ev" = 3 ] && [ "$_n" = "$PROBE_N" ]; then
                PROBE_LIVE=0
            else
                return 0
            fi ;;
        cplayout)
            [ "$PROBE_LIVE" = 1 ] || return 0
            field_of n "$@"; [ "$FIELD" = "$PROBE_N" ] || return 0
            field_of ev "$@"; [ "$FIELD" = 3 ] && return 0
            field_of info "$@"
            if [ "$FIELD" = 1 ]; then
                field_of wmm "$@"; _w=$FIELD
                field_of hmm "$@"; _h=$FIELD
                field_of edge "$@"; _edge=$FIELD
                [ "$_w" -ge 0 ] || _w=0
                [ "$_h" -ge 0 ] || _h=0
                case "$_edge" in 1|2) ;; *) _edge=0 ;; esac
                PROBE_SCREEN="$_w;$_h;$_edge"
            fi
            field_of setup "$@"
            if [ "$FIELD" = 1 ]; then
                field_of offer "$@"; _offer=$FIELD
                field_of en "$@"; _en=$FIELD
                field_of sg "$@"; _sg=$FIELD
                field_of sp "$@"; _sp=$FIELD
                if (( _offer >= 0 && _en >= 0 && (_offer & _en) == _en )); then
                    # Bit 2 is optional for each mode.
                    case "$((_en & 11))/$_sg/$_sp" in
                        0/0/0) _mode=0 ;;
                        1/1/0) _mode=1 ;;
                        3/1/1|11/1/1) _mode=2 ;;
                        *) _mode=-1 ;;
                    esac
                    PROBE_SETUP="$_mode;$_offer;$_en"
                fi
            fi ;;
        cpdiag)
            [ "$PROBE_LIVE" = 1 ] || return 0
            field_of fresh "$@"; _fresh=$FIELD
            field_of failed "$@"; _failed=$FIELD
            (( (_fresh & 1) && !(_failed & 1) )) || return 0
            field_of state "$@"
            case "$FIELD/$PROBE_PHASE" in
                1/0|1/2) PROBE_PHASE=1 ;;
                0/1) PROBE_PHASE=2 ;;
                *) return 0 ;;
            esac ;;
    esac
    LIVE_DIRTY=1
    PROBE_ROW="
lane.cp_probe=v1;$PROBE_N;$PROBE_LIVE;$PROBE_SETUP;$PROBE_SCREEN;$PROBE_GUARD;$PROBE_PHASE;0;0;0;0;-"
}
live_note() {
    case "$OUT" in
        'cpsess v=2 '*|'cplayout v=2 '*|'cpdiag v=1 '*' stage=7 '*) probe_note ;;
    esac
'''
    basic = basic.replace(note, probe).replace(summary, summary.rstrip() + "$PROBE_ROW\n")
    path.write_text(basic, encoding="latin-1")


class R3Oracle(OracleEngine):
    """r2 원본을 보존하고 r3 이후 구독, 기록 예산, 표시와 익명화 규칙을 시험 사본에 적용한다.

    Rust 코드를 참조하지 않는다. 원본 기본 분류기로 소유자와 차선의 공개 표현을
    한 번 예측하고, 원본 상세 필터가 사건·마스킹·회전·통계를 독립적으로 계산한다.
    """
    loop = 'while IFS= read -r LINE || [ -n "$LINE" ]; do'

    def run(self, world, kind, seg, args=(), data=b"", timeout=600, flag_form=False, cwd=None):
        directory = Path(tempfile.mkdtemp(prefix="r3-reference-", dir=world.root))
        shutil.copytree(world.program(), directory, dirs_exist_ok=True)
        basic = (directory/"logfilter.sh").read_text(encoding="latin-1")
        if kind == "basic":
            cmd = '    append_long_stream "$STREAM_KIND" || failed'
            assert basic.count(cmd) == 1
            media_old = (
                '        DanpungMedia:I) case "$MSG" in\n'
                '            \'media v=2 \'*\' dir=\'*\' phone_titles=\'*) fixed_line media "$MEDIA dir:0:2 phone_titles:0:999999" "${MSG#media }" ;;\n'
                '            \'media v=2 \'*) fixed_line media "$MEDIA" "${MSG#media }" ;; *) false ;; esac ;;'
            )
            assert basic.count(media_old) == 1
            media_new = (
                '        DanpungMedia:I) case "$MSG" in\n'
                '            \'media v=3 \'*) r3_basic_media_v3 ;;\n'
                '            \'media v=2 \'*\' dir=\'*\' phone_titles=\'*) fixed_line media "$MEDIA dir:0:2 phone_titles:0:999999" "${MSG#media }" ;;\n'
                '            \'media v=2 \'*) fixed_line media "$MEDIA" "${MSG#media }" ;; *) false ;; esac ;;\n'
                '        DanpungClimate:[VDIWEF]|DanpungTheme:[VDIWEF]|DanpungExistingAp:[VDIWEF]) false ;;'
            )
            media_helper = r'''
MEDIA_V3_MIN=
MEDIA_V3_UNCHANGED=0
MEDIA_DROP=0
r3_basic_media_v3() {
    typeset _m3="${MEDIA/#v:2:2 /v:3:3 }"
    case "$MSG" in
        'media v=3 '*' dir='*' phone_titles='*) fixed_line media "$_m3 dir:0:2 phone_titles:0:999999" "${MSG#media }" || return 1 ;;
        'media v=3 '*) fixed_line media "$_m3" "${MSG#media }" || return 1 ;;
        *) return 1 ;;
    esac
    case " $MSG " in
        *' changed=0 '*)
            typeset _min="${STAMP:0:11}"
            if [ "$MEDIA_V3_MIN" != "$_min" ]; then MEDIA_V3_MIN=$_min; MEDIA_V3_UNCHANGED=0; fi
            if [ "$MEDIA_V3_UNCHANGED" -ge 6 ]; then MEDIA_DROP=1; OUT=; return 1; fi
            MEDIA_V3_UNCHANGED=$((MEDIA_V3_UNCHANGED + 1)) ;;
    esac
    return 0
}
'''
            patched = basic.replace(self.loop, media_helper + self.loop + "\n    MEDIA_DROP=0", 1)
            patched = patched.replace(media_old, media_new, 1)
            # 기존 공개 기준의 CP 부팅 창 안에서는 stage=7을 그대로 비교한다.
            # 창 밖의 DHCPACK 카나리는 기본 필터에 사건 이름 하나만 남긴다.
            previous = 'hostapd:I|hostapd:W|hostapd:E|dnsmasq:I) cp_active_line || cp_boot_line ;;'
            assert patched.count(previous) == 1
            patched = patched.replace(previous, r'''hostapd:I|hostapd:W|hostapd:E) cp_active_line || cp_boot_line ;;
        dnsmasq:I)
            cp_active_line || cp_boot_line || {
                case "$MSG" in
                    'DHCPACK('+([a-zA-Z0-9._-])') '?*)
                        _iface=${MSG#'DHCPACK('}
                        _iface=${_iface%%') '*}
                        [ "${#_iface}" -le 15 ] && OUT="apdhcp v=1 ev=ack" ;;
                    *) false ;;
                esac
            } ;;''', 1)
            patched = patched.replace(
                '[ "$AUDIO_DROP" -eq 0 ] && [ "$HUD_DROP" -eq 0 ] || continue',
                '[ "$AUDIO_DROP" -eq 0 ] && [ "$HUD_DROP" -eq 0 ] && [ "$MEDIA_DROP" -eq 0 ] || continue',
                1,
            )
            patched = patched.replace(cmd, cmd+'\n    case "$OUT" in "aacompact v=1 "*) append_long_stream nav || failed ;; esac', 1)
            script = directory/"logfilter.sh"
            script.write_text(patched, encoding="latin-1")
        else:
            # 각 입력 행마다 같은 순번에 한 줄을 만든다. 마스킹 값은 r2 기본 셸의
            # 자체 스키마·정수 범위 검사 결과다. 부팅·에폭 승인 순번에는 관여하지 않는다.
            # 단 상세 필터가 헤더 모양(19바이트 타임스탬프)·덤프 검사에서 먼저 버리는 줄은
            # DetailFilter::projection_text에 도달하지 않으므로 HUD 분당 한도를 소모하지 않는다.
            program = basic[:basic.index(self.loop)] + r'''
H2='[0-9A-Fa-f][0-9A-Fa-f]'
PAIRS8="$H2 $H2 $H2 $H2 $H2 $H2 $H2 $H2"
''' + self.loop + r'''
                case "${LINE:0:19}" in
                    [0-1][0-9]-[0-3][0-9]' '[0-2][0-9]:[0-5][0-9]:[0-5][0-9].[0-9][0-9][0-9]' ') ;;
                    *) print -r -- '<WITHHELD>'; continue ;;
                esac
                set -- ${LINE%%: *}
                TAG=$6 MSG=${LINE#*: } LEVEL=I PID=0 TID=0 OUT=
                case "$TAG/$MSG" in
                    HfDeviceBTCMSppApi*/*connectedAddress*|HfDeviceBTCMSppApi*/'Valid byte:'*|*/*iAP2LinkActionHandleData*)
                        print -r -- '<WITHHELD>'; continue ;;
                esac
                case "$LINE" in
                    *'< Dump '*|*' '[0-9A-F][0-9A-F][0-9A-F][0-9A-F]':  '[0-9A-F][0-9A-F]' '*)
                        print -r -- '<WITHHELD>'; continue ;;
                esac
                case "$MSG" in
                    *$PAIRS8*) print -r -- '<WITHHELD>'; continue ;;
                esac
                case "$TAG" in
                    DanpungLane|DanpungCpLanes) own_line ;;
                    DanpungPPSwitch) switch_line ;;
                    DanpungPPOwner) owner_line || owner_auto_line || owner_keepbt_line || owner_fallback_line ||
                        owner_cpstop_line || owner_call_line || owner_aaclim_line || owner_cplayout_line ;;
                    *) false ;;
                esac || OUT='<WITHHELD>'
                print -r -- "$OUT"
            done
            '''
            projection = directory/"reference-basic.sh"
            projection.write_text(program,encoding="latin-1")
            scratch=directory/"basic-output"
            scratch.mkdir()
            env=world.env(False)
            with (directory/"rows").open("wb") as output:
                subprocess.run([self.mksh,str(projection),str(scratch)],env=env,input=data,stdout=output,stderr=subprocess.PIPE,check=True,timeout=timeout)
            script=directory/"detailfilter.sh"
            body=script.read_text(encoding="latin-1")
            def replace(old,new):
                nonlocal body
                assert body.count(old)==1,old
                body=body.replace(old,new)
            replace(self.loop, r'''
TOUCH_EV_SEC=0
WIRELESS_LINES=0
MEDIA_V3_MIN=
MEDIA_V3_CNT=0
T0_0=0; T0_1=0; T0_2=0; T0_3=0; T0_4=0; T0_5=0; T0_6=0; T0_7=0
T0_8=0; T0_9=0; T0_10=0; T0_11=0; T0_12=0; T0_13=0; T0_14=0; T0_15=0
r3_num_range() {
    typeset _v="$1" _lo="$2" _hi="$3" _d
    _d=${_v#-}
    case "$_d" in ''|*[!0-9]*|0?*) return 1 ;; esac
    [ "$_v" = "-0" ] && return 1
    [ "${#_d}" -ge 10 ] && return 1
    [ "$_v" -ge "$_lo" ] && [ "$_v" -le "$_hi" ]
}
r3_media_ok() {
    typeset _b="$1" _version="$2" _spec="v:$2:$2 src:1:2 raw_src:-1:2 changed:0:1 active:0:1 state:-1:4 has_pos:0:1 dur_ok:0:1 key_ms:-1:99999 kind:0:4 why:0:18 input:0:1 auto:0:1 keys:0:999999 titles:0:999999"
    case "$_b" in
        *'  '*|*'	'*|' '*|*' ') return 1 ;;
        "media v=$_version "*' dir='*' phone_titles='*) _spec="$_spec dir:0:2 phone_titles:0:999999" ;;
        "media v=$_version "*) ;;
        *) return 1 ;;
    esac
    set -- ${_b#media }
    typeset _f _k _r _lo _hi _tok
    for _f in $_spec; do
        [ "$#" -gt 0 ] || return 1
        _tok=$1; shift
        _k=${_f%%:*}; _r=${_f#*:}; _lo=${_r%:*}; _hi=${_r#*:}
        case "$_tok" in "$_k="*) ;; *) return 1 ;; esac
        r3_num_range "${_tok#*=}" "$_lo" "$_hi" || return 1
    done
    [ "$#" -eq 0 ]
}
# Keep validated media bodies. Suppress session inference from a
# control-tainted header. Tabs can separate threadtime fields.
R_CTRL=$'\001-\010\013-\037\177'
R_HEX4='[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]'
R_HEX12="$R_HEX4$R_HEX4$R_HEX4"
r3_compact_source() {
    [ "$#" -ge 6 ] && display_uint "$3" 9999999 && display_uint "$4" 9999999 || return 1
    case "$5" in [VDIWEF]) ;; *) return 1 ;; esac
    shift 5
    case "$*" in ''|*[!a-zA-Z_' '-]*) return 1 ;; esac
    typeset _label="$*"
    [ "${#_label}" -le 64 ]
}
r3_tier0_take() {
    typeset _tag="$1" _lead="$2" _slot=15 _cur
    case "$_tag/$_lead" in
        climprobe/*|*/climprobe) _slot=0 ;;
        ccbind/*|*/ccbind) _slot=1 ;;
        cpdisp/*|*/cpdisp) _slot=2 ;;
        aavcfg/*|*/aavcfg) _slot=3 ;;
        aadisp/*|*/aadisp) _slot=4 ;;
        aasnap/*|*/aasnap) _slot=5 ;;
        aacompact/*|*/aacompact) _slot=6 ;;
        aatouch/*|*/aatouch) _slot=7 ;;
        danpung-cpc-admit/*|*/danpung-cpc-admit) _slot=8 ;;
        DanpungMedia/*) _slot=9 ;;
        TccCarPlay/*) _slot=10 ;;
        CarPlayService/*) _slot=11 ;;
        DanpungClimate/*|DanpungTheme/*) _slot=12 ;;
        DanpungPPOwner/*|DanpungPPSwitch/*|DanpungExistingAp/*) _slot=13 ;;
        DanpungLane/*|DanpungCpLanes/*|stockrestore/*|*/stockrestore) _slot=14 ;;
    esac
    eval "_cur=\$T0_$_slot"
    if [ "$_cur" -ge 64 ]; then
        RATE_DROPPED=$((RATE_DROPPED + 1))
        return 1
    fi
    eval "T0_$_slot=$((_cur + 1))"
    return 0
}
exec 8< "${0%/*}/rows"
''' + self.loop + '\n    IFS= read -r REF <&8')
            a=body.index('        *DanpungLane*)')
            z=body.index('    esac',a)
            body=body[:a]+body[z:]
            replace('    _display_diag=0',r'''    _display_diag=0
    ORIGINAL=$LINE
    set -- ${LINE%%: *}
    SOURCE=$6 BODY=${LINE#*: } LEVEL=$5 HIGH=0 TRANSPORT= _media_v3=0 _media_v2=0
    if [ "$SOURCE" = dalvikvm ]; then
        case "$BODY" in
            *kr.danpung.*|*Lkr/danpung/*) _scope=kr.danpung ;;
            *com.ev6.cpwl.Danpung*|*Lcom/ev6/cpwl/Danpung*) _scope=com.ev6.cpwl.Danpung ;;
            *) continue ;;
        esac
        case "$BODY" in
            *'Rejecting re-init'*) _kind='Rejecting re-init' ;;
            *'Could not find'*) _kind='Could not find' ;;
            *VerifyError*) _kind=VerifyError ;;
            *NoSuchMethod*) _kind=NoSuchMethod ;;
            *VFY:*) _kind=VFY: ;;
            *) continue ;;
        esac
        LINE="${LINE%%: *}: $_kind scope=$_scope"
    fi
    case "$SOURCE" in TccCarPlay|CarPlayService|DanpungClimate|DanpungCpLanes|DanpungPPOwner|DanpungLane|DanpungExistingAp|DanpungPPSwitch|aaside|aacompact|aatouch|aadisp|aavcfg|aactl|aasnap|ccbind|climprobe|cpdisp|stockrestore|danpung-*) HIGH=1 ;; esac
    case "$BODY" in *'AC : Recv ->'*|*'AC : Send <-'*|*danpung-*|*'aaside '*|*'aacompact '*|*'aatouch '*|*'aadisp '*|*'aavcfg '*|*'aactl '*|*'aasnap '*|*'ccbind '*|*'climprobe '*|*'cpdisp '*|*'stockrestore '*) HIGH=1 ;; esac
    if [ "$SOURCE" = "DanpungMedia" ]; then
        case "$BODY" in 'media v=2 '*)
            if r3_media_ok "$BODY" 2; then _media_v2=1; HIGH=1; fi ;;
        'media v=3 '*)
            if ! r3_media_ok "$BODY" 3; then SHAPE=$((SHAPE + 1)); continue; fi
            _media_v3=1; HIGH=1 ;;
        esac
    fi
    if [ "$_media_v2" -eq 1 ]; then
        case "${LINE%%: *}" in *[$R_CTRL]*)
            LINE="$STAMP 0 0 I <MASKED>: $BODY"
            MASKED=$((MASKED + 1)) ;;
        esac
    fi
    case "$SOURCE/$BODY" in HfDeviceBTCMSppApi*/*connectedAddress*|HfDeviceBTCMSppApi*/'Valid byte:'*|*/*iAP2LinkActionHandleData*) DUMPS=$((DUMPS+1)); continue ;; esac''')
            replace('            sess_put cp link summary 0 0 0 \'\' \'\' "$LL_CP_LINK_MESSAGE"\n        fi\n        continue ;;',
                    '            sess_put cp link summary 0 0 0 \'\' \'\' "$LL_CP_LINK_MESSAGE"\n            TRANSPORT="danpung-cp-link $LL_CP_LINK_MESSAGE"\n        else continue; fi ;;')
            replace('signal_put 81 cp transport peer_teardown; continue ;;','signal_put 81 cp transport peer_teardown; TRANSPORT="cp transport peer_teardown" ;;')
            replace('                        continue ;;\n                esac\n            fi\n            case "$LCASE"',
                    '                        TRANSPORT="cp transport $_why err=$CPL_VALUE" ;;\n                esac\n            fi\n            [ -n "$TRANSPORT" ] || case "$LCASE"')
            replace(
                '    case "${LINE:19:64}" in *DanpungPPOwner*|*DanpungMedia*|*BTCMService*|*CarPlay_:*|*MediaFocusControl*)',
                '    [ "$_media_v3" -eq 0 ] && case "${LINE:19:64}" in *DanpungPPOwner*|*DanpungMedia*|*BTCMService*|*CarPlay_:*|*MediaFocusControl*)',
            )
            replace('in DanpungPPOwner|DanpungMedia|MediaFocusControl)',
                    'in DanpungMedia) [ "$_media_v2" -eq 1 ] || continue ;; MediaFocusControl)')
            replace('    if ll_private_detail_field "$LCASE"; then',r'''    [ -z "$TRANSPORT" ] || LINE="${LINE%%: *}: $TRANSPORT"
    if [ "$_display_diag" = 0 ]; then
        case "$SOURCE" in DanpungLane|DanpungCpLanes|DanpungPPOwner|DanpungPPSwitch) LINE="${LINE%%: *}: $REF" ;; esac
    fi
    case "$LCASE" in *road=*|*pairingid*|*pairing_id*|*'pairing id'*|*pairing-id*|*identifier=*|*device_name=*|*devicename=*|*mac=*|*bssid=*|*vin=*) SENSITIVE=1 ;; *) SENSITIVE=0 ;; esac
    if [ "$_media_v3" -eq 1 ] || [ "$_media_v2" -eq 1 ]; then
        false
    elif [ "$SENSITIVE" = 1 ] || ll_private_detail_field "$LCASE"; then''')
            replace('ll_private_detail_identity "${LINE:19}" && _private_id=1',r'''r3_extra_id() {
    typeset _rest="$1" _w
    # A standalone compact MAC must be withheld even in a damaged line.
    # The separate number masker handles twelve decimal digits.
    case "$_rest" in *$R_HEX12*)
        for _w in ${_rest//[!A-Za-z0-9_]/ }; do
            case "$_w" in $R_HEX12) case "$_w" in *[a-fA-F]*) return 0 ;; esac ;; esac
        done ;;
    esac
    case "$_rest" in
        *[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]-[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]-[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]-[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]-[0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F][0-9a-fA-F]*)
            return 0 ;;
    esac
    return 1
}
    { ll_private_detail_identity "${LINE:19}" || r3_extra_id "${LINE:19}" || ll_private_network_text "$LCASE"; } && _private_id=1''')
            replace(
                '        SEC=${LINE:0:14} SEC_T=$_t ALT_EXEMPT_SEC=0',
                '        SEC=${LINE:0:14} SEC_T=$_t ALT_EXEMPT_SEC=0 TOUCH_EV_SEC=0 WIRELESS_LINES=0\n'
                '        T0_0=0; T0_1=0; T0_2=0; T0_3=0; T0_4=0; T0_5=0; T0_6=0; T0_7=0\n'
                '        T0_8=0; T0_9=0; T0_10=0; T0_11=0; T0_12=0; T0_13=0; T0_14=0; T0_15=0',
            )
            # 원래 iAP2 태그로 버킷을 고르고 익명화·스팸 처리가 끝난 뒤 3계층(Tier 0/1/2)으로 차감한다.
            a=body.index('    if [ "$_sess" -eq 0 ] &&')
            z=body.index('    [ "$_cut"',a)
            alt_block=body[a:body.index('    # One token a line',a)]
            tier_budget=alt_block + r'''    set -- ${LINE%%: *}
    _ftag=$6 _fmsg=${LINE#*: }
    _flead=${_fmsg%% *}
    _is_touch_ev=0; _is_media_unchg=0
    if [ "$_ftag" = "aatouch" ] || [ "$_flead" = "aatouch" ]; then
        case " $_fmsg " in *' kind=ev '*) _is_touch_ev=1 ;; esac
    fi
    if [ "$_ftag" = "DanpungMedia" ]; then
        case "$_fmsg" in 'media v=3 '*)
            case " $_fmsg " in *' changed=0 '*) _is_media_unchg=1 ;; esac ;;
        esac
    fi
    if [ "$_is_touch_ev" -eq 1 ]; then
        if [ "$TOUCH_EV_SEC" -ge 8 ]; then RATE_DROPPED=$((RATE_DROPPED + 1)); continue; fi
        TOUCH_EV_SEC=$((TOUCH_EV_SEC + 1))
    elif [ "$_is_media_unchg" -eq 1 ]; then
        _mmin=${LINE:0:11}
        if [ "$MEDIA_V3_MIN" != "$_mmin" ]; then MEDIA_V3_MIN=$_mmin; MEDIA_V3_CNT=0; fi
        if [ "$MEDIA_V3_CNT" -ge 6 ]; then RATE_DROPPED=$((RATE_DROPPED + 1)); continue; fi
        MEDIA_V3_CNT=$((MEDIA_V3_CNT + 1))
    elif [ "$_sess" -eq 1 ]; then
        SESS_EXEMPT=$((SESS_EXEMPT + 1))
    elif [ "$SOURCE" = dalvikvm ]; then
        :
    elif [ "$SOURCE" = hostapd ] || [ "$SOURCE" = wpa_supplicant ]; then
        case "$LEVEL/$BODY" in
            E/*|F/*|*AP-ENABLED*) ;;
            *)
                if ! ll_cp_link_event "$SOURCE" "$BODY"; then
                    if [ "$WIRELESS_LINES" -ge 10 ]; then RATE_DROPPED=$((RATE_DROPPED + 1)); continue; fi
                    WIRELESS_LINES=$((WIRELESS_LINES + 1))
                fi ;;
        esac
    elif [ "$HIGH" -eq 1 ] || [ "$_media_v3" -eq 1 ]; then
        r3_tier0_take "$_ftag" "$_flead" || continue
    else
        case "$SOURCE" in
            iAP2)
                _m=$BODY
                case "$_m" in $NONBLANK) ;; *) BLANK=$((BLANK + 1)); continue ;; esac
                if [ "$IAP_TOKENS" -le 0 ]; then RATE_DROPPED=$((RATE_DROPPED + 1)); IAP_DROPPED=$((IAP_DROPPED + 1)); continue; fi
                IAP_TOKENS=$((IAP_TOKENS - 1)) ;;
            *)
                if [ "$TOKENS" -le 0 ]; then RATE_DROPPED=$((RATE_DROPPED + 1)); continue; fi
                TOKENS=$((TOKENS - 1)) ;;
        esac
    fi
'''
            body=body[:a]+body[z:]
            a=body.index('    case "$LINE" in',body.index('    # A stock iAP2 hex dump'))
            z=body.index('    LCASE=$LINE',a)
            dumps=body[a:z];body=body[:a]+body[z:]
            replace('    _display_diag=0\n',dumps+'    _display_diag=0\n')
            # 고정된 형상 검사기로 일반 앱 태그의 7개 항목까지 검증한다.
            # 기존 DanpungLane의 전용 시각 및 필드 정규화는 그대로 유지한다.
            replace(r'''        if [ "$#" -ne 6 ] || ! display_uint "$3" 9999999 || ! display_uint "$4" 9999999 ||
                ! display_diag "$6" "$5" "${LINE#*: }"; then
            SHAPE=$((SHAPE + 1)); continue
        fi
        LINE="$STAMP $3 $4 $5 $6: $DISPLAY_DIAG"; _display_diag=1 ;;''',r'''        if [ "$6" != DanpungLane ] && r3_compact_source "$@" && display_diag DanpungLane I "$BODY"; then
            LINE="${LINE%%: *}: $DISPLAY_DIAG"
        elif [ "$#" -ne 6 ] || ! display_uint "$3" 9999999 || ! display_uint "$4" 9999999 ||
                ! display_diag "$6" "$5" "${LINE#*: }"; then
            SHAPE=$((SHAPE + 1)); continue
        else
            LINE="$STAMP $3 $4 $5 $6: $DISPLAY_DIAG"
        fi
        _display_diag=1 ;;''')
            replace('then LINE=${LINE:0:512}; _cut=1;', 'then _cut=1;')
            replace('    SIZE=$((','    LINE=${LINE:0:512}\n'+tier_budget+'    SIZE=$((')
            script.write_text(body,encoding="latin-1")
        res=subprocess.run([self.mksh,str(script),str(seg),*args],env=world.env(False),input=data,capture_output=True,
                           timeout=timeout,cwd=cwd,preexec_fn=_default_signals)
        return Outcome(res.returncode,res.stdout,res.stderr)


def flag_args(seg, args):
    """위치 인자 SKIP_ARG [TOKEN MARKERS]를 Rust 플래그 형식으로 바꾼다."""
    out = ["--seg", str(seg)]
    if args:
        out += ["--skip", args[0] if args[0] else "-"]
    if len(args) >= 3:
        out += ["--epoch", args[1], "--markers", args[2]]
    return out


class RustEngine:
    name = "rust"

    def __init__(self, exe, qemu=None):
        self.exe, self.qemu = str(exe), qemu

    def prefix(self):
        return [self.qemu, self.exe] if self.qemu else [self.exe]

    def argv(self, world, kind, seg, args, flag_form=False):
        if flag_form:
            return [*self.prefix(), "logd", kind, *flag_args(seg, list(args))]
        return [*self.prefix(), "logd", kind, str(seg), *args]

    def run(self, world, kind, seg, args=(), data=b"", timeout=600, flag_form=False, cwd=None):
        res = subprocess.run(self.argv(world, kind, seg, args, flag_form), input=data, env=world.env(True),
                             capture_output=True, timeout=timeout, cwd=cwd, preexec_fn=_default_signals)
        return Outcome(res.returncode, res.stdout, res.stderr)

    def popen(self, world, kind, seg, args=()):
        return subprocess.Popen(self.argv(world, kind, seg, args), env=world.env(True), stdin=subprocess.PIPE,
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, preexec_fn=_default_signals)

    def raw(self, *args, data=b"", env=None, timeout=60):
        res = subprocess.run([*self.prefix(), *args], input=data, env=env or {"PATH": "/usr/bin:/bin", "LC_ALL": "C"},
                             capture_output=True, timeout=timeout)
        return Outcome(res.returncode, res.stdout, res.stderr)


def find_zig():
    base = Path.home() / ".cache/danpung/zig"
    for cand in sorted(base.glob("zig-*/zig")) if base.is_dir() else []:
        if cand.is_file():
            return cand
    found = shutil.which("zig")
    return Path(found) if found else None


_RUST = {}


def rust_engine():
    """호스트 DCore를 찾거나 빌드한다. (engine, 오류 문자열) 중 하나가 None이다."""
    if "state" in _RUST:
        return _RUST["state"]
    override = os.environ.get("DANPUNG_DCORE_HOST_BIN")
    if override:
        state = (RustEngine(override), None) if Path(override).is_file() else (None, f"{override} 없음")
        _RUST["state"] = state
        return state
    toolchain = Path.home() / ".cache/danpung/rust-1.98.1/bin"
    cargo = toolchain / "cargo" if (toolchain / "cargo").is_file() else shutil.which("cargo")
    if not cargo:
        _RUST["state"] = (None, "cargo를 찾지 못했습니다 (~/.cache/danpung/rust-1.98.1/bin)")
        return _RUST["state"]
    repo_tag = hashlib.sha256(str(REPO.resolve()).encode("utf-8")).hexdigest()[:12]
    target = Path.home() / f".cache/danpung/dlogd-parity-target-{repo_tag}"
    helper = Path(tempfile.mkdtemp(prefix="dlogd-parity-cc-"))
    try:
        env = dict(os.environ, CARGO_TARGET_DIR=str(target))
        path = [str(Path(cargo).parent)]
        command = [str(cargo), "build", "--release", "-p", "d-core", "--offline", "--locked"]
        exe = target / "release/DCore"
        lld = Path(cargo).parent.parent / "lib/rustlib/x86_64-unknown-linux-gnu/bin/rust-lld"
        if lld.is_file():
            # 고정 도구 모음의 rust-lld로 정적 i686 musl 실행 파일을 만든다(WSL에는 호스트 cc가 없다).
            env["CARGO_TARGET_I686_UNKNOWN_LINUX_MUSL_LINKER"] = str(lld)
            env["CARGO_TARGET_I686_UNKNOWN_LINUX_MUSL_RUSTFLAGS"] = "-Clinker-flavor=ld.lld"
            command += ["--target", "i686-unknown-linux-musl"]
            exe = target / "i686-unknown-linux-musl/release/DCore"
        elif not shutil.which("cc"):
            zig = find_zig()
            if zig is not None:
                (helper / "cc").write_text('#!/bin/sh\nexec "$DANPUNG_HOST_ZIG" cc -target "$DANPUNG_HOST_TARGET" "$@"\n')
                (helper / "cc").chmod(0o755)
                path.append(str(helper))
                env["DANPUNG_HOST_ZIG"] = str(zig)
                env["DANPUNG_HOST_TARGET"] = os.uname().machine + "-linux-gnu.2.31"
                zig_global = Path.home() / ".cache/danpung/zig/global"
                if zig_global.is_dir():
                    env.setdefault("ZIG_GLOBAL_CACHE_DIR", str(zig_global))
                env["ZIG_LOCAL_CACHE_DIR"] = str(helper / "zig-local")
        env["PATH"] = os.pathsep.join(path + [os.environ.get("PATH", "/usr/bin:/bin")])
        proc = subprocess.run(command, cwd=REPO / "src/d-native", env=env, capture_output=True, text=True,
                              errors="replace", timeout=1800)
        if proc.returncode or not exe.is_file():
            tail = "\n".join((proc.stdout + proc.stderr).splitlines()[-25:])
            _RUST["state"] = (None, f"cargo build 실패 rc={proc.returncode}\n{tail}")
        else:
            _RUST["state"] = (RustEngine(exe), None)
    finally:
        shutil.rmtree(helper, ignore_errors=True)
    return _RUST["state"]


def find_qemu():
    candidates = [os.getenv("DANPUNG_TEST_QEMU"), shutil.which("qemu-arm-static"),
                  Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static",
                  Path.home() / ".cache/danpung/qemu-root/usr/bin/qemu-arm-static"]
    return next((str(p) for p in candidates if p and Path(p).is_file()), None)


# ---------------------------------------------------------------------------------------------------------------
# 산출물 스냅숏과 비교
# ---------------------------------------------------------------------------------------------------------------
STATS_VOLATILE = {
    "filter.stats": re.compile(rb"^(filter_utime|filter_stime)=.*$", re.M),
    "detail.stats": re.compile(rb"^(filter_utime|filter_stime|max_lag_s)=.*$", re.M),
    "live.kv": re.compile(rb"^(up)=.*$", re.M),
}


def normalize(name, data):
    pattern = STATS_VOLATILE.get(name)
    return pattern.sub(rb"\1=*", data) if pattern else data


def snapshot(world, *, canary_hits=None):
    """캐시까지 카나리를 검사한 뒤 기존 필터 산출물의 시계 필드를 정규화한다."""
    out = {}
    base = world.log
    for path in sorted(base.rglob("*")):
        rel = path.relative_to(base).as_posix()
        if path.is_symlink():
            out[rel] = b"->" + os.readlink(path).encode()
        elif path.is_file():
            out[rel] = path.read_bytes()
    if canary_hits is not None:
        canary_hits.extend(leak_scan(out))
    # The private cache is specific to DCore. Its inode-bound identity is checked in the Rust cache tests.
    return {rel: normalize(rel.rsplit("/", 1)[-1], data) for rel, data in out.items()
            if not rel.startswith("detail-export-v1/")}


def stats_of(data):
    rows = {}
    for row in data.decode("latin-1").splitlines():
        key, sep, value = row.partition("=")
        if sep:
            rows[key] = value
    return rows


def describe_diff(left, right, lname="oracle", rname="rust"):
    lines = []
    for name in sorted(set(left) | set(right)):
        a, b = left.get(name), right.get(name)
        if a == b:
            continue
        if a is None or b is None:
            lines.append(f"  {name}: {lname}={'없음' if a is None else len(a)} {rname}={'없음' if b is None else len(b)}")
            continue
        al, bl = a.split(b"\n"), b.split(b"\n")
        for i, (x, y) in enumerate(zip(al, bl)):
            if x != y:
                lines.append(f"  {name}:{i + 1}: {lname}={x[:300]!r}\n{' ' * (len(name) + 4)}{rname}={y[:300]!r}")
                break
        else:
            lines.append(f"  {name}: 줄 수 {lname}={len(al)} {rname}={len(bl)}")
    return "\n".join(lines[:40])


# ---------------------------------------------------------------------------------------------------------------
# logcat threadtime 줄
# ---------------------------------------------------------------------------------------------------------------
def stamp_of(ms, day="12-01"):
    ms %= 86400000
    return f"{day} {ms // 3600000:02d}:{ms // 60000 % 60:02d}:{ms // 1000 % 60:02d}.{ms % 1000:03d}"


def tt(tag, msg, level="I", stamp="12-01 09:00:00.000", pid=101, tid=202, pad=True):
    """logcat -v threadtime 한 줄(개행 없음, latin-1 문자열)."""
    if pad:
        return f"{stamp} {pid:>5} {tid:>5} {level} {tag:<8}: {msg}"
    return f"{stamp} {pid} {tid} {level} {tag}: {msg}"


def encode(lines, final_newline=True):
    text = "\n".join(lines) + ("\n" if final_newline and lines else "")
    return text.encode("latin-1")


def ms_of(hms):
    h, m, s = hms.split(":")
    sec, _, frac = s.partition(".")
    return ((int(h) * 60 + int(m)) * 60 + int(sec)) * 1000 + int(frac or 0)


# ---------------------------------------------------------------------------------------------------------------
# 기본 필터 표적 벡터
# ---------------------------------------------------------------------------------------------------------------
class P(str):
    """저장된 OUT이 이 접두로 시작하면 된다(정확한 값이 상태에 따라 달라지는 줄)."""


def S(d, e, a=0, b=0, c=0):
    return f"systemevent v=1 domain={d} event={e} a={a} b={b} c={c}"


def V(tag, msg, out=None, level="I", **kw):
    """표적 한 줄. out: None 거부, str 정확한 OUT, P 접두, tuple 같은 시각의 저장 줄 전체(동반 줄 포함)."""
    item = {"tag": tag, "msg": msg, "out": out, "level": level}
    item.update(kw)
    return item


def parse_tables():
    """logfilter.sh의 key:min:max 표를 실행 시 읽는다($_HV 전개)."""
    text = oracle_bytes("logfilter.sh").decode("latin-1")
    hv = re.search(r"^_HV='([^']*)'$", text, re.M).group(1)
    tables = {}
    for m in re.finditer(r"^([A-Z][A-Z0-9_]*)=(['\"])(.*?)\2$", text, re.M):
        body = m.group(3).replace("$_HV", hv)
        if re.fullmatch(r"[a-z][a-z0-9_]*:-?\d+:-?\d+( [a-z][a-z0-9_]*:-?\d+:-?\d+)*", body):
            tables[m.group(1)] = [(k, int(lo), int(hi)) for k, lo, hi in (f.split(":") for f in body.split())]
    tables["ROUTESUB"] = [("v", 1, 1), ("gen", 0, 99999999), ("op", 1, 5), ("ok", -1, 1)]
    tables["MEDIA_DIR"] = tables["MEDIA"] + [("dir", 0, 2), ("phone_titles", 0, 999999)]
    return tables


TABLES = parse_tables()
# 표에는 있으나 fixed_line이 쓰지 않는 표(btdev는 v=2 동반 줄로만 나온다).
UNROUTED_TABLES = {"BTDEV"}
NAVHEAD = "t=1700000000000 up=12345 "


def _own(marker, src="aa"):
    return lambda body: (f"{NAVHEAD}src={src} {marker} {body}", f"src={src} {marker} {body}")


def _plain(marker):
    return lambda body: (f"{marker} {body}", f"{marker} {body}")


def _lib(marker):
    return lambda body: (f"{marker} {body}", f"src=aa {marker} {body}")


# (표, 태그, 서식, 고정 값)
ROUTES = [(t, "DanpungPPSwitch", _plain(t.lower()), {}) for t in (
    "CONNMASK", "CONNSTATUS", "CONNSELECT", "CONNCANCEL", "CONNTABLE", "SWITCHOTHER", "SPPIN", "SPPSTATE",
    "SPPCHECK", "PPDEV", "CONNFRONT", "CONNHOLD", "CONNEND", "CONNATTACH", "AAVER", "CONNBT")]
ROUTES += [(t, "DanpungPPOwner", _plain(m), {}) for t, m in (
    ("CPSTOP", "cpstop"), ("CALLSUB", "callsub"), ("CALLKEY", "callkey"), ("CALLSTOCK", "callstock"),
    ("NOWSUB", "nowsub"), ("AACLIM", "aaclim"), ("ROUTESUB", "routesub"), ("CPTHEME", "cptheme"),
    ("CPTHEME2", "cptheme"), ("CPSESS", "cpsess"), ("CPSESS2", "cpsess"), ("CPSESSX", "cpsessx"),
    ("CPLAYOUT", "cplayout"), ("CPLAYOUT2", "cplayout"), ("CPREQ", "cpreq"), ("CPFRAME", "cpframe"))]
ROUTES += [("MEDIA", "DanpungMedia", _plain("media"), {}), ("MEDIA_DIR", "DanpungMedia", _plain("media"), {}),
           ("PATDIAG", "DanpungPattern", _plain("patdiag"), {}), ("SCENDIAG", "DanpungPattern", _plain("scendiag"), {}),
           ("THEMEGATE", "DanpungCpLanes", _plain("themegate"), {}),
           ("THEMEGATE2", "DanpungCpLanes", _plain("themegate"), {})]
ROUTES += [(t, "DanpungLane", _own(m), {}) for t, m in (
    ("NAVLANE", "navlane"), ("ARWIN", "arwin"), ("REFRESH", "refresh"), ("NAVPROTO", "navproto"),
    ("AASIDE", "aaside"), ("AACTL", "aactl"), ("AAAUDIO", "aaaudio"), ("NAVHOLD", "navhold"),
    ("NAVINIT", "navinit"), ("NAVSTART", "navstart"), ("NAVSESSION", "navsession"))]
ROUTES += [("ARWIN", "DanpungCpLanes", _own("arwin", "cp"), {}), ("CPLABEL", "DanpungCpLanes", _own("cplabel", "cp"), {}),
           ("REFRESH", "DanpungCpLanes", _own("refresh", "cp"), {})]
ROUTES += [(t, "DanpungLane", _lib(m), {}) for t, m in (
    ("AAVERSION", "aaversion"), ("AARAW", "aaraw"), ("AAKIND", "aakind"), ("AASDP", "aasdp"))]
ROUTES += [("TBTOUT", "DanpungLane", _own("tbtout"), {"path": 1}), ("TBTOUT", "DanpungCpLanes", _own("tbtout", "cp"), {"path": 2})]
ROUTES += [("TBTOUT", "DanpungLane", _own("tbtout", "stocknavi"), {"path": p}) for p in (3, 4, 5)]
ROUTES += [("HUDTRAP", "DanpungLane", _own("hudtrap"), {"path": 1}), ("HUDTRAP", "DanpungCpLanes", _own("hudtrap", "cp"), {"path": 2})]
ROUTES += [("HUDTRAP", "DanpungLane", _own("hudtrap", "stocknavi"), {"path": p}) for p in (3, 4, 5, 6)]
ROUTES += [("HUDTURN", "DanpungLane", _own("hudturn"), {"path": 1}), ("HUDTURN", "DanpungCpLanes", _own("hudturn", "cp"), {"path": 2}),
           ("HUDTURN", "DanpungLane", _own("hudturn", "stocknavi"), {"path": 3}),
           ("HUDTURN", "DanpungLane", _own("hudturn", "stocknavi"), {"path": 8}),
           ("HUDPE", "DanpungLane", _own("hudpe", "stocknavi"), {"path": 3, "id": 3}),
           ("HUDPE", "DanpungLane", _own("hudpe", "stocknavi"), {"path": 8, "id": 12}),
           ("HUDSUB2C", "DanpungLane", _own("hudsub2c"), {"path": 1}),
           ("HUDSUB2C", "DanpungCpLanes", _own("hudsub2c", "cp"), {"path": 2}),
           ("HUDSUB2C", "DanpungLane", _own("hudsub2c", "stocknavi"), {"path": 4}),
           ("HUDREMAIN", "DanpungLane", _own("hudremain", "stocknavi"), {}),
           ("HUDINT", "DanpungLane", _own("hudint", "stocknavi"), {"type": 6116}),
           ("HUDINT", "DanpungLane", _own("hudint", "stocknavi"), {"type": 6124}),
           ("HUDJV", "DanpungCpLanes", _own("hudjv", "cp"), {"ev": 1}),
           ("HUDJV", "DanpungCpLanes", _own("hudjv", "cp"), {"ev": 6}),
           ("HUDJV", "DanpungLane", _own("hudjv", "stocknavi"), {"ev": 7}),
           ("HUDJV", "DanpungLane", _own("hudjv", "stocknavi"), {"ev": 8}),
           ("TRAPBAR", "DanpungLane", _own("trapbar", "stocknavi"), {"ev": 1, "path": 0}),
           ("TRAPBAR", "DanpungLane", _own("trapbar", "stocknavi"), {"ev": 13, "path": 2}),
           ("TRAPBAR", "DanpungLane", _own("trapbar"), {"ev": 10, "path": 1}),
           ("TRAPBAR", "DanpungLane", _own("trapbar"), {"ev": 17, "path": 1}),
           ("TRAPBAR", "DanpungCpLanes", _own("trapbar", "cp"), {"ev": 14, "path": 2}),
           ("TRAPHELD", "DanpungLane", _own("trapbar", "stocknavi"), {"path": 1}),
           ("TRAPZONE", "DanpungLane", _own("trapbar", "stocknavi"), {"path": 2})]


def table_body(fields, choose, fixed):
    return " ".join(f"{k}={fixed[k] if k in fixed else choose(k, lo, hi)}" for k, lo, hi in fields)


def table_values(rng=None):
    """표 값 선택 함수: 하한, 상한, 중간(음수 범위에서는 -1 포함) 또는 난수."""
    def lo_(k, lo, hi):
        return lo

    def hi_(k, lo, hi):
        return hi

    def mid_(k, lo, hi):
        return -1 if lo <= -1 <= hi and k not in ("v",) and (lo + hi) % 3 == 0 else (lo + hi) // 2

    def rnd_(k, lo, hi):
        pick = rng.random()
        return lo if pick < 0.2 else hi if pick < 0.4 else rng.randint(lo, hi)
    return {"lo": lo_, "hi": hi_, "mid": mid_, "rnd": rnd_}


TABLE_MUTATIONS = ("below", "above", "lead0", "neg0", "ten", "eleven", "empty", "plus", "double", "tab",
                   "trail", "missing", "extra", "rename", "order")


def mutate_body(fields, fixed, kind, index):
    """field index에 경계 변형을 넣은 본문. 원본이 거부해야 하는 형태만 만든다."""
    values = {k: fixed.get(k, (lo + hi) // 2) for k, lo, hi in fields}
    k, lo, hi = fields[index % len(fields)]
    if k in fixed and kind in ("below", "above"):
        kind = "lead0"
    base = values[k]
    sub = {"below": str(lo - 1), "above": str(hi + 1), "lead0": "0" + str(abs(base)) if base else "00",
           "neg0": "-0", "ten": "2147483648", "eleven": "12345678901", "empty": "", "plus": "+" + str(abs(base))}
    words = [f"{f}={values[f]}" for f, _, _ in fields]
    if kind in sub:
        words[index % len(fields)] = f"{k}={sub[kind]}"
        return " ".join(words)
    if kind == "double":
        return "  ".join(words)
    if kind == "tab":
        return "\t".join(words)
    if kind == "trail":
        return " ".join(words) + "  "
    if kind == "missing":
        return " ".join(words[:-1])
    if kind == "extra":
        return " ".join(words + ["x=1"])
    if kind == "rename":
        words[index % len(fields)] = f"{k}x={values[k]}"
        return " ".join(words)
    words[0], words[-1] = words[-1], words[0]
    return " ".join(words)


def table_vectors():
    vecs = []
    pick = table_values()
    for n, (table, tag, fmt, fixed) in enumerate(ROUTES):
        fields = TABLES[table]
        for mode in ("lo", "hi", "mid"):
            body = table_body(fields, pick[mode], fixed)
            msg, out = fmt(body)
            vecs.append(V(tag, msg, out, route=table))
        for j, kind in enumerate(TABLE_MUTATIONS):
            # 모든 변형은 거부되어야 한다(공백 둘 'trail'은 patdiag의 한 칸 허용으로도 남는다).
            msg, _ = fmt(mutate_body(fields, fixed, kind, n + j))
            vecs.append(V(tag, msg, None, route=table, mutation=kind))
        if table in ("PATDIAG", "SCENDIAG"):
            msg, out = fmt(table_body(fields, pick["lo"], fixed))
            vecs.append(V(tag, msg + " ", out, route=table, mutation="one-trailing-space"))
    return vecs


SWITCHDIAG = "v=1 seq=1 event=8 gen=0 target=2 phase=6 status=-1 attempt=20 confirmed=1 queued=0 result=15"
NAVDIAG = ("v=1 seq=1 kind=32774 bytes=100 scan=1 parse=0 level=-1 fields=3 steps=2 lanes=1,2 dirs=5 shapes=0 "
           "recfields=0 unknown=0 overflow=0 tagcap=0 tags=0.1.0.1,3.65536.5.8192 psteps=0 planes=- pdirs=0 prec=0 "
           "selected=-1 frame=0 gate=2 output=3")
CPDIAG_STAGES = {
    1: "event=1 value=-1 ids=3 limit=64 slots=1 result=0", 2: "boundary=1 code=122 object=3 ready=15",
    3: "at=1 reason=8", 4: "items=1 matches=0 lanes=-1", 5: "index=15 status=-1 angles=65535 highlights=-1",
    6: "lanes=16 directions=48 recommended=0 gate=-1",
    7: "msgs=1 items=0 fresh=31 failed=0 state=-1 visible=1 index=-1 total=65535 shown=0",
    8: "msgs=2 item1=-1 linked=0 failed=3 first=5", 9: "idx=0 of=1 kind=-1 id=65535",
    10: "recv=65536 bound=-1 cur=0 stored=8 lanes=0 act=10 why=15 unk=0 uid=-1 ulen=65535 wid=7",
    11: "index=0 st=-1 pos=0 na=3 a0=-32768 a1=32767 a2=0 nh=0 h0=0 h1=0 h2=0 ok=1",
    12: "msg=4 n=256 ids=2147483647 tint=0 tstr=0 tbyt=0 toth=0 hi=0 hid=-1 rep=1 chg=65535",
    13: "msg=1 id=-1 type=255 cnt=0 len=0 v0=-99999999 vok=0",
    14: "comp=-1 index=0 count=1 state=255 rem=99999999 m=-1 derived=1",
    15: "comp=4 index=-1 kind=5 in=0 out=65535 why=4",
}
HEX86 = "0123456789abcdef" * 5 + "012345"
HEX162 = "fedcba9876543210" * 10 + "ab"


def diag_vectors():
    out = [V("DanpungPPSwitch", "switchdiag " + SWITCHDIAG, "switchdiag " + SWITCHDIAG),
           V("DanpungPPSwitch", "switchdiag " + SWITCHDIAG.replace("status=-1", "status=-2")),
           V("DanpungPPSwitch", "switchdiag " + SWITCHDIAG.replace("seq=1", "seq=0")),
           V("DanpungPPSwitch", "switchdiag " + SWITCHDIAG.replace("gen=0", "gen=000")),
           V("DanpungLane", NAVHEAD + "src=aa navdiag " + NAVDIAG, "src=aa navdiag " + NAVDIAG),
           V("DanpungLane", NAVHEAD + "src=aa navdiag " + NAVDIAG.replace("planes=-", "planes=17")),
           V("DanpungLane", NAVHEAD + "src=aa navdiag " + NAVDIAG.replace("lanes=1,2", "lanes=1,,2")),
           V("DanpungLane", NAVHEAD + "src=aa navdiag " + NAVDIAG.replace("tags=0.1.0.1,", "tags=4.1.0.1,")),
           V("DanpungLane", NAVHEAD + "src=aa navlegacy v=1 seq=3 suppressed=1", "src=aa navlegacy v=1 seq=3 suppressed=1"),
           V("DanpungLane", NAVHEAD + "src=aa navlegacy v=2 seq=4 status=2 reason=9 lanes=8 dirs=24 preferred=1 recommended=2 "
             "ambiguous=0 selected=1 output=3", "src=aa navlegacy v=2 seq=4 status=2 reason=9 lanes=8 dirs=24 preferred=1 "
             "recommended=2 ambiguous=0 selected=1 output=3"),
           V("DanpungLane", NAVHEAD + "src=aa navlegacy v=2 seq=4 status=3 reason=9 lanes=8 dirs=24 preferred=1 recommended=2 "
             "ambiguous=0 selected=1 output=3"),
           V("DanpungLane", NAVHEAD + "src=aa navmain v=1 seq=5 kind=65535 type=65536 primary=-1 event=255 side=0 scope=1 "
             "decision=3 meters=450", "src=aa navmain v=1 seq=5 kind=65535 type=65536 primary=-1 event=255 side=0 scope=1 "
             "decision=3 meters=450"),
           V("DanpungLane", NAVHEAD + "src=aa navmain v=1 seq=5 kind=65535 type=65536 primary=-2 event=255 side=0 scope=1 "
             "decision=3 meters=450"),
           V("DanpungLane", "navdiag without source")]
    for stage, body in CPDIAG_STAGES.items():
        text = f"cpdiag v=1 seq={stage} stage={stage} {body}"
        out.append(V("DanpungCpLanes", text, text))
    out += [V("DanpungCpLanes", "cpdiag v=1 seq=1 stage=16 a=1"),
            V("DanpungCpLanes", "cpdiag v=1 seq=1 stage=12 " + CPDIAG_STAGES[12].replace("msg=4", "msg=3")),
            V("DanpungCpLanes", "cpdiag v=1 seq=1 stage=2 " + CPDIAG_STAGES[2].replace("code=122", "code=121")),
            V("DanpungCpLanes", "cpdiag v=1 seq=0 stage=3 " + CPDIAG_STAGES[3]),
            V("DanpungLane", "themegate v=1 seq=1 up=0 ok=1 why=0 n=1 up0=0 why0=0")]
    return out


def own_vectors():
    kv = (f"t=1700000000000 up=12345 src=aa session lanes=2 seq=7 caller=com.x.Y build=danpung-0.9.7-r1a road=3 "
          f"sig=- from=0123abcd to=89abcdef b0=7f st=1,2,ff ar=1.2.3,4.5.6 other=12:ab,3:4 remain=off "
          f"key=sys.danpung.aa pub=- ep=3/4 lane_m=-1epoch=5 hex={HEX86} unknownkey=zzz freeword lanes-v12")
    kv_out = (f"t=1700000000000 up=12345 src=aa session lanes=2 seq=7 caller=<symbol-redacted> build=danpung-0.9.7-r1a "
              f"road=3 sig=- from=0123abcd to=89abcdef b0=7f st=1,2,ff ar=1.2.3,4.5.6 other=12:ab,3:4 remain=off "
              f"key=sys.danpung.aa pub=- ep=3/4 lane_m=-1 epoch=5 hex={HEX86} lanes-v12")
    masked = "t=123 up=0123 pid=123456789 seq=12345678901234567 m=abc road=Teheranro src=evil remain=1,2,3,4 turn"
    masked_out = ("t=<value-redacted> up=<value-redacted> pid=######### seq=<VIN> m=<value-redacted> road=<value-redacted> "
                  "src=<value-redacted> remain=1,2,3,4 turn")
    return [
        V("DanpungCpLanes", "RouteGuidanceComponent adds 7 MaxLaneGuidanceDescriptionLength=64, 8 MaxLaneGuidanceStorageCapacity=1",
          "cp_capability built=1 enabled=1 ids=3 limit=64 slots=1"),
        V("DanpungCpLanes", "RouteGuidanceComponent without lane guidance (persist.danpung.cp.lanes=0, compatibility identification)",
          "cp_capability built=1 enabled=0 ids=0 limit=0 slots=0"),
        V("DanpungLane", kv, kv_out), V("DanpungLane", masked, masked_out),
        V("DanpungLane", "dist m=300 seq=1", "dist m=300 seq=1"),
        V("DanpungLane", "turn pub=1;123;1;2;456;7;8;9;10;11;1;99 P=1;0123;1;2;3;4;5;6;7;8;1;2",
          "turn pub=1;123;1;2;456;7;8;9;10;11;1;99 P=<value-redacted>"),
        V("DanpungLane", f"replay hex={HEX162} after=xyz ep=1/02", f"replay hex={HEX162} after=<value-redacted> ep=<value-redacted>"),
        V("DanpungLane", "lane worker IllegalStateException boom", "Danpung diagnostic failure <details-redacted>"),
        V("DanpungLane", "feature disabled for this process: x", "Danpung diagnostic failure <details-redacted>"),
        V("DanpungLane", "hello world nothing whitelisted"),
        V("DanpungLane", "pid=1 tbtout appears in text"),
        V("DanpungCpLanes", "build=danpung-1.2.3-r4ab act=pass why=A->B b=? tick=7 M=keep",
          "build=<value-redacted> act=pass why=A->B b=<value-redacted> tick=7 M=keep"),
        V("DanpungLane", "anchor ad=-5 ah=- d=12.3.4 k=1", "anchor ad=-5 ah=- d=<value-redacted> k=1"),
    ]


AF = "AudioFocusManager : "
GRS = "GalReceiverService : "
GCS = "GalConnectionSession : "
WE = "WirelessExplorer : [AA >> PP] Wireless ==> "


def aa_vectors():
    v = []
    add = lambda msg, out, **kw: v.append(V("AAProjection", msg, out, **kw))
    add(AF + "==> onAudioFocusRequest (MD->HU), request = GAIN(1)", S(1, 3, 1))
    add(AF + "==> onAudioFocusRequest (MD->HU), request = RELEASE(3)", None)
    add(AF + "==> setPhoneFocusState (HU->MD), focusState = LOSS(3), unsolicited = true", S(1, 4, 3, 0, 2))
    add(AF + "==> setPhoneFocusState (HU->MD), focusState = GAIN_MEDIA_ONLY(6), unsolicited = false", S(1, 4, 6, 0, 1))
    add(AF + "==> setPhoneFocusState (HU->MD), focusState = 2", S(1, 4, 2, 0, 0))
    add(AF + "requestAudioFocus result = -1", S(1, 5, -1))
    add(AF + "abandonAudioFocus, mGuidanceFocusChangeListener, result = 1", S(1, 8, 1, 1))
    add(AF + "abandonAudioFocus, mVoiceFocusChangeListener, result = 0", S(1, 8, 2, 0))
    add(AF + "==> startAudio, AA_VR_AV(63)", S(1, 9, 63))
    add(AF + "==> endAudio, AANAVI(18)", S(1, 10, 18))
    add(AF + "==> startAudio, GSA(18)", None)
    add(AF + "canPhonePlay = true", S(1, 11, 1))
    add(AF + "isPhonePlayingGuidance = false", S(1, 12, 0))
    add(AF + "isPhonePlayingMusic = true", S(1, 13, 1))
    add(AF + "isCarPlayingHighPrioritySound = true, callState = 2", S(1, 14, 1))
    add(AF + "==> requestAudioFocusGainTransient now", S(1, 15, 0))
    add(AF + "requestAudioFocusGainTransient but isCarPlayingHighPrioritySound state, DO NOTHING!", S(1, 15, 1))
    add(AF + "tryGetAudioFocus: already AA GAIN AudioFocus, not run tryGetAudioFocus()", S(1, 16, 1))
    add(AF + "tryGetAudioFocus Request by getPhoneMusicPlayCalling!", S(1, 16, 2))
    add(AF + "tryGetAudioFocus: 3", S(1, 16, 3, 3))
    add(AF + "handleAudioFocusGain: FAILED  getFocusedPackageName() com.mnsoft.navi", S(1, 17, 3))
    add(AF + "com.daudio.app.dipo has an audio focus.", S(1, 18, 2))
    add(AF + "==> onAudioFocusChange AUDIOFOCUS_LOSS_TRANSIENT, mPhoneFocusState = GAIN(1)", S(1, 19, 1))
    add(AF + "sendMusicStartEvent", S(1, 20))
    add(AF + "MSG_CHK_PLAY !mUtils.isMediaStreamStart() = true, isPhonePlayingMusic() = false, "
        "mUtils.isLastMediaStatePlaying() = true", S(1, 21, 1, 0, 1))
    add(AF + "MSG_TRY_GET_AUDIOFOCUS: 2", S(1, 22))
    add(AF + "==> onAudioFocusChange media, focus = -1", S(1, 1, 1, -1))
    add(AF + "==> onAudioFocusChange voice, focus = 2", S(1, 1, 2, 2))
    add(AF + "==> onAudioFocusChange guidance, focus = 4", S(1, 1, 3, 4))
    add(AF + "==> onAudioFocusChange guidance, focus = 5", None)
    add(AF + "==> onAudioFocusChange media, GPM_DISCONNECTED", S(1, 2, 1))
    add(AF + "==> onAudioFocusChange voice, GPM_DISCONNECTED", S(1, 2, 2))
    add(AF + "==> onAudioFocusChange guidance, GPM_DISCONNECTED", S(1, 2, 3))
    add(AF + "==> onAudioFocusRequest (MD->HU), request = 2", S(1, 3, 2))
    add(AF + "requestAudioFocus result = 1", S(1, 5, 1))
    add(AF + "tryGetAudioFocus: try count reaches the MAX. make AUDIOFOCUS to LOSS_TRANSIENT", S(1, 6))
    add(AF + "==> setPhoneFocusState (HU->MD), GPM_DISCONNECTED", S(1, 7))
    add(AF + "abandonAudioFocus", S(1, 8))
    add(GCS + "guidanceStreamCallback = true", S(8, 1, 1))
    add(GCS + "mediaStreamCallback = false", S(8, 2, 0))
    add(GCS + "playbackStartCallback: 300", S(8, 3, 255))
    add(GCS + "playbackStopCallback: -5", S(8, 4, -1))
    add(GCS + "playbackStopCallback: 007", None)
    add(GCS + "AA First Music Play!", S(8, 5))
    add(GCS + "==> onVoiceSessionNotification, VOICE_SESSION_START", S(8, 6, 1))
    add(GCS + "==> onVoiceSessionNotification, VOICE_SESSION_END", S(8, 6, 0))
    add(GCS + "Wireless connectivity is poor", S(8, 7, 0))
    add(GCS + "Wireless connectivity is poor", None, dt=2000)
    add(GRS + "onStartMusicCommand view = 3", S(9, 1))
    add(GRS + "Current mode is not GPM mode, but the media status is playing, so send media pause to MD!", S(9, 2))
    add(GRS + " sendBroadcast OEM_SOUND_ON", S(9, 3, 1))
    add(GRS + "sendBroadcast OEM_SOUND_OFF", S(9, 3, 0))
    add(GRS + "USB dbus reset success", S(3, 1))
    add(GRS + "USB dbus reset file not found. Exception: FileNotFoundException /dev/x", S(3, 2, 1))
    add(GRS + "USB dbus reset failed. Exception: IOException x", S(3, 2, 2))
    add(GRS + "USB dbus reset failed. Exception: SecurityException x", S(3, 2, 3))
    add(GRS + "resetVBUS USB vbus reset success", S(3, 3))
    add(GRS + "USB vbus reset failed. e = x", S(3, 4))
    add(GRS + "connectWiredSession ==> START USB SESSION", S(3, 5))
    add(GRS + "==> USB Session Disconnected, but SPP Connected! so Wireless connect available!", S(3, 6, 1))
    add(GRS + "==> USB Session Disconnected, but USB Cable is not UNPLUG!", S(3, 6, 2))
    add(GRS + "==> Wireless Session Disconnected, but Same Device is USB connected!", S(3, 6, 3))
    for i, word in enumerate(("Connecting", "Start Info", "Add Info", "Update Info", "Connected Info",
                              "Connect Status re-update", "NOT Support Info", "RFCOMM Disconnect Info"), 1):
        add(WE + f"{word}, name: Galaxy Phone", S(3, 7, 2, i))
    add(GRS + "[AA >> PP] Wireless ==> Disconnected Send, name: Galaxy", S(3, 7, 2, 9))
    add(GRS + "[AA >> PP] USB ==> Connecting Send, name: Galaxy", S(3, 7, 1, 1))
    add(GRS + "[AA >> PP] USB ==> Connected Send, name: Galaxy", S(3, 7, 1, 5))
    add(GRS + "[AA >> PP] USB ==> Disconnected Send, name: Galaxy", S(3, 7, 1, 9))
    for msg, out in (("[PP >> AA] received USB AA connectPP", S(12, 1, 1)),
                     ("[PP >> AA] received wireless AA connectPP", S(12, 1, 2)),
                     ("[PP >> AA] USB connectPP received, but Already Other Session StartWaiting!", S(12, 2, 1, 1)),
                     ("[PP >> AA] Wireless connectPP received, but Already Other Session StartWaiting!", S(12, 2, 2, 1)),
                     ("[PP >> AA] connectPP, But Cleaning up the AA wireless connection session, wait 5s...", S(12, 2, 1, 2)),
                     ("[PP >> AA] connectPP, But Cleaning up the previous AA wireless connection session, wait 5s...", S(12, 2, 2, 2)),
                     ("[PP >> AA] USB connectPP received, but serialNum is null or Empty!", S(12, 2, 1, 3)),
                     ("[PP >> AA] Wireelss connectPP received, but address is null or Empty!", S(12, 2, 2, 3)),
                     ("Not AA Re-connect!, Please unplug and replug USB!", S(12, 2, 1, 4)),
                     ("[PP >> AA] ==> disconnenctPP, connectType: 2", S(12, 3, 2)),
                     ("==> isStartConnection, mode: -1", S(12, 4, -1)),
                     ("current AA start available", S(12, 5, 1)),
                     ("Already AA Connected, not start connect!", S(12, 5, 2)),
                     ("Already AA connecting, not start connect!", S(12, 5, 3)),
                     ("Current AA Wireless Connected, but AA Wired Connection ready Swithcing Projection!!", S(12, 5, 4)),
                     ("==> onDisconnected retry=true errno=-4 session=Wireless", S(12, 6, 1, -4, 2)),
                     ("==> onDisconnected retry=false errno=2147483647 session=USB", S(12, 6, 0, 2147483647, 1)),
                     ("==> onDisconnected retry=false errno=-2147483648 session=USB", None),
                     ("MSG_REQ_BYEBYE", S(13, 6)),
                     ("Received ACTION_WIRELESS_SPP_CONNECT_TIMEOUT, address = 11:22", S(14, 11)),
                     ("MSG_SPP_CONNECT_TIMEOUT ==> address: x, count: 3", S(14, 12, 3)),
                     ("==> pingTimeOut, session=USB", S(13, 4, 1)),
                     ("==> pingTimeOut, session=Wireless", S(13, 4, 2)),
                     ("Request Device Address(AB:CD) is not Ready Device!", S(13, 10))):
        add(GRS + msg, out)
    add(GCS + "USB << setGpmStatus: 3", S(12, 7, 1, 3))
    add(GCS + "Wireless << setGpmStatus: 6", S(12, 7, 2, 6))
    add(GCS + "Wireless << setGpmStatus: 7", None)
    add("a : btcmSetupConnectivityConnectionStatus connectionStatus = true, reason = 0", S(14, 1, 1, 0, 1) + " ms=2000")
    add("a : btcmSetupConnectivityConnectionStatus connectionStatus = false, reason = 5", S(14, 1, 0, 5))
    add("a : btcmSetupConnectivityConnectionStatus connectionStatus = true, reason = 0", S(14, 1, 1, 0, 1) + " ms=-1")
    add("GalConnectionManager : <<< setGpmStartMode: 2", S(12, 8, 2))
    add("GalConnectionManager : current Already AA Starting mode: 1, request startMode: -1", S(12, 9, 1, -1))
    add("GalReceiver : pingTimeOutCallback", S(13, 1))
    add("GalReceiver : AA ping timed out!! [3000]ms has been passed.", S(13, 2, 3000))
    add("GalConnectionSession : USB << AA Ping TimeOut!!", S(13, 3, 1))
    add("GalConnectionSession : Wireless << AA Ping TimeOut!!", S(13, 3, 2))
    add("WifiTransport : onDisconnectedCallback call onDisconnected", S(13, 5))
    add("GalReceiver : ByeByeResponse from phone", S(13, 7))
    add("GalReceiver : ByeByeRequest from phone, reason:3", S(13, 8, 3))
    add("WirelessExplorer : isEnableWirelessConnect(), isReadyWirelessConnect ==> Not Ready!", S(13, 9))
    for msg, out in (("a : isReadyForPairing = true", S(14, 2, 1)),
                     ("a : isReadyForPairing = false :: Emergency or Valet mode", S(14, 2, 0, 1)),
                     ("a : isReadyForPairing = false :: MicomPower", S(14, 2, 0, 2)),
                     ("a : isReadyForPairing = false :: BTCM", S(14, 2, 0, 3)),
                     ("a : isReadyForPairing = false :: Call", S(14, 2, 0, 4)),
                     ("a : btcmPhoneProjectionConnectionCompleted", S(14, 3)),
                     ("a : onBTCMDeviceConnectionEventChanged: EVENT_BTCM_CONNECTED", S(14, 4, 1)),
                     ("a : onBTCMDeviceConnectionEventChanged: EVENT_BTCM_DISCONNECTED", S(14, 4, 0)),
                     ("a : ACTION_BTCM_HFP_STATE_CHANGED :: DISCONNECTED", S(14, 5, 0)),
                     ("a : ACTION_BTCM_HFP_STATE_CHANGED :: CONNECTING", S(14, 5, 1)),
                     ("a : ACTION_BTCM_HFP_STATE_CHANGED :: CONNECTED", S(14, 5, 2)),
                     ("a : onBTCMSppStatusChanged, device: Galaxy status: x status: 4", S(14, 6, 4)),
                     ("BluetoothEndpoint : ==> onPairingRequest", S(14, 7)),
                     ("a : pairingRequest", S(14, 8)),
                     ("a : ACTION_BTCM_CONNECTIVITY_POSSIBLE", S(14, 9)),
                     ("a : A second has been passed from paringRequest. Send Request Delayed Pairing", S(14, 10)),
                     ("WirelessExplorer : ==> startRfcommNego, Wireless Session init try", S(14, 13)),
                     ("a : ==> Spp Connection TimeOut occur, but success re-connect!, clear SPP TimeOut!", S(14, 14)),
                     ("GalReceiverService : connectWirelessSession ==> START WIRELESS SESSION", S(12, 10, 2)),
                     ("GalConnectionSession : USB ==> initSession", S(12, 11, 1)),
                     ("GalConnectionSession : Wireless ==> initSession", S(12, 11, 2)),
                     ("GalReceiverService : ==> initConnectSession", S(12, 12)),
                     ("GalConnectionSession : USB ==> init", S(12, 13, 1)),
                     ("GalConnectionSession : Wireless ==> init", S(12, 13, 2)),
                     ("GalReceiverService : WirelessSession isn't initialized", S(12, 14)),
                     ("GalReceiverService : ==> rfcommDisconnect, Start Wireless Session and Attached, but rfcommDisconnect", S(12, 15)),
                     ("GalReceiverService : canStartConnection = false", S(12, 16, 0)),
                     ("WifiTransport : MSG_WIFI_TRANSPORT_INIT", S(12, 17)),
                     ("WifiTransport : MSG_WIFI_TRANSPORT_INIT retu = -3", S(12, 17, 1, -3)),
                     ('GalReceiverService : received "com.hkmc.intent.action.GPM_CUSTOM_SHORTCUT", but already AA screen is foreground.', S(12, 18)),
                     ("Bad.Class : MSG_WIFI_TRANSPORT_INIT", None)):
        add(msg, out)
    # setGpmStatus 6 다음 2초 뒤의 BT 연결은 ms=2000을 붙인다(그 사이 줄은 거부되는 7).
    return v


def display_vectors():
    t, l = "DanpungTheme", "DanpungLane"
    app = "### danpung-appearance target=2 mode=1 setting=0 serial=134217727 status=-2147483648"
    return [
        V(t, "cpuisync v=1 seq=1 cmd=19 ui=0 map=99", "cpuisync v=1 seq=1 cmd=19 ui=0 map=99"),
        V(t, "cpuisync v=1 seq=2147483647 cmd=19 ui=-1 map=-1", "cpuisync v=1 seq=2147483647 cmd=19 ui=-1 map=-1"),
        V(t, "cpuisync v=1 seq=0 cmd=19 ui=0 map=0"), V(t, "cpuisync v=1 seq=2147483648 cmd=19 ui=0 map=0"),
        V(t, "cpuisync v=1 seq=01 cmd=19 ui=0 map=0"), V(t, "cpuisync v=1 seq=1 cmd=19 ui=10 map=0"),
        V(t, "cpuisync v=1 seq=1 cmd=19 ui=0 map=0", level="W"), V(t, "cpuisync v=1 seq=1 cmd=19 ui=0 map=0 x=1"),
        V(l, "aacompact v=1 seq=5 vid=1920x720 reg=1800x1080 surf=1200x720 dpi=240",
          "aacompact v=1 seq=5 vid=1920x720 reg=1800x1080 surf=1200x720 dpi=240"),
        V(l, "2026-12-01 09:00:00.000 t=1700000000000 up=123 src=aa aacompact v=1 seq=6 vid=800x465 reg=800x465 "
             "surf=800x465 dpi=160", "aacompact v=1 seq=6 vid=800x465 reg=800x465 surf=800x465 dpi=160"),
        V(l, "aacompact v=1 seq=7 vid=65536x1 reg=1x1 surf=1x1 dpi=1"), V(l, "aacompact v=1 seq=7 vid=1x1 reg=1x1 surf=1x1 dpi=065"),
        V(l, "aacompact v=1 seq=100000000 vid=1x1 reg=1x1 surf=1x1 dpi=1"),
        V("TccCarPlay", "### danpung-info-appear night=1 set=2 stock_nm=-10 stock_ad=99",
          "### danpung-info-appear night=1 set=2 stock_nm=-10 stock_ad=99"),
        V("TccCarPlay", "[AirPlay] ### danpung-info-appear night=0 set=0 stock_nm=1 stock_ad=85 \t ",
          "### danpung-info-appear night=0 set=0 stock_nm=1 stock_ad=85", level="W"),
        V("TccCarPlay", "### danpung-info-appear night=2 set=0 stock_nm=1 stock_ad=85"),
        V("TccCarPlay", "### danpung-info-appear  night=0 set=0 stock_nm=1 stock_ad=85"),
        V("TccCarPlay", app, app, level="E"), V("TccCarPlay", app.replace("-2147483648", "-0")),
        V("TccCarPlay", app.replace("-2147483648", "2147483648")), V("TccCarPlay", app.replace("serial=134217727", "serial=0")),
        V("DanpungPPOwner", "cpuisync v=1 seq=1 cmd=19 ui=0 map=0"),
    ]


def crash_vectors():
    ar, d = "AndroidRuntime", "DEBUG"
    return [
        V(ar, "FATAL EXCEPTION: main", "FATAL EXCEPTION: main", level="E"),
        V(ar, "FATAL EXCEPTION: Thread-12", "FATAL EXCEPTION: <thread-redacted>", level="E"),
        V(ar, "Process: com.daudio.app.dipo, PID: 1234", "Process: com.daudio.app.dipo, PID: 1234", level="E"),
        V(ar, "Process: com.example.secret, PID: 55", "Process: <other-process>, PID: 55", level="E"),
        V(ar, "Process: com.daudio.app.dipo, PID: abc", None, level="E"),
        V(ar, "\tat com.android.server.Foo.bar(Foo.java:123)", "at com.android.server.Foo.bar (source-line 123)", level="E"),
        V(ar, "at com.secret.App.run(App.java:5)", "at <symbol-redacted> (source-line 5)", level="E"),
        V(ar, "at java.lang.Thread.run(Native Method)", "at java.lang.Thread.run (Native Method)", level="F"),
        V(ar, "at dalvik.system.NativeStart.main(Unknown Source)", "at dalvik.system.NativeStart.main (Unknown Source)", level="E"),
        V(ar, "at android.os.Handler.x(Handler.java)", "at android.os.Handler.x (<source-redacted>)", level="E"),
        V(ar, "at android.os.Handler.x(Handler.java:12a)", None, level="E"),
        V(ar, "java.lang.IllegalStateException: secret text length=5, index=-1;",
          "exception: java.lang.IllegalStateException <message-redacted> length=5 index=-1", level="E"),
        V(ar, "Caused by: java.lang.UnsatisfiedLinkError: dlopen failed: com.android.Foo kr.danpung.Bar java.lang.X android.y",
          "Caused by: java.lang.UnsatisfiedLinkError <message-redacted> ref=com.android.Foo ref=kr.danpung.Bar ref=java.lang.X",
          level="E"),
        V(ar, "Suppressed: com.private.CustomException: x", "Suppressed: <exception-class-redacted> <message-redacted>", level="E"),
        V(ar, "... 12 more", "... 12 more", level="E"), V(ar, "... 12 less", None, level="E"),
        V(ar, "java.lang.SecurityException: needs android.permission.GET_TASKS",
          "exception: java.lang.SecurityException <message-redacted> permission=android.permission.GET_TASKS", level="E"),
        V(ar, "plain text", None, level="E"), V(ar, "FATAL EXCEPTION: main", None, level="W"),
        V("libc", "Fatal signal 11 (SIGSEGV) at 0xdeadbaad (code=1), thread 123 (Binder_1)",
          "Fatal signal 11 (SIGSEGV) at 0xdeadbaad code=1", level="F"),
        V("libc", "Fatal signal 6 (SIGABRT), code -6 in tid 99 (x), fault addr 0x1234",
          "Fatal signal 6 (SIGABRT) at 0x1234 code=-6", level="F"),
        V("libc", "Fatal signal 100 (SIGSEGV)", None, level="F"), V("libc", "Fatal signal 11 (SIGFOO) x", None, level="F"),
        V(d, "pid: 1234, tid: 1240, name: Thread  >>> com.daudio.app.dipo <<<",
          "pid: 1234, tid: 1240, process: com.daudio.app.dipo"),
        V(d, "signal 11 (SIGSEGV), code 1 (SEGV_MAPERR), fault addr 00000000",
          "signal 11 (SIGSEGV), code 1, fault addr 00000000", level="F"),
        V(d, "backtrace:", "backtrace:", level="F"),
        V(d, "#00 pc 0001a2b4 /system/lib/libc.so (abort+4)", "#00 pc 0001a2b4 /system/lib/libc.so", level="F"),
        V(d, "#01 pc 00001234 /data/app/x.apk", None, level="F"),
        V("dalvikvm", "VFY: unable to resolve virtual method 123: Lcom/android/Foo;.bar ()V",
          "VFY: <details-redacted> refs: Lcom/android/Foo;.bar", level="W"),
        V("dalvikvm", "JNI WARNING: something", "JNI diagnostic: <details-redacted>", level="E"),
        V("dalvikvm", "Could not find method android.app.Foo.bar, referenced from method com.secret.X.y",
          P("VM linkage diagnostic: <details-redacted>"), level="W"),
        V("dalvikvm", "random warning", None, level="W"),
    ]


def activity_vectors():
    am = "ActivityManager"
    return [
        V(am, "Start proc com.google.android.projection.sink for service com.google.android.projection.sink/.X: "
              "pid=2345 uid=10012 gids={}", "AA process started pid=2345 package=com.google.android.projection.sink"),
        V(am, "Process com.android.bluetooth (pid 2222) has died.", "BT process died pid=2222 package=com.android.bluetooth"),
        V(am, "Process com.daudio.app.dipo has crashed too many times: killing!",
          "AM process crash-stop reason=excessive-crashes package=com.daudio.app.dipo", level="W"),
        V(am, "ANR in com.android.btsettings (com.android.btsettings/.Main)", "BTSettings ANR package=com.android.btsettings", level="E"),
        V(am, "Force stopping com.google.android.projection.sink appid=10012 user=0: from pid 1",
          "AA force-stop package=com.google.android.projection.sink"),
        V(am, "Force finishing activity com.android.bluetooth/.X", "BT activity finished package=com.android.bluetooth", level="W"),
        V(am, "Killing 2345:com.google.android.projection.sink/u0a12 (adj 9): empty",
          "AA process killed pid=2345 package=com.google.android.projection.sink"),
        V(am, "Scheduling restart of crashed service com.daudio.app.dipo/.service.DipoService in 5000ms",
          "AM service restart reason=crashed package=com.daudio.app.dipo service=.service.DipoService delay_ms=5000", level="W"),
        V(am, "Service crashed 3 times, stopping: ServiceRecord{41a2b3c8 u0 com.tcc.iap2server/.Iap2Service}",
          "AM service stopped reason=excessive-crashes count=3 package=com.tcc.iap2server service=.Iap2Service", level="W"),
        V(am, "START u0 {act=android.intent.action.MAIN cmp=com.daudio.app.phoneprojection/.wireless.popup."
              "WirelessAlertDialogActivity} from pid 1", S(6, 38, 1)),
        V(am, "START u0 {cmp=com.daudio.app.dipo/.ui.DipoActivity}", S(6, 38, 2)),
        V(am, "START u0 {cmp=com.daudio.app.dipo/.ui.DipoActivityX}", None),
        V(am, "Start proc com.example.x for activity: pid=1", None),
        V(am, "Process com.example (pid 1) has died.", None),
        V(am, "Displayed com.daudio.app.dipo/.ui.DipoActivity: +500ms", None),
    ]


CPS = "[ CarPlayService ] "


def cp_vectors():
    c = "CarPlayService"
    return [V(c, CPS + m, o) for m, o in (
        ("onSessionCreated()", S(2, 1)), ("onSessionInitialized()", S(2, 2)), ("onSessionFailed()", S(2, 3)),
        ("onSessionStarted() : transportType(2)", S(2, 4, 2)), ("onSessionStarted() : transportType(3)", None),
        ("onSessionFinalized() : transportType(0)", S(2, 5, 0)),
        ("onAudioInputDeviceOpen()", S(2, 6, 1)), ("onAudioInputDeviceClose()", S(2, 6, 0)),
        ("onAudioOutputDeviceOpen()", S(2, 7, 1)), ("onAudioOutputDeviceClose()", S(2, 7, 0)),
        ("onAudioStreamStart() : streamType(100) audioType(2) sampleRate(44100)", S(2, 8, 100, 2, 44100)),
        ("onAudioStreamStart() : streamType(103) audioType(2) sampleRate(44100)", None),
        ("onAudioStreamStart() : streamType(100) audioType(2) sampleRate(44101)", None),
        ("onAudioStreamStop() : streamType(102)", S(2, 9, 102)),
        ("receiver.onReceive() android.hardware.usb.action.CARPLAY_DEVICE_ATTACHED", S(3, 7, 1)),
        ("receiver.onReceive() android.hardware.usb.action.CARPLAY_DEVICE_DETACHED", S(3, 7, 0)),
        ("connectCarPlay()", S(2, 10)), ("disconnectCarPlay()", S(2, 11)), ("startCarPlay()", S(2, 12)),
        ("stopCarPlay()", S(2, 13)),
        ("connectCarPlay() TccCarPlayNativeMethod_ConnectCarPlay() : NOT_READY", S(15, 1, 18)),
        ("connectCarPlay() reregisterBonjourRecord : OK", S(15, 5, 0)),
        ("TccCarPlayNativeMethod_ReregisterBonjourRecord() : NOT_IN_USE", S(15, 6, 16)),
        ("TccCarPlayNativeMethod_ReregisterBonjourRecord() : SOMETHING", None))]


def cplink_vectors():
    t, c, h = "TccCarPlay", "CarPlayService", "hostapd"

    def link(ev, value=0, count=1):
        return f"cplink v=1 gen=1 ev={ev} value={value} first=0 last=0 count={count}"
    f19 = ("v=1 gen=1 ka_prof=2 ka_err=-6753 lp_neg=1 first_end=3 end_err=0 scr_phase=5 scr_exp=100 scr_got=99 "
           "scr_err=-1 grace_try=1 grace_ok=1 grace_fail=0 grace_cancel=0 dt_scr_end_ms=-1 dt_rtsp_ms=12 dt_aud_ms=34 dt_scr_ms=56")
    f28 = f19.replace("v=1", "v=2", 1) + (" real_end=3 real_end_err=-2147483648 bg_td_cnt=2 last_scr_phase=0 last_scr_exp=1 "
                                          "last_scr_got=1 last_scr_err=0 dt_http_ms=-1 dt_ka3_ms=2147483647")
    return [
        V(c, CPS + "onSessionStarted() : transportType(1)", S(2, 4, 1)),
        V("CarPlay_", "[ u ] onRouteGuidanceUpdate => mDistanceToNextManeuver 250", "cproute v=1 gen=1 first_ms=1000"),
        V("CarPlay_", "[ u ] onRouteGuidanceUpdate => mDistanceToNextManeuver 260", None),
        V(c, CPS + "onScreenStarted()", (S(2, 14, 1), link(3))),
        V(c, CPS + "onScreenStopped()", (S(2, 14, 0), link(2))),
        V(c, CPS + "onScreenTimeout()", (S(2, 15), link(1))),
        V(t, "[AirPlay] Screen stream timeout - len", link(4)),
        V(t, "Screen stream timeout - body", link(5), level="W"),
        V(t, "### Sender went dead. Stopping.", link(6), level="E"),
        V(t, "Keep alive started", link(7)), V(t, "keep alive stopped", link(8)),
        V(t, "KeepAlive timed out", link(9)), V(t, "Idle timeout after 30 seconds with no audio", link(10, 30)),
        V(t, "Idle timeout after 1234567 seconds with no audio", None),
        V(t, "Control socket closed", link(11)), V(t, "[AirPlay] Teardown rtsp://x", link(12)),
        V(h, "wlan0: AP-STA-DISCONNECTED 00:11:22:33:44:55", link(13)),
        V(h, "wlan0: AP-STA-CONNECTED 00:11:22:33:44:55", link(14)),
        V(h, "wlan0: AP-DISABLED", link(15), level="W"), V(t, "keep alive failed", link(16)),
        V(h, "wlan0: STA 00:11:22:33:44:55 IEEE 802.11: disconnected due to excessive missing ACKs", link(17)),
        V(h, "wlan0: STA 00:11:22:33:44:55 IEEE 802.11: disassociated due to inactivity", link(18)),
        V(t, "### Failure: -6722", link(19, 6722)), V(t, "AirPlay session ended: reason=-6753", link(20, -6753)),
        V(t, "AirPlay session ended: reason=-0", None), V(t, "KeepAlive timed out", link(9, count=2)),
        V(t, "danpung-cp-link " + f19, "danpung-cp-link " + f19),
        V(t, "  [AirPlay] danpung-cp-link " + f28 + " ", "danpung-cp-link " + f28, level="W"),
        V(t, "danpung-cp-link " + f19.replace("gen=1", "gen=0")),
        V(t, "danpung-cp-link " + f19.replace("ka_prof=2", "ka_prof=4")),
        V(t, "danpung-cp-link " + f19.replace("dt_rtsp_ms=12", "dt_rtsp_ms=-2")),
        V(t, "danpung-cp-link " + f19.rsplit(" ", 1)[0]),
        V(c, CPS + "onSessionFinalized() : transportType(1)", (S(2, 5, 1), P("navaudio v=1 gen=1 mode=-1"))),
        V(h, "wlan0: AP-STA-CONNECTED 00:11:22:33:44:55", None),
    ]


def system_vectors():
    m, a2, bs, bm, mf = "MountService", "A2dpStateMachine", "BTCMService", "BTCMStateMachine", "MediaFocusControl"
    mac = "00:11:22:AA:BB:CC"

    def bt(d, e, src=0):
        return f"btdev v=2 domain={d} event={e} dev=0 src={src}"
    p = "<> isPossibleStartConnection: AUTO_CONNECTION_"
    return [
        V(m, "volume state changed for /storage/usb1 (mounted -> unmounted)", S(3, 8, 1, 5, 2)),
        V(m, "volume state changed for /mnt/media_rw/usb0 (checking -> mounted)", S(3, 8, 0, 3, 5), level="D"),
        V(m, "volume state changed for /storage/sdcard0 (checking -> mounted)", None),
        V(m, "volume state changed for /storage/usb2 (mounted -> weird)", None),
        V(a2, f"Connection state {mac}: 0->2", (S(4, 1, 0, 2), bt(4, 1, 2))),
        V(a2, f"A2DP Playing state : device: {mac} State:10->11", (S(4, 2, 10, 11), bt(4, 2, 2))),
        V(a2, "Connection state nomac: 0->2", None), V(a2, f"Connection state {mac}: 0->4", None),
        V(bs, "<> preConditionCheckForConnectSpp = true", S(18, 1, 1)),
        V(bs, "<> btcmGetCountConnectedDevices:: 2", S(18, 2, 2)),
        V(bs, "<> btcmSppConnect :: device is 11:22:33:44:55:66, vendor id = 76", (S(18, 3, 76, 1), bt(18, 3, 2))),
        V(bs, "<> btcmSppConnect :: device is xx, vendor id = 117", (S(18, 3, 117), bt(18, 3))),
        V(bs, "<> btcmOnlyHfpDisconnect::: Galaxy, true", (S(18, 4, 1), bt(18, 4))),
        V(bs, "<> btcmOnlyHfpConnect::: Galaxy, false", (S(18, 5, 0), bt(18, 5))),
        V(bs, "<> sendHFPConnectRequestForSppOpen = 3", S(18, 6, 3)),
        V(bs, "<> btcmSetConnectedSppDev :: device is x status = 2", (S(18, 8, 2), bt(18, 8))),
        V(bs, "<> device will disconnect so spp also Close - x", (S(18, 9), bt(18, 9))),
        V(bs, "<> handleBtcmReceivedEvent::: HFP-ACTION_CONNECTION_STATE_CHANGED - x, N: 2, P:0, R: 255",
          (S(18, 10, 2, 0, 255), bt(18, 10))),
        V(bs, "<> handleBtcmReceivedEvent::: A2DP-ACTION_CONNECTION_STATE_CHANGED - x, N: 0, P:2, R: 1",
          (S(18, 11, 0, 2, 1), bt(18, 11))),
        V(bs, "<> handleBtcmReceivedEvent::: AVRCP-ACTION_CONNECTION_STATE_CHANGED - x, N: 1, P:1, R: 0",
          (S(18, 12, 1, 1, 0), bt(18, 12))),
        V(bs, "<> btcmSppDisconnect :: device is x", (S(18, 13), bt(18, 13))),
        V(bs, "<BTCM> btcmSetupConnectivityConnectionStatus: Type = 2, reason = 3, Status = true, Address = 11:22",
          (S(18, 14, 2, 3, 1), bt(18, 14))),
        V(bs, "<> btcmNotifyBusyStatus: false", S(18, 15, 0)), V(bs, "<> isAvailableService: false", S(18, 16)),
        V(bs, "<> btcmSetHiddenMode: SCAN_MODE_NONE", S(18, 17, 0)),
        V(bs, "<> btcmSetConnectableMode: SCAN_MODE_CONNECTABLE", S(18, 17, 1)),
        V(bs, "<> btcmSetDiscoverableMode: SCAN_MODE_CONNECTABLE_DISCOVERABLE::: 120", S(18, 17, 2)),
        V(bs, "<> btcmSetConnectableMode: It's cannot by FACTORY RESET", S(18, 17, 1, 1)),
        V(bs, "<> btcmSetConnectableMode: It's cannot by NOT ACCON", S(18, 17, 1, 2)),
        V(bs, "<> btcmSetConnectableMode: It's cannot by VIVS", S(18, 17, 1, 3)),
        V(bs, "<> btcmDisconnect::: AB:**:**, true", (S(18, 20, 1), bt(18, 20))),
        V(bs, "<> btcmDisconnect::: x, maybe", None),
        V(bs, "<> preConditionCheckForConnectSpp = true", None, level="W"),
        V(bm, p + "NOT_AVAILABLE_AND_HIDDEN -- 2 devices are connected", S(18, 18, 3, 1)),
        V(bm, p + "NOT_AVAILABLE_AND_HIDDEN -- CarPlay is connected. There is one connected device.", S(18, 18, 3, 2)),
        V(bm, p + "AVAILABLE -- CarPlay is connected. There is no connected device and there is BT Audio supported device",
          S(18, 18, 1, 3)),
        V(bm, p + "AVAILABLE -- There is one connected device but there is available connection.", S(18, 18, 1, 4)),
        V(bm, p + "AVAILABLE -- There is no connected device", S(18, 18, 1, 5)),
        V(bm, p + "NOT_AVAILABLE_AND_CONNECTABLE -- There is one connected device but also no more available device",
          S(18, 18, 2, 6)),
        V(bm, p + "NOT_AVAILABLE_AND_CONNECTABLE -- There is no connected device but also no more available device",
          S(18, 18, 2, 7)),
        V(bm, "<BTCM> Bluetooth Connection is successed to (Galaxy, 11:22) from BTCMSM_TYPE_CON_AUTO",
          (S(18, 19, 3, 1), bt(18, 19))),
        V(bm, "<BTCM> Bluetooth Connection is failed to (Galaxy, 11:22) from BTCMSM_TYPE_UNKNOWN", (S(18, 19, 0, 0), bt(18, 19))),
        V(bm, "<BTCM> Bluetooth Connection is failed to (Galaxy, 11:22) from BTCMSM_TYPE_OTHER", None),
        V(mf, "AudioFocus  requestAudioFocus() from android.media.AudioManager@41 com.x", S(5, 1)),
        V(mf, "AudioFocus  abandonAudioFocus() from android.media.AudioManager@41 com.x", S(5, 2), level="W"),
        V(mf, "AudioFocus DOA client for requestAudioFocus(), aborting.", S(5, 3)),
        V(mf, "AudioFocus  requestAudioFocus() from x", None, level="D"),
    ]


GUARDS = ("skip cp 0x834 during wpp/android connect", "skip 2nd bt auto-connect during aa", "skip auto cp spp open during aa",
          "skip bond cp spp open during aa", "stop 0xb8a retry cap while btcm disconnecting",
          "defer 0xb8a while btcm busy or hfp disconnecting", "relisten ended listener cleared",
          "spp connect armed 0xb8a for queued iS disconnect", "spp connect retriggered hfp for connected android")
OWNER_EVENTS = ("wireless connected submitted from native session", "wireless end submitted after inactive barrier",
                "r4 previous wireless end submitted after generation change", "native disconnect reported error; no end submitted",
                "operation unavailable; no synthetic completion", "worker rejected operation", "worker rejected delayed operation",
                "r4 connected held until previous session end is submitted",
                "r4 explicit native connect reported error; explicit lock released, no state published",
                "explicit wireless native connect requested", "explicit paired-peer bootstrap requested",
                "r4 explicit connect produced no native session; explicit lock released",
                "r4 explicit target cancelled before any native session; explicit lock released",
                "r4 cancelled explicit target started late; ending its native session",
                "r4 native identity belongs to another learned phone; session not attributed",
                "r4 native identity differs from learned peer; session not attributed",
                "r4 owed end dropped after profile change", "r4 owed end unavailable; dropped", "attach unavailable",
                "receiver removal unavailable")


def owner_vectors():
    o = "DanpungPPOwner"

    def pp(e):
        return f"ppowner v=1 event={e}"
    v = [V("DanpungBt", g, f"btguard v=1 ev={i}") for i, g in enumerate(GUARDS, 1)]
    v += [V("DanpungBt", GUARDS[0], None, level="W"), V("DanpungBt", "skip something else")]
    v += [V(o, msg, pp(i)) for i, msg in enumerate(OWNER_EVENTS, 1)]
    v += [V(o, msg, pp(e)) for msg, e in (
        ("cp theme bootstrap failed; detached half-open comp4 iap2", 89), ("cp theme guard tripped; detached half-open comp4 iap2", 90),
        ("cp queued attach skipped while aa active", 91), ("cp auto attach skipped while aa active", 92),
        ("cp ignored stale comp4 disconnect during pending bt attach", 93),
        ("cp keepbt passed disable", 21), ("cp keepbt skipped disable", 22), ("cp keepbt skipped disable after wireless end", 86),
        ("cp keepbt passed disable usb", 87), ("cp keepbt passed disable switch off", 88),
        ("cp fallback started", 23), ("cp fallback bootstrap requested", 24), ("cp fallback no session", 25),
        ("cp fallback session created", 26), ("cp fallback refused", 27), ("cp fallback cancelled", 28),
        ("bootstrap silent no owner", 29), ("run silent register", 30), ("details silent 1", 31), ("details silent 12", 42),
        ("details unavailable", 43), ("cp explicit session ended unpublished; explicit lock released", 44),
        ("cp fallback waits for live attach", 45), ("cp fallback detaches ended attach", 46), ("cp key popup kept", 49),
        ("publish silent 1", 51), ("publish silent 23", 73), ("connect silent 1", 80), ("connect silent 6", 85))]
    v += [V(o, "details silent 13"), V(o, "publish silent 24"), V(o, "connect silent 7"),
          V(o, "cp video command=3 submitted=1", "cpvideo v=1 cmd=3 ok=1"), V(o, "cp video command=5 submitted=1")]
    v += [V(o, msg, f"cpauto v=1 op={op} why={why}") for msg, op, why in (
        ("cp auto arm gen=5", 0, 1), ("cp recovery hold screen", 1, 1), ("cp auto enter fallback Z(0) gen=2", 1, 2),
        ("cp auto enter already_fg gen=2", 1, 3), ("cp auto enter blocked gen=2", 1, 4), ("cp auto enter teardown gen=2", 1, 4),
        ("cp recovery hold paused", 2, 1), ("cp recovery hold vehicle audio mode=49", 2, 2), ("cp auto play sent gen=1 main=1", 2, 3),
        ("cp auto play focus_denied gen=1", 2, 4), ("cp auto play noop_playing gen=1", 2, 5), ("cp auto play teardown gen=1", 2, 6),
        ("cp auto play blocked gen=1", 2, 6), ("cp auto first_frame_retry blocked gen=4", 3, 1),
        ("cp auto first_frame_retry lost_screen gen=0", 3, 2), ("cp auto first_frame_retry fg_changed gen=2147483647", 3, 3))]
    v += [V(o, "cp auto first_frame_retry blocked gen=04"), V(o, "cp auto first_frame_retry other gen=4"),
          V(o, "cp auto play sent gen=1 main=2")]
    return v


PPS = "[ PhoneProjectionService ] "


def pp_vectors():
    pp = "PhoneProjection"
    rows = [
        ("isCarPlayConnected is true", S(6, 1, 1)), ("isAndroidAutoConnected is true", S(6, 1, 2)),
        ("isMirrorLinkConnected is true", S(6, 1, 4)), ("isCarLifeConnected is true", S(6, 1, 8)),
        ("connectivityConnectPPHandler isConnectivityActivated return true", S(6, 2)),
        ("connectivityConnectAnotherDevice()", S(6, 3)), ("sendDisconnectPPFromBT()", S(6, 4)),
        ("sendDisconnectPPFromBT() btAddress, deviceSerial is Null", S(6, 4, 1)), ("sendConnectPPFromBT()", S(6, 5)),
        ("sendConnectPPFromBT() btAddress, deviceSerial is Null", S(6, 5, 1)), ("HANDLER_PHONEPROJECTION_CONNECT", S(6, 6)),
        ("HANDLER_PHONEPROJECTION_DISCONNECT", S(6, 7)), ("HANDLER_CONNECTION_TIMEOUT", S(6, 21)),
        ("connectivityDisconnectPPHandler mPPType[2], trans[-1]", S(6, 8, 2, -1)),
        ("disconnectPP ppType = 1, transferType = 255", S(6, 9, 1, 255)),
        ("[IMP.] [PP -> AA] connectPP ppType = 2 x", S(6, 10, 2, 2)), ("[IMP.] [PP -> CP] connectPP ppType = -1", S(6, 10, 1, -1)),
        ("connectivityConnectPPHandler Not Ready TRANSFER_UNKNOWN", S(6, 11)),
        ("connectivityConnectPPHandler Not Ready mTransferType[3]", S(6, 11, 1, 3)),
        ("setDisconnectReason : 65535", S(6, 12, 65535)), ("setDisconnectReason : 65536", None),
        ("sendMessageToHandler what = 7 result:true", S(6, 13, 7, 1)), ("removeMessageFromHandler what = 7", S(6, 14, 7)),
        ("requestWLDeviceConnectStatusUpdate [Galaxy], connectStatus (2), transferType = 1", S(6, 15, 2, 1)),
        ("sendTimeOutTimer ppType[1]", S(6, 16, 1)), ("updateDeviceWPPDeviceStatusInfo nConnect [0]", S(6, 17)),
        ("onBTCMBusyStatusChanged isBusy = true", S(6, 18, 1)),
        ("requestWLDeviceConnectStatusUpdate WirelessPPUtils.getDeletingStatus() = 1", S(6, 19, 1)),
        ("onReceive() - com.telechips.android.iap2.start", S(6, 20, 1)), ("onReceive() - com.telechips.android.iap2.finish", S(6, 20, 2)),
        ("onReceive() - com.telechips.android.gpm.start", S(6, 20, 3)), ("onReceive() - com.telechips.android.gpm.finish", S(6, 20, 4)),
        ("onReceive() - com.daudio.app.dipo.start", S(6, 20, 5)), ("onReceive() - com.daudio.app.dipo.finish", S(6, 20, 6)),
        ("connectivitySppConnect", S(6, 22)), ("connectivitySppConnect userType[1], autoConnection[0]", S(6, 23, 1, 0)),
        ("checkConnectionDevice same device isReady[1], transferType[2]", S(6, 24, 1, 2)),
        ("checkConnectionDevice mStatus == null", S(6, 25)),
        ("checkConnectionDevice same device ppType[2], isInitPopup[false]", S(6, 26, 2, 0)),
        ("showWirelessConnectingPopup", S(6, 27)), ("canShowWirelessPopup ret = false", S(6, 28, 0)),
        ("connectivityConnectionTimeout() ppType[1], tryCount[2], timeoutReason[3]", S(6, 29, 1, 2, 3)),
        ("connectivityCloseConnectionTimeoutDialog()", S(6, 30)), ("isSppConnected() ret = true", S(6, 31, 1)),
        ("onSppConnect() ret = true", S(6, 32, 1, 1)), ("onSppDisconnect() ret = false", S(6, 32, 0, 0)),
        ("onAllKeyForService() CUSTOM PTT Key mKeyLongCheck = true", S(6, 33, 1)),
        ("<======= showAlertDialog Start =======> isPopupType = 4", S(6, 34, 4)),
        ("onClick mTextView.getText().toString() = Connect", S(6, 35)),
        ("broadcast action = com.daudio.app.PhoneProjection.Wireless.SEND_CONNECTION_PHONEPROJECTION", S(6, 36, 1)),
        ("broadcast action = com.android.app.PhoneProjection.CP_FIRST_CONNECTED", S(6, 36, 2)),
        ("broadcast action = com.daudio.app.PhoneProjection.Wireless.connection_timeout", S(6, 36, 3)),
        ("broadcast action = android.bluetooth.device.action.START_SPP_CONNECT_FOR_CONNECTIVITY", S(6, 36, 4)),
        ("sendConnectPP mType = 2", S(6, 39, 2)), ("sendConnectPP Not Ready transferType = 1", S(6, 40, 1)),
        ("sendConnectPP not ready isExsistBTDevice() = false", S(6, 41, 0)),
        ("requestWLDeviceReadyStatusUpdate [Galaxy], Ready (1)", S(6, 42, 1)),
        ("connectivityConnectPP ppType[2], Init[true], Auto[false], OnOff[true]", S(6, 43, 2, 1, 2)),
        ("connectivityConnectPP ppType[2], Init[yes], Auto[false], OnOff[true]", None),
    ]
    v = [V(pp, PPS + msg, out) for msg, out in rows]
    v += [V(pp, "[ WirelessAlertDialogActivity ] onPause() finish Activity", S(6, 37, 1)),
          V(pp, "[ AlertDialogActivity ] onPause() finish Activity", S(6, 37, 2)),
          V(pp, "[ OtherActivity ] onPause() finish Activity", None), V(pp, "[ Bad-Class ] HANDLER_CONNECTION_TIMEOUT", None),
          V(pp, PPS + "HANDLER_CONNECTION_TIMEOUT", None, level="V")]
    v += [V("DiPOManager", "isDiPOActivated :true", S(7, 1, 1), level="E"), V("DiPOManager", "isDiPOActivated :true", None, level="E"),
          V("DiPOManager", "isDiPOActivated :false", S(7, 1, 0), level="E"),
          V("DiPOManager", "isDiPOWireless :true", S(7, 2, 1), level="E"), V("DiPOManager", "isDiPOWireless :true", None, level="I")]
    return v


DS = "[ DipoService ] "


def audio_vectors():
    mi, cp = "MicomAudioManager", "CarPlay_"
    v = [V(mi, "startAudio() :  App Name : com.google.android.projection.sink.X@41 AudioType : 18", S(10, 1, 1, 18, 1)),
         V(mi, "endAudio() :  App Name : other.App@1 AudioType : 3", S(10, 1, 0, 3, 7), level="D"),
         V(mi, "endAudio() :  App Name : other.App@1 AudioType : 256", None)]
    v += [V(mi, f"{fn}() :  App Name :{sep}{ctx}", S(10, 2, kind, n, client)) for fn, sep, ctx, kind, n, client in (
        ("startDiPOMusic", " ", "com.daudio.app.dipo.X", 1, 14, 2), ("endDiPOMusic", " ", "x", 0, 14, 7),
        ("startDiPOCall", " ", "com.mnsoft.navi", 1, 11, 3), ("endDiPOCall", " ", "x", 0, 11, 7),
        ("startDiPOsiri", " ", "x", 1, 12, 7), ("endDiPOsiri", " ", "x", 0, 12, 7),
        ("startDiPORing", " ", "x", 1, 16, 7), ("endDiPORing", " ", "x", 0, 16, 7),
        ("startDiPOAlt", "", "x", 1, 13, 7), ("endDiPOAlt", "", "com.google.android.projection.y", 0, 13, 1))]
    rows = [("--< StartAudio : NaviSound - DIPOALT", S(11, 1, 1, 1)), ("--< StartAudio : NaviSound - DIPOALT failed", S(11, 1, 1, 0)),
            (" --< StartAudio : AltSound - DIPOALTSOUND", S(11, 2, 1, 1)), ("--< StartAudio : AltSound - DIPOALTSOUND failed", S(11, 2, 1, 0)),
            ("isDipoActivated : false", S(11, 3)), ("onAudioStreamStart() MUSIC == phone bug fixed.", S(11, 4)),
            ("Telematics Call is active : true", S(11, 5, 1)), ("Telematics Call is active : true", None),
            ("onDuckAudio()", S(11, 6, 1)), ("onDisableBluetooth() ", S(15, 2)), ("onDisableBluetooth()", None),
            ("onSessionDetails() ", S(15, 3)), ("sendBroadcast() ACTION_DISABLE_BLUETOOTH", S(15, 4)),
            ("onUnDuckAudio", S(11, 6, 0)), ("onChangeMainAudioMode() MainAudio: DISABLE", S(11, 7, 0)),
            ("onChangeMainAudioMode() MainAudio: ENABLE", S(11, 7, 1)), ("onChangeMainAudioMode() MainAudio: SAME", S(11, 7, 2)),
            ("requestAudioFocus() NOT CONTROLLER", S(11, 8, 0)), ("requestAudioFocus() Music", S(11, 8, 1)),
            ("requestAudioFocus() Phone", S(11, 8, 2)), ("requestAudioFocus() Siri", S(11, 8, 3)),
            ("requestMusicStart() mIsMusicAudioFocusGained: true", S(11, 9, 1)),
            ("==========================> updateMicomAudioStatus AudioType is Telephony", S(11, 10, 3)),
            ("==========================> updateMicomAudioStatus AudioType is Unknown", S(11, 10, -1)),
            ("getModeManager().getCurrentMode():96", S(11, 11, 96)), ("mIsMusicAudioFocusGained:false", S(11, 12, 0)),
            ("onAudioStreamStart() MUSIC", S(11, 13)), ("onAudioStreamStart() AudioType Media but not ready main audio", S(11, 14)),
            ("=========> Don`t update Micom Update", S(11, 15)), ("==) endDiPOMusic()", S(11, 16)),
            ("ACTION_SHORTCUT_DIPO_CUSTOM ", S(11, 17)), ("onChangeNaviRoute() status:7", S(9, 4, 7)),
            ("setOemNaviSound() true", S(9, 5, 1)), ("setOemNaviSound() false", S(9, 5, 0)), ("stopOemNaviGuide() ", S(9, 6)),
            ("onChangeNaviMode() TurnByTurn: ENABLE", S(9, 7, 1)), ("onChangeNaviMode() TurnByTurn: DISABLE", S(9, 7, 0)),
            ("onChangeNaviRoute() status:10", None)]
    v += [V(cp, DS + msg, out) for msg, out in rows]
    v += [V(cp, DS + "onDuckAudio()", None, level="D")]
    g = "GalReceiver"
    v += [V(g, "Sending unexpected message on channel 7", S(16, 1, 7), level="W") for _ in range(3)]
    v += [V(g, "Sending unexpected message on channel 7", None, level="W") for _ in range(2)]
    v += [V(g, "Sending unexpected message on channel 8", S(16, 1, 8, 0, 2), level="W"),
          V(g, "Failed to dispatch message of type 32774 size=123456", S(16, 2, 32774, 65535), level="E"),
          V(g, "Failed to dispatch message of type 32774 size=0123", None, level="E"),
          V(g, "Sending unexpected message on channel 7", None, level="E")]
    return v


def iap2_vectors():
    i = "iAP2"
    v = [V(i, "iAP2ControlSessionHandleMsg msgType=0x5204", S(17, 1, 20996, 1), level="E"),
         V(i, "iAP2ControlSessionHandleMsg msgType=0x1d02  ", S(17, 1, 7426, 1), level="E"),
         V(i, "iAP2ControlSessionHandleMsg msgType=0x05204", None, level="E"),
         V(i, "In identification, Cmd [0x1d00] is rejected by iOS", S(17, 2, 7424), level="E"),
         V(i, "information reject paramId 5 msgCnt 2", S(17, 3, 5, 2), level="E"),
         V(i, "information reject param 7[3]", S(17, 5, 7, 3), level="E"),
         V(i, "information reject param 9", S(17, 4, 9), level="E"),
         V(i, "iAP2ControlIden_Reject(12) payloadLen =34 itemCnt 2", S(17, 6, 34, 2), level="E"),
         V(i, "iAP2Control unknown thing", None, level="E"), V(i, "short", None, level="E"),
         V(i, "AC : Recv -> StopLocationInformation", None, level="D")]
    v += [V(i, "iAP2ControlSessionHandleMsg msgType=0x5204", S(17, 1, 20996, n), level="E", dt=1) for n in range(2, 22)]
    v += [V(i, "iAP2ControlSessionHandleMsg msgType=0x5204", None, level="E", dt=1) for _ in range(2)]
    return v


def nav_audio_vectors():
    c, cp, t = "CarPlayService", "CarPlay_", "TccCarPlay"
    k = {"pid": 300, "tid": 302}
    alsa = "[TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback() "
    return [
        V(c, CPS + "onSessionStarted() : transportType(1)", S(2, 4, 1), pid=300, tid=301),
        V(c, CPS + "onAudioStreamStart() : streamType(101) audioType(5) sampleRate(48000)", S(2, 8, 101, 5, 48000), **k),
        V(cp, DS + "--< StartAudio : NaviSound - DIPOALT", S(11, 1, 1, 1), **k),
        V(t, "[AirPlay] Alt audio setting up AAC-LC/48000/1 extra", None, **k),
        V(t, "[AirPlay] Alt: Re-buffering: x", None, **k),
        V(t, "[AirPlay] Alt: Buffering complete, 120 ms (5760), 3 ticks late", None, **k),
        V(t, "danpung-nav-audio v=3 policy=2 codec=1 hz=48000 ch=1 rebuf=0 grace=10 wake=2 part=1 full=3 init_ms=500",
          P("navaudio v=1 gen=1 mode=-1 codec=1 hz=48000 ch=1 alt_starts=1 alt_rebuf=1"), **k),
        V(t, "danpung-nav-audio v=2 policy=0 codec=2 hz=44100 ch=2 rebuf=1 grace=0 wake=0",
          P("navaudio v=1 gen=1 mode=-1 codec=2 hz=44100"), **k),
        V(t, "danpung-nav-audio v=1 mode=2 hz=16000 ch=1 rebuf=0 grace=5", P("navaudio v=1 gen=1 mode=2"), **k),
        V(t, "danpung-nav-audio v=1 mode=3 hz=16000 ch=1 rebuf=0 grace=5", None, **k),
        V(t, "danpung-nav-audio v=3 policy=2 codec=1 hz=48000 ch=1 rebuf=0 grace=10 wake=2 part=1 full=3 init_ms=120001", None, **k),
        V(t, alsa + "Start : Stream Type(101) channels(1)", None, pid=300, tid=303),
        V(t, alsa + ": pcm_write failed retry(0)", None, pid=300, tid=303),
        V(t, alsa + "Stop : Stream Type(101)", P("navaudio v=1 gen=1"), pid=300, tid=303),
        V(c, CPS + "onAudioStreamStop() : streamType(101)", S(2, 9, 101), **k),
        V(c, CPS + "onSessionFinalized() : transportType(1)", (S(2, 5, 1), P("navaudio v=1 gen=1")), pid=300, tid=309),
        V(t, "danpung-nav-audio v=1 mode=2 hz=16000 ch=1 rebuf=0 grace=5", None, **k),
    ]


def cp_boot_vectors():
    cp, t = "CarPlay_", "TccCarPlay"

    def net(st, port=0, tables=0, tcp=0):
        return P(f"cpnet v=1 seq=1 stage={st} port={port} tables={tables} tcp={tcp}")
    return [
        V(t, "[AirPlay] AirPlay servers started", None),
        V(cp, DS + "startCarPlaySession() : isCpPhoneBtAudioPlaying = false", net(1)),
        V(t, "[AirPlay] Registering Bonjour _airplay._tcp. port 7000", net(2, 7000, 3, 13)),
        V(t, "[AirPlay] AirPlay servers started", net(3, 7000)),
        V(t, "[CarPlayControl] CarPlayControlClientStart: 0/0x0", net(4, 7000)),
        V(t, "[CarPlayControl] CarPlayControlClientStart: -6745/0xffffe5a7", net(5, 7000)),
        V("hostapd", "wlan0: AP-STA-CONNECTED 11:22:33:44:55:66", net(6, 7000)),
        V("dnsmasq", "DHCPACK(wlan0) 192.168.49.2 11:22:33:44:55:66 Galaxy", net(7, 7000, 3, 13)),
        V(t, "[AirPlay] ### Setup session failed: -6700", net(9, 7000)),
        V(t, "[CarPlayControl] Created controller [x]", net(14, 7000)),
        V(t, "[CarPlayControl] Controller [x] Activated Service [y]", net(15, 7000)),
        V(t, "[AirPlay] ### Control pair-verify HK failed: -1", net(16, 7000)),
        V(t, "[HTTPServer] Accepted connection from 192.168.49.2:51234", net(17, 7000, 3, 13)),
        V(t, "[AirPlay] Control pair-verify done", net(18, 7000, 3, 13)),
        V("iAP2", "AC : Recv -> StopLocationInformation", net(19, 7000), level="D"),
        V("DanpungPPOwner", "cpreq v=1 seq=1 ev=0 n=1 rec=1 rx=1 tx=1 last=0", "cpreq v=1 seq=1 ev=0 n=1 rec=1 rx=1 tx=1 last=0"),
        V("DanpungPPOwner", "cpreq v=1 seq=2 ev=0 n=1 rec=1 rx=1 tx=2 last=1", "cpreq v=1 seq=2 ev=0 n=1 rec=1 rx=1 tx=2 last=1"),
        V(cp, DS + "displayConnectionError() mConnectionErrorCnt:1", P("cpnet v=1 seq=1 stage=12 port=7000 tables=3 tcp=13 fail=4")),
        V(t, "[AirPlay] AirPlay servers started", None),
        V(cp, DS + "startCarPlaySession() : isCpPhoneBtAudioPlaying = true", P("cpnet v=1 seq=2 stage=1 port=0"),
          at=ms_of("23:59:50"), day="12-31"),
        V(t, "[AirPlay] AirPlay servers started", P("cpnet v=1 seq=2 stage=3"), at=ms_of("00:00:05"), day="01-01"),
        V(t, "[AirPlay] AirPlay servers started", None, at=ms_of("00:00:45"), day="01-01"),
    ]


def basic_groups():
    """원본 상태가 서로 섞이지 않도록 무리별로 따로 실행한다."""
    groups = {
        "display": display_vectors(), "crash": crash_vectors(), "activity": activity_vectors(), "aa": aa_vectors(),
        "cp": cp_vectors(), "cplink": cplink_vectors(), "system": system_vectors(), "owner": owner_vectors(),
        "pp": pp_vectors(), "audio": audio_vectors(), "iap2": iap2_vectors(), "navaudio": nav_audio_vectors(),
        "cpboot": cp_boot_vectors(), "diag": diag_vectors(), "own": own_vectors(),
    }
    tables = table_vectors()
    for i in range(0, len(tables), 150):
        groups[f"tables{i // 150:02d}"] = tables[i:i + 150]
    return groups


def lay_out(vectors, start="09:00:00.000", day="12-01"):
    """벡터마다 고유 시각을 매긴다. 기본 간격 1초, dt(ms)·at(ms)·day로 바꿀 수 있다."""
    lines, metas = [], []
    now = ms_of(start)
    for i, vec in enumerate(vectors):
        if "at" in vec:
            now = vec["at"]
        elif i:
            now += vec.get("dt", 1000)
        stamp = stamp_of(now, vec.get("day", day))
        lines.append(tt(vec["tag"], vec["msg"], vec["level"], stamp, vec.get("pid", 101), vec.get("tid", 202)))
        metas.append((stamp, vec))
    return lines, metas


def saved_by_stamp(files):
    """navlog*/events* 저장 줄을 시각별 OUT 목록으로 모은다."""
    out = {}
    for name in sorted(files):
        base = name.rsplit("/", 1)[-1]
        if not (base.startswith("navlog.txt") or base.startswith("events.txt")):
            continue
        for row in files[name].decode("latin-1").splitlines():
            out.setdefault(row[:18], []).append(row.split(": ", 1)[1] if ": " in row else row)
    return out


def _match(got, want):
    return got.startswith(want) if isinstance(want, P) else got == want


def check_basic_expectations(metas, files):
    """벡터 기대와 원본 저장 결과가 다른 항목 목록."""
    saved = saved_by_stamp(files)
    problems = []
    for stamp, vec in metas:
        got = sorted(saved.get(stamp, []))
        want = vec["out"]
        if want is None:
            ok = not got
        elif isinstance(want, tuple):
            ok = len(got) == len(want) and all(_match(g, w) for g, w in zip(got, sorted(want)))
        else:
            ok = len(got) == 1 and _match(got[0], want)
        if not ok:
            problems.append(f"{stamp} {vec['tag']}/{vec['level']} {vec['msg'][:120]!r}\n    기대={want!r}\n    결과={got!r}")
    return problems


# ---------------------------------------------------------------------------------------------------------------
# 상세 필터 표적 벡터
# ---------------------------------------------------------------------------------------------------------------
def D(tag, msg, sess=None, stored=None, level="I", absent=(), **kw):
    """sess: None 확인 안 함, False 행 없음, str 그 시각 sessions 행에 포함. stored: None/False/True/str(detail.txt)."""
    item = {"tag": tag, "msg": msg, "sess": sess, "stored": stored, "level": level, "absent": tuple(absent)}
    item.update(kw)
    return item


def detail_session_vectors():
    c, a = "CarPlayService", "AAProjection"
    v = [D(c, CPS + m, s, True) for m, s in (
        ("onSessionCreated()", "proto=cp ev=created why=- a=0 b=0 c=0"),
        ("onSessionInitialized()", "proto=cp ev=initialized why=-"), ("onSessionFailed()", "proto=cp ev=end why=failed"),
        ("onSessionStarted() : transportType(2)", "proto=cp ev=start why=- a=2"),
        ("onSessionFinalized() : transportType(1)", "proto=cp ev=end why=finalized a=1"),
        ("onSessionFinalized()", "proto=cp ev=end why=finalized a=-1"),
        ("startCarPlay()", "proto=cp ev=request why=start"), ("stopCarPlay()", "proto=cp ev=request why=stop"),
        ("connectCarPlay()", "proto=cp ev=request why=connect"), ("connectCarPlay() reregisterBonjourRecord : OK", False),
        ("disconnectCarPlay()", "proto=cp ev=request why=disconnect"))]
    v += [D(a, m, s, True) for m, s in (
        ("GalReceiver : ByeByeRequest from phone, reason: 3", "proto=aa ev=end why=byebye_phone a=3"),
        ("GalReceiver : ByeByeRequest from phone, reason: 1234567890", "proto=aa ev=end why=byebye_phone a=-1"),
        ("GalReceiver : ByeByeResponse from phone", "proto=aa ev=end why=byebye_answered"),
        # 원본의 sess_note 진입 조건은 대소문자를 구분하는 *ByeBye*라서 MSG_REQ_BYEBYE는 세션 행이 되지 않는다.
        ("GalReceiverService : MSG_REQ_BYEBYE", False),
        ("GalReceiverService : MSG_REQ_BYEBYE (ByeBye)", "proto=aa ev=end why=byebye_unit"),
        ("GalReceiver : AA ping timed out!! [3000]ms has been passed.", "proto=aa ev=end why=ping a=3000"),
        ("GalReceiverService : ==> onDisconnected retry=true errno=-4 session=Wireless", "proto=aa ev=end why=disconnect a=-4 b=1 c=2"),
        ("GalConnectionSession : Wireless << setGpmStatus: 6", "proto=aa ev=status why=gpm a=6 b=2"),
        ("GalConnectionSession : USB << setGpmStatus: 3", "proto=aa ev=status why=gpm a=3 b=1"))]
    v += [D("Foo", CPS + "onSessionCreated()", False, True)]
    return v


def detail_signal_vectors():
    t, h = "TccCarPlay", "hostapd"
    rows = [
        (t, "KeepAlive timed out", "proto=cp ev=transport why=keepalive", True),
        (t, "RTSP request failed", "proto=cp ev=transport why=rtsp", True),
        (t, "socket error 32", "proto=cp ev=transport why=socket", True),
        (t, "[AirPlay] Closing  connection from peer", "proto=cp ev=transport why=closing", True),
        (h, "wlan0: AP-STA-DISCONNECTED peer", "proto=wifi ev=link why=peer_down", True),
        (h, "wlan0: AP-STA-CONNECTED peer", "proto=wifi ev=link why=peer_up", True),
        (h, "wlan0: AP-DISABLED", "proto=wifi ev=ap why=disabled", True),
        (h, "wlan0: AP-ENABLED", "proto=wifi ev=ap why=enabled", True),
        ("WifiService", "android.net.wifi.WIFI_AP_STATE_CHANGED name=TEST-SECRET", "proto=wifi ev=ap why=state_notice", False),
        ("WifiStateMachine", "wlan0: link down", "proto=wifi ev=link why=down", True),
        ("UsbHostManager", "USB device removed TEST-SECRET", "proto=usb ev=bus why=detach", False),
        ("UsbDeviceManager", "reset high-speed USB device number 2", "proto=usb ev=bus why=reset", False),
        ("UsbHostManager", "Added device /dev/bus/usb/001/002", "proto=usb ev=bus why=attach", False),
        ("UsbHostManager", "ordinary TEST-SECRET", False, False),
        ("ActivityManager", "Process com.daudio.app.dipo (pid 400) has died.", "proto=proc ev=exit why=died a=1", True),
        ("ActivityManager", "Process unknown.app (pid 401) has died.", False, True),
        ("CarPlayService", CPS + "onScreenTimeout()", "proto=cp ev=transport why=screen_timeout", True),
        ("CarPlayService", CPS + "onScreenStopped()", "proto=cp ev=screen why=stopped", True),
        ("CarPlayService", CPS + "onScreenStarted()", "proto=cp ev=screen why=started", True),
        (t, "Screen stream timeout - len", "proto=cp ev=transport why=screen_len", True),
        (t, "Screen stream timeout - body", "proto=cp ev=transport why=screen_body", True),
        (t, "### Sender went dead. Stopping.", "proto=cp ev=transport why=screen_dead", True),
        (t, "Keep alive started", "proto=cp ev=transport why=keepalive_start", True),
        (t, "keep alive stopped", "proto=cp ev=transport why=keepalive_stop", True),
        (t, "Idle timeout after 30 seconds with no audio", "proto=cp ev=transport why=idle_audio a=30", True),
        (t, "keep alive failed", "proto=cp ev=transport why=keepalive_failed", True),
        (t, "[AirPlay] Teardown rtsp://x", "proto=cp ev=transport why=peer_teardown", False),
        (h, "wlan0: STA x IEEE 802.11: disconnected due to excessive missing ACKs", "proto=wifi ev=link why=excessive_missing_acks", True),
        (h, "wlan0: STA x IEEE 802.11: disassociated due to inactivity", "proto=wifi ev=link why=sta_inactivity", True),
        (t, "AirPlay session ended: reason=-6753", "proto=cp ev=transport why=session_ended a=-6753", False),
        (t, "### Failure: -6722", "proto=cp ev=transport why=session_died a=6722", False),
        (t, "KeepAlive timed out", False, True),
    ]
    v = [D(tag, msg, sess, stored, absent=("TEST-SECRET",)) for tag, msg, sess, stored in rows]
    v.append(D(t, "KeepAlive timed out", "proto=cp ev=transport why=keepalive", True, dt=61000))
    return v


MEDIA16 = "media v=2 src=2 raw_src=-1 changed=0 active=1 state=3 has_pos=1 dur_ok=1 key_ms=-1 kind=2 why=18 input=0 auto=1 keys=0 titles=12"


def detail_reconnect_vectors():
    o, cp = "DanpungPPOwner", "CarPlay_"
    v = [
        D("DanpungMedia", MEDIA16, "proto=cp ev=media_input why=decision a=2 b=0 c=1 src=2 raw_src=-1", False),
        D("DanpungMedia", MEDIA16.replace("src=2", "src=1", 1) + " dir=2 phone_titles=7",
          "proto=aa ev=media_input why=decision a=2 b=0 c=1 src=1", False),
        D("DanpungMedia", MEDIA16 + " dir=2", False, False),
        D("DanpungMedia", MEDIA16.replace("titles=12", "titles=012"), False, False),
        D("DanpungMedia", MEDIA16 + " dir=2 phone_titles=CANARY", False, False, absent=("CANARY",)),
        D("DanpungMedia", "media v=1 src=1 kind=3 input=1 auto=0", "proto=aa ev=media_input why=classified a=3 b=1 c=0", False),
        D(o, "cp auto arm gen=5", "proto=cp ev=auto why=armed", False),
        D(o, "cp recovery hold screen", "proto=cp ev=auto why=hold_screen", False),
        D(o, "cp recovery hold vehicle audio mode=49", "proto=cp ev=auto why=hold_source a=49", False),
        D(o, "cp recovery hold vehicle audio mode=50", False, False),
        D(o, "cp recovery hold paused", "proto=cp ev=auto why=hold_paused", False),
        D(o, "cp auto enter fallback Z(0) gen=1", "proto=cp ev=auto why=enter", False),
        D(o, "cp auto enter already_fg gen=1", "proto=cp ev=auto why=foreground", False),
        D(o, "cp auto enter blocked gen=1", "proto=cp ev=auto why=enter_blocked", False),
        D(o, "cp auto play sent gen=1 main=1", "proto=cp ev=auto why=play a=1", False),
        D(o, "cp auto play noop_playing gen=1", "proto=cp ev=auto why=playing", False),
        D(o, "cp auto play focus_denied gen=1", "proto=cp ev=auto why=focus_denied", False),
        D(o, "cp auto play teardown gen=1", "proto=cp ev=auto why=play_blocked", False),
        D(o, "free text from owner", False, False),
        D("BTCMService", "<> handleBtcmReceivedEvent::: HFP-ACTION_CONNECTION_STATE_CHANGED - x, N: 2, P:0, R: 1",
          "proto=bt ev=profile why=hfp a=2", True),
        D("BTCMService", "<> handleBtcmReceivedEvent::: A2DP-ACTION_CONNECTION_STATE_CHANGED - x, N: 4, P:0, R: 1", False, True),
        D(cp, DS + "onChangeScreenMode() Screen: ENABLE now", "proto=cp ev=screen why=mode a=1", True),
        D(cp, DS + "onPlayStartCommand() start DipoActivity", "proto=cp ev=screen why=play_command", True),
        D(cp, DS + "requestMusicStart() mIsMusicAudioFocusGained: true", "proto=cp ev=focus why=held a=1", True),
        D(cp, DS + "mMusicAudioFocusListener onAudioFocusChange AudioManager.AUDIOFOCUS_LOSS", "proto=cp ev=focus why=lost", True),
        D("MediaFocusControl", "AudioFocus  requestAudioFocus() from android.media.AudioManager@1 com.daudio.app.dipo.X",
          "proto=av ev=focus why=request a=2", False),
        D("MediaFocusControl", "AudioFocus  abandonAudioFocus() from android.media.AudioManager@1 com.secret.app.Y",
          "proto=av ev=focus why=abandon a=7", False, absent=("com.secret.app",)),
    ]
    v += [D(o, "cp auto arm gen=9", "proto=cp ev=auto why=armed", False, dt=100) for _ in range(23)]
    v += [D(o, "cp auto arm gen=9", False, False, dt=100)]
    return v


CL = "ClusterService"


def detail_hud_vectors():
    return [
        D(CL, "updateClusterWithArtistInfo::mode = DIPO,seconds = 3, title = MidnightRain, artist = StellaVox, user input = true",
          "proto=cp ev=hud_av why=accepted a=1 b=-1 c=-1 w=101.202", False, level="D", absent=("MidnightRain", "StellaVox")),
        D("ClusterManager", "ClusterManager.java(123)::onUpdateClusterInfo - onUpdateClusterInfo::mode = GPM, track = 1, "
          "seconds = 2, isUserInput = false", "proto=aa ev=hud_av why=caller a=0 b=-1 c=-1 w=101.202", False, level="D"),
        D(CL, "updateClusterInfo::mode = USB Audio, current mode = NAVIGATION",
          "proto=stock ev=hud_av why=mode a=-1 b=96 c=-1 m=49 w=101.202", False, level="E"),
        D(CL, "updateClusterInfo()::mode = DIPO, power off(true) or av off(false)", "proto=cp ev=hud_av why=off a=-1 b=1 c=0",
          False, level="W"),
        D(CL, "updateClusterInfo()::with HU_UserInput(0x01)", "proto=av ev=hud_av why=hu_bit a=1", False, level="D"),
        D(CL, "updateFilename::filename is MidnightRain, length is 12", "proto=av ev=hud_av why=tp_clu_begin a=12 b=-1 c=-1",
          False, absent=("MidnightRain",)),
        D(CL, "updateFileNameWithArtist::filename is MidnightRain, length is 5,  artistName is StellaVox, length is 7",
          "proto=av ev=hud_av why=tp_hud_begin a=5 b=202 c=7", False, level="D"),
        D(CL, "x isTPModeValidity y ----> true", "proto=av ev=hud_av why=tp_valid a=1", False),
        D(CL, "sendTPPacket::funcID(TP_HU_HFname_HUD_73) fail", "proto=av ev=hud_av why=tp_err a=73", False),
        D(CL, "Ignore invalid TP Mode(FM1) CurrentMode(DIPO)", "proto=av ev=hud_av why=tp_mode a=2 b=115", False),
        D(CL, "something unrelated MidnightRain", False, False),
        D(CL, "updateClusterInfo::call status(true) / TMU call status(false)", "proto=av ev=hud_av why=call a=-1 b=1 c=0", False,
          level="D"),
        D(CL, "updateFileNameWithArtist::Parameters(MidnightRain) are same as previous data.",
          "proto=av ev=hud_av why=tp_same a=1 b=1", False, level="D", absent=("MidnightRain",)),
        D(CL, "updateFilename::Parameters(x) are same as previous data.", "proto=av ev=hud_av why=tp_same a=1 b=2", False, level="W"),
        D(CL, "updateFileNameWithFolder::sendClearTP() will be called", "proto=av ev=hud_av why=tp_clear a=1 b=1", False),
        D(CL, "updateFilename::sendClearTP() will be called", "proto=av ev=hud_av why=tp_clear a=1 b=2", False, level="E"),
        D(CL, "foo convertString is Zero!!! bar", "proto=av ev=hud_av why=tp_zero a=1", False),
        D(CL, "x PIO / OPIO model doesn't send TP / userInput. y", "proto=av ev=hud_av why=tp_reg a=1", False),
        D(CL, "isTPModeValidity x ----> false", "proto=av ev=hud_av why=tp_invalid a=0", False),
        D(CL, "updateFileNameWithFolder::filename is X, length is 3,  folder is Y, length is 4",
          "proto=av ev=hud_av why=tp_hud_begin a=3 b=203 c=4", False),
        D(CL, "sendILPacket::funcID(9)", "proto=av ev=hud_av why=tp_err a=6", False),
        D(CL, "Cluster protocol is null.", "proto=av ev=hud_av why=tp_err a=-3", False),
        D(CL, "Micom is not initialized!!", "proto=av ev=hud_av why=tp_err a=-4", False),
        D(CL, "sendTPPacket::funcID(TP_OTHER)", "proto=av ev=hud_av why=tp_err a=-2", False),
    ] + [D(CL, f"updateClusterInfo::mode = {mode},seconds = 3, title = X, user input = false",
           f"proto=stock ev=hud_av why=accepted a=0 b=-1 c=-1 m={m}", False, level="D")
         for mode, m in (("BLUETOOTH STREAMING", 54), ("QQ MUSIC", 56), ("MUSIC STREAMING", 130), ("GENIE MUSIC", 131),
                         ("MELON", 132), ("FLO", 133), ("VIBE STREAMING", 134))]


ALSA = "[TccCarPlayAudioTinyALSA] TccCarPlayAudioTinyALSA_ThreadPlayback() "


def detail_pcm_vectors():
    t = "TccCarPlay"
    k = {"pid": 500, "tid": 501}
    v = [
        D(t, ALSA + "Start : Stream Type(101) channels(2)", "proto=cp ev=pcm why=worker_start a=0 b=101 c=1 w=0.1", True, **k),
        D(t, ALSA + ": pcm_write failed retry(0)", "proto=cp ev=audio why=pcm_write a=0 b=101 c=1 w=0.1", True, **k),
        D(t, ALSA + ": pcm_write failed retry(5)", "proto=cp ev=audio why=pcm_write a=-1 b=101 c=1 w=0.1", True, **k),
        D(t, ALSA + ": retry pcm_open(x)... count(3)", "proto=cp ev=audio why=pcm_open_retry a=3 b=101", True, **k),
        D(t, ALSA + ": pcm device open failed(-19)", "proto=cp ev=audio why=pcm_open_fail a=-1 b=101", True, **k),
        D(t, "AudioStreamEventWait() : streamType(101) 20000 usec with 0/0x0", "proto=cp ev=pcm why=wait_usec a=20000 b=101 c=1",
          True, **k),
        D(t, "AudioStreamEventWait() : streamType(102) 20000 usec with -6/0x10", "proto=cp ev=audio why=wait_status a=-6 b=102",
          True, **k),
        D(t, "[AirPlay] Alt: Buffering complete, 120 ms (5760), -3 ticks late", "proto=cp ev=pcm why=alt_late a=-3 b=101", True, **k),
        D("CarPlay_", DS + "--< StartAudio : NaviSound - DIPOALT", "proto=cp ev=pcm why=navi_start a=1 b=101", True, **k),
        D("CarPlayService", CPS + "onAudioStreamStart() : streamType(101) audioType(5) sampleRate(48000)", None, True, **k),
    ]
    v += [D(t, ALSA + ": pcm_write failed retry(0)", False, True, dt=200, **k) for _ in range(4)]
    v += [D(t, ALSA + ": pcm_write failed retry(0)", "proto=cp ev=pcm_sum why=pcm_write a=0 b=101 c=6 w=0.1", True, dt=200, **k)]
    v += [D(t, ALSA + "Stop : Stream Type(101)", "proto=cp ev=pcm why=worker_stop a=0 b=101", True, dt=61000, **k)]
    return v


JIWOO = "Jiwoo" + "Phone"


def detail_privacy_vectors():
    f = "Foo"
    mac = ":".join(("A4", "5E", "60", "C1", "D2", "E3"))
    return [
        D("PhoneProjection", "destinationName = GangnamCanary, distance = 300, turn = 2", None,
          "PhoneProjection: <WITHHELD> distance=300 turn=2", absent=("GangnamCanary",)),
        D("CarPlay_", "[ u ] title = MidnightRain artist = StellaVox", None, False, absent=("MidnightRain",)),
        D("WifiStateMachine", "connect ssid=HomeAP5G", None, "<WITHHELD>", absent=("HomeAP5G",)),
        D(f, "ip 192.168.49.23 ok", None, "<WITHHELD>", absent=("192.168.49.23",)),
        D(f, "addr fe80::a65e:60ff:fec1:d2e3%wlan0 up", None, "<WITHHELD>", absent=("a65e:60ff",)),
        D(f, "global 2001:db8:85a3::8a2e:370:7334 x", None, "<WITHHELD>", absent=("8a2e:370",)),
        D(f, "linkKey=0011 token", None, "Foo     : <WITHHELD>"),
        D(f, "token " + "QWxhZGRpbjpvcGVuIHNlc2FtZQ" * 2, None, "<WITHHELD>"),
        D("iAP2", "msgType 0x4301 payload", None, "<WITHHELD>", level="E"),
        D("iAP2", "< Dump 0x1234 >", None, False, level="E"),
        D("iAP2", "0010:  01 02 03 04", None, False, level="E"),
        D("HfDeviceBTCMSppApi", "Valid byte: 0x01", None, False, level="D"),
        D("HfDeviceBTCMSppApi", "send Valid byte: 0x02", None, True, level="D"),
        D("iAP2", "-----", None, False, level="E"),
        D("ActivityManager", "Displayed com.x/.Y: +500ms", None, False),
        D("ActivityManager", "Start proc com.x for activity: pid=1", None, True),
        D("PhoneProjection", f"getWLDevName = {JIWOO}, devInfo x", None, "getWLDevName = <NAME>, devInfo x", absent=(JIWOO,)),
        D("AAProjection", f"WirelessExplorer : [AA >> PP] Wireless ==> Connecting, name: {JIWOO}", None, "name: <NAME>",
          absent=(JIWOO,)),
        D("BTCMStateMachine", f"<BTCM> Bluetooth Connection is successed to ({JIWOO}, {mac}) from BTCMSM_TYPE_CON_AUTO", None,
          "(<NAME>, <MAC>)", absent=(JIWOO, mac)),
        D("BTCMService", f"<> removeFactoryDevice : device name is {JIWOO}", None, "device name is <NAME>", absent=(JIWOO,)),
        D("BTCMService", f"<> btcmSppConnect ; ({JIWOO})", None, "; (<NAME>)", absent=(JIWOO,)),
        D("LocalBluetoothManager", f"devName = {JIWOO} address", None, "devName = <NAME> address", absent=(JIWOO,)),
        D("CarPlay_", f"showConnectedOSD deviceName : {JIWOO}", None, "deviceName : <NAME>", absent=(JIWOO,)),
        D("TccCarPlay", f"AirPlay session started: From={JIWOO} D=0x1234567890AB", None, "rom=<NAME> D=0x<ID>",
          absent=(JIWOO,)),
        D("Iap2Service", f"mDeviceName {JIWOO}", None, "mDeviceName <NAME>", absent=(JIWOO,)),
        D("dnsmasq", f"lease_set_hostname {JIWOO}, x", None, "lease_set_hostname <NAME>, x", absent=(JIWOO,)),
        D(f, f"dev {mac} up", None, "dev <MAC> up", absent=(mac,)),
        D(f, "dev " + mac.replace(":", "_"), None, "dev <MAC>"),
        D(f, "partial AB:C*:**:**:**:EF", None, "<MAC>"),
        D(f, "name Gala*** here", None, "name <NAME> here"),
        D(f, "key 0123456789abcdef0123", None, "key <HEX>"),
        D(f, "id 0x1234567890ab", None, "id 0x<ID>"),
        D(f, "num 1234567890 end", None, "num <NUM> end"),
        D(f, "dial=(010-5555-0101)", None, "<WITHHELD>", absent=("010-5555",)),
        D(f, "dial=+82-10-5555-0102", None, "<WITHHELD>", absent=("5555-0102",)),
        D(f, "dial=+1-202-555-0103", None, "<WITHHELD>", absent=("555-0103",)),
        D(f, "peer-010-5555-0104-more", None, "<WITHHELD>", absent=("5555-0104",)),
        D(f, "callback-+33-1-23-45-67-89---done", None, "<WITHHELD>", absent=("23-45-67-89",)),
        D(f, "010-5555-0105-", None, "<WITHHELD>", absent=("5555-0105",)),
        D(f, "x" * 460 + " [TEST851CGLU177332]", None, "<WITHHELD>", absent=("TEST851",)),
        D(f, "id=Z2345678923456789", None, "<WITHHELD>", absent=("Z234567892",)),
        D(f, "id=ABCDEFGHJKLMNPRST", None, "id=ABCDEFGHJKLMNPRST"),
        D(f, "id=12345678901234567", None, "id=<HEX>"),
        D(f, "uuid=12345678-1234-1234-1234-abc123de123f", None, "uuid=12345678-1234-1234-1234-abc123de123f"),
        D(f, "uuid=abcd0012-3456-7812-ff00-abc123de123f", None, "uuid=abcd0012-3456-7812-ff00-abc123de123f"),
        D(f, "digest=" + "AB12" * 8, None, "digest=<HEX>"),
        D(f, "TccCarPlayAudioTinyALSA danpung-audio-v2 com.example.getABCDEFGHJ12345678()",
          None, "TccCarPlayAudioTinyALSA danpung-audio-v2 com.example.getABCDEFGHJ12345678()"),
        D(f, "serial: R58N12ABC", None, "serial: <SERIAL>"),
        D(f, "ro.serialno=R58N12ABC", None, "ro.serialno=<SERIAL>"),
        D(f, "long " + "x" * 600, None, True),
        D("DanpungLane", "free text from lane", None, False),
        D("DanpungLane", "aacompact v=1 seq=5 vid=1920x720 reg=1800x1080 surf=1200x720 dpi=240", None,
          "DanpungLane: aacompact v=1 seq=5"),
        D("DanpungTheme", "cpuisync v=1 seq=0 cmd=19 ui=0 map=0", None, False),
        D("DanpungBt", "skip 2nd bt auto-connect during aa", "proto=bt ev=guard why=fired a=2", False),
        D("DanpungBt", "free text", False, False),
        D("TccCarPlay", "danpung-cp-link v=1 gen=1 ka_prof=2 ka_err=-6753 lp_neg=1 first_end=3 end_err=0 scr_phase=5 "
          "scr_exp=100 scr_got=99 scr_err=-1 grace_try=1 grace_ok=1 grace_fail=0 grace_cancel=0 dt_scr_end_ms=-1 dt_rtsp_ms=12 "
          "dt_aud_ms=34 dt_scr_ms=56", "proto=cp ev=link why=summary a=0 b=0 c=0 v=1 gen=1", False),
        D("CarPlayService", CPS + "onSessionStarted() : transportType(1)", "proto=cp ev=start", True, pid=300, tid=301),
        D("TccCarPlay", "danpung-nav-audio v=1 mode=2 hz=16000 ch=1 rebuf=0 grace=5", "proto=cp ev=navaudio why=summary",
          True, pid=300, tid=302),
    ]


def detail_groups():
    return {"sessions": detail_session_vectors(), "signals": detail_signal_vectors(),
            "reconnect": detail_reconnect_vectors(), "hud": detail_hud_vectors(), "pcm": detail_pcm_vectors(),
            "privacy": detail_privacy_vectors()}


def rows_by_stamp(data):
    out = {}
    for row in data.decode("latin-1").splitlines():
        out.setdefault(row[:18], []).append(row)
    return out


def check_detail_expectations(metas, files):
    sess = {}
    detail = {}
    for name, data in files.items():
        base = name.rsplit("/", 1)[-1]
        if base.startswith("sessions.txt"):
            for k, rows in rows_by_stamp(data).items():
                sess.setdefault(k, []).extend(rows)
        elif base.startswith("detail.txt"):
            for k, rows in rows_by_stamp(data).items():
                detail.setdefault(k, []).extend(rows)
    blob = b"\n".join(files.values())
    problems = []
    for stamp, vec in metas:
        srows, drows = sess.get(stamp, []), detail.get(stamp, [])
        bad = []
        want = vec["sess"]
        if want is False and srows:
            bad.append(f"sessions 행 없어야 함: {srows}")
        elif isinstance(want, str) and not any(want in r for r in srows):
            bad.append(f"sessions 기대 {want!r}: {srows}")
        want = vec["stored"]
        if want is False and drows:
            bad.append(f"저장 없어야 함: {drows}")
        elif want is True and not drows:
            bad.append("저장되어야 함")
        elif isinstance(want, str) and not any(want in r for r in drows):
            bad.append(f"저장 기대 {want!r}: {drows}")
        for secret in vec["absent"]:
            if secret.encode("latin-1") in blob:
                bad.append(f"남으면 안 되는 문자열 {secret!r}")
        if bad:
            problems.append(f"{stamp} {vec['tag']}/{vec['level']} {vec['msg'][:100]!r}\n    " + "\n    ".join(bad))
    return problems


def detail_reasons():
    """detailfilter.sh에 문자 그대로 적힌 세션 행 사유: (proto, ev, why) 세 쌍과 `_why=` 값."""
    text = oracle_bytes("detailfilter.sh").decode("latin-1")
    triples = set(re.findall(r"(?:signal_put \S+|reconnect_put \S+|sess_put) ([a-z]\w*) ([a-z]\w*) ([a-z-]\w*|-)", text))
    whys = set(re.findall(r"\b_why=([a-z]\w*)", text))
    return triples, whys


def emit_pairs():
    """logfilter.sh에 문자 그대로 적힌 system_emit 도메인·이벤트 쌍."""
    text = oracle_bytes("logfilter.sh").decode("latin-1")
    return {(int(a), int(b)) for a, b in re.findall(r"system_emit (\d+) (\d+) ", text)}


# ---------------------------------------------------------------------------------------------------------------
# 회전·한도 입력
# ---------------------------------------------------------------------------------------------------------------
def steady(count, start_ms, per_second):
    """per_second 줄마다 1초씩 나아가는 시각 목록."""
    return [stamp_of(start_ms + (i // per_second) * 1000 + (i % per_second)) for i in range(count)]


def nav_rows(count, long=False, start="09:00:00.000"):
    msg = " ".join([f"replay hex={HEX162}"] + [f"hex={HEX162}"] * 10) if long else "dist m=900 seq=1"
    return [tt("DanpungLane", msg, "I", s, 101, 202, pad=False) for s in steady(count, ms_of(start), 50)]


def event_rows(count, start="09:00:00.000"):
    return [tt("DanpungBt", GUARDS[i % 9], "I", s, 101, 202) for i, s in enumerate(steady(count, ms_of(start), 50))]


def exact_session_row(stamp, size=2048):
    """입력과 저장 줄(SAVED)이 모두 정확히 size 바이트인 DanpungLane session 행(단일 공백 머리)."""
    line = f"{stamp} 101 202 I DanpungLane: session"
    while size - len(line) > 200:
        line += " hex=" + HEX162
    rest = size - len(line)
    while rest > 0:
        cost = rest if rest <= 13 else (13 if rest - 13 >= 5 else rest - 5)
        line += " " + ("turn" if cost == 5 else "pid=" + "1" * (cost - 5))
        rest -= cost
    if len(line) != size:
        raise AssertionError(f"정확한 길이를 만들지 못했습니다: {len(line)}")
    return line


def head_first_rows():
    """events-first: 같은 systemevent 서명은 3번까지, 255줄 뒤의 동반 줄 쌍은 통째로 빠지고 다음 단일 줄이 마지막 자리를 얻는다."""
    rows = []
    stamps = iter(steady(600, ms_of("10:00:00.000"), 20))
    for _ in range(6):
        rows.append(tt("CarPlayService", CPS + "onSessionCreated()", "I", next(stamps)))
    for i in range(252):
        rows.append(tt("DanpungBt", GUARDS[i % 9], "I", next(stamps)))
    rows.append(tt("A2dpStateMachine", "Connection state 00:11:22:AA:BB:CC: 0->2", "I", next(stamps)))
    for i in range(10):
        rows.append(tt("DanpungBt", GUARDS[i % 9], "I", next(stamps)))
    return rows


def detail_rows(count, size=None, start="09:00:00.000", per_second=50, tag="Foo"):
    """size가 없으면 약 40바이트의 짧은 줄(줄 수 한도가 먼저), 있으면 '-'로 채운 긴 줄(B64 형태가 아니다)."""
    if size is None:
        return [tt(tag, f"r {i}", "I", s, pad=False) for i, s in enumerate(steady(count, ms_of(start), per_second))]
    pad = max(0, size - 50)
    return [tt(tag, f"ordinary line {i} " + "y-" * (pad // 2), "I", s) for i, s in enumerate(steady(count, ms_of(start), per_second))]


# ---------------------------------------------------------------------------------------------------------------
# 입력 경계 사례
# ---------------------------------------------------------------------------------------------------------------
def edge_input():
    """CR, 길이 한도, 제어 문자, NUL, 0x80 이상 바이트, 탭, 이중 공백, 마지막 줄 개행 없음."""
    st = steady(40, ms_of("11:00:00.000"), 1)
    rows = [
        tt("iAP2", "iAP2ControlSessionHandleMsg msgType=0x5204\r", "E", st[0]),
        tt("iAP2    ", "information reject param 9\r", "E", st[1], pad=False),
        tt("DanpungBt", GUARDS[1] + "\r", "I", st[2]),
        exact_session_row(st[3], 2048),
        exact_session_row(st[4], 2049),
        exact_session_row(st[5], 2045) + " \xc3\xa9",
        exact_session_row(st[6], 2046) + " \xc3\xa9",
        tt("DanpungBt", GUARDS[2] + "\x01", "I", st[7]),
        tt("DanpungBt", "\x1b[31m" + GUARDS[3], "I", st[8]),
        tt("DanpungBt", GUARDS[4] + "\x7f", "I", st[9]),
        tt("DanpungBt", GUARDS[5] + "\x0b", "I", st[10]),
        f"{st[11]}\t101\t202\tI\tDanpungBt: {GUARDS[6]}",
        f"{st[12]}  101  202  I  DanpungBt  :  {GUARDS[7]}",
        tt("DanpungBt", GUARDS[8].replace(" ", "  "), "I", st[13]),
        tt("DanpungBt", GUARDS[0].replace("0x834", "0x8\x0034"), "I", st[14]),
        tt("Foo", "ordinary \x00 nul text", "I", st[15]),
        tt("Foo", "x" * 470 + "\xc3\xa9" * 40, "I", st[16]),
        tt("Foo", "y" * 471 + "\xc3\xa9" * 40, "I", st[17]),
        tt("Foo", "\xff\xfe high bytes \x80\x81", "I", st[18]),
        "",
        "   \t  ",
        tt("Foo", "z" * 100000, "I", st[19]),
        tt("DanpungLane", "dist\tm=300\tseq=1", "I", st[20]),
        tt("DanpungLane", "dist  m=300  seq=1", "I", st[21]),
        f"{st[22]} 101 202 I DanpungBt:{GUARDS[0]}",
        f"{st[23]} 101 202 I DanpungBt: ",
        f"{st[24]} 101 202 I DanpungBt",
        f"{st[25]} 1234567890 202 I DanpungBt: {GUARDS[0]}",
        f"13-01 09:00:00.000 101 202 I DanpungBt: {GUARDS[0]}",
        f"12-01 24:00:00.000 101 202 I DanpungBt: {GUARDS[0]}",
        f"12-01 09:00:00.00 101 202 I DanpungBt: {GUARDS[0]}",
        "\x00\x00\x00",
        tt("TccCarPlay", "keepalive timed out\r", "I", st[26]),
        tt("CarPlay_", "x" * 505 + "ab:cd:ef:01:23:45", "I", st[27]),
    ]
    data = encode(rows)
    tail = tt("DanpungBt", GUARDS[1], "I", st[30]).encode("latin-1")
    return data + tail, data + tail + b"\n\x00\x00"


# ---------------------------------------------------------------------------------------------------------------
# 에폭·건너뛰기 시나리오
# ---------------------------------------------------------------------------------------------------------------
TOKEN = BOOT_ID + ":2:335"


def epoch_line(stamp, token=TOKEN, level="I"):
    return f"{stamp}    55    56 {level} DanpungLogEpoch: {token}"


def skip_input(day_change=False):
    rows = []
    for sec in (1, 3, 5, 5, 5, 5, 7, 9):
        stamp = f"12-01 09:00:{sec:02d}.000"
        rows.append(tt("DanpungBt", GUARDS[sec % 9], "I", stamp))
        rows.append(tt("Foo", f"plain row {sec}", "I", stamp))
    rows.append(epoch_line("12-01 09:00:08.000"))
    if day_change:
        rows.append(tt("DanpungBt", GUARDS[0], "I", "12-02 00:00:01.000"))
        rows.append(tt("DanpungBt", GUARDS[1], "I", "12-02 00:00:02.000"))
    rows.append(tt("DanpungBt", GUARDS[2], "I", "12-01 09:00:10.000"))
    return encode(rows)


def epoch_input(markers=1, day_change=False, wrong=False):
    rows = [tt("DanpungBt", GUARDS[0], "I", "12-01 09:00:01.000"), tt("Foo", "before marker", "I", "12-01 09:00:02.000")]
    if wrong:
        rows += [epoch_line("12-01 09:00:03.000", token="other-token"), epoch_line("12-01 09:00:03.500", level="W")]
    for i in range(markers):
        rows.append(epoch_line(f"12-01 09:00:0{4 + i}.000"))
    rows += [tt("DanpungBt", GUARDS[1], "I", "12-01 09:00:04.500"), tt("Foo", "at floor", "I", "12-01 09:00:05.000"),
             tt("DanpungBt", GUARDS[2], "I", "12-01 09:00:06.000"), tt("Foo", "after floor", "I", "12-01 09:00:07.000")]
    if day_change:
        rows += [tt("DanpungBt", GUARDS[3], "I", "12-02 00:00:01.000"), tt("Foo", "next day", "I", "12-02 00:00:02.000")]
    rows.append(tt("DanpungBt", GUARDS[4], "I", "12-01 09:00:09.000"))
    return encode(rows)


# (이름, SKIP_ARG 등 인자, 벽시계, 입력, 원본 기대 종료 코드)
EPOCH_CASES = [
    ("skip-n", ["12-01 09:00:05.000|2"], "12-01 09:00:10", skip_input(), 0),
    ("skip-0", ["12-01 09:00:05.000|0"], "12-01 09:00:10", skip_input(), 0),
    ("skip-noncanonical", ["12-01 09:00:05.000|x"], "12-01 09:00:10", skip_input(), 0),
    ("skip-badstamp", ["12-01 9:00:05.000|2"], "12-01 09:00:10", skip_input(), 0),
    ("skip-rolled-back", ["12-01 09:00:05.000|2"], "12-01 09:00:01", skip_input(), 0),
    ("skip-other-day-clock", ["12-01 09:00:05.000|2"], "12-02 08:00:00", skip_input(), 0),
    ("skip-reattach", ["12-01 09:00:05.000|2"], "12-02 00:00:05", skip_input(day_change=True), 76),
    ("skip-no-reattach", ["12-01 09:00:05.000|2"], "12-01 09:00:10", skip_input(day_change=True), 0),
    ("epoch-1", ["12-01 09:00:05.000|0", TOKEN, "1"], "12-01 09:00:10", epoch_input(1), 0),
    ("epoch-2", ["12-01 09:00:05.000|0", TOKEN, "2"], "12-01 09:00:10", epoch_input(2), 0),
    ("epoch-2-one-marker", ["12-01 09:00:05.000|0", TOKEN, "2"], "12-01 09:00:10", epoch_input(1), 0),
    ("epoch-wrong-markers", ["12-01 09:00:05.000|0", TOKEN, "1"], "12-01 09:00:10", epoch_input(1, wrong=True), 0),
    ("epoch-rolled-back", ["12-01 09:00:05.000|0", TOKEN, "1"], "12-01 09:00:02", epoch_input(1), 0),
    ("epoch-reattach", ["12-01 09:00:05.000|0", TOKEN, "1"], "12-02 00:00:05", epoch_input(1, day_change=True), 76),
    ("epoch-other-day", ["12-01 09:00:05.000|0", TOKEN, "1"], "12-03 00:00:05", epoch_input(1, day_change=True), 0),
    # 빈 바닥 시각: 바닥 날짜가 비어 첫 줄부터 "다른 날"로 보고, 오늘과 같은 날이면 재부착(76)한다.
    ("epoch-empty-floor", ["", TOKEN, "1"], "12-01 09:00:10", epoch_input(1), 76),
]


# ---------------------------------------------------------------------------------------------------------------
# 퍼즈 생성기(문법 기반, 결정적, 블록 단위 임의 접근)
# ---------------------------------------------------------------------------------------------------------------
BLOCK = 2500


def _canary_catalogue():
    """(종류, 문맥) 마다 고유한 PII 카나리와 그 줄. 실행 시 조립한다(저장소에 실제 형태의 상수를 두지 않는다)."""
    items = []

    def add(kind, canary, tag, msg, level="I"):
        items.append({"kind": kind, "canary": canary, "tag": tag, "msg": msg, "level": level,
                      "stratum": f"canary:{kind}:{len(items)}"})
    n = iter(range(16, 250))

    def mac(sep):
        return sep.join(("A4", "5E", "60", "C1", f"{next(n):02X}", "E3"))
    for sep, kind in ((":", "mac_colon"), ("-", "mac_dash"), ("_", "mac_underscore")):
        c = mac(sep)
        add(kind, c, "Foo", f"peer {c} joined")
        c = mac(sep)
        add(kind, c, "A2dpStateMachine", f"Connection state {c}: 0->2")
        c = mac(sep)
        add(kind, c, "BTCMService", f"<> btcmSppConnect :: device is {c}, vendor id = 76")
        c = mac(sep)
        add(kind, c, "hostapd", f"wlan0: AP-STA-CONNECTED {c}")
    c = "7C:D*:**:**:**:" + f"{next(n):02X}"
    add("mac_partial", c, "BTCMService", f"<> btcmDisconnect::: {c}, true")
    c = "**:**:" + f"{next(n):02X}" + ":9*:**:**"
    add("mac_partial", c, "Foo", f"peer {c} gone")
    for i, (tag, fmt) in enumerate((("Foo", "ip {} ok"), ("dnsmasq", "DHCPACK(wlan0) {} 11:22:33:44:55:66 host"),
                                    ("TccCarPlay", "[HTTPServer] Accepted connection from {}:5123"))):
        c = f"10.{91 + i}.77.{13 + i}"
        add("ipv4", c, tag, fmt.format(c))
    for i, tag in enumerate(("Foo", "TccCarPlay")):
        c = f"fe80::a65e:60ff:fe{40 + i:02x}:d2e3"
        add("ipv6_ll", c, tag, f"addr {c}%wlan0 up")
        c = f"2001:db8:77{i}::8a2e:370:7334"
        add("ipv6_global", c, tag, f"route {c} via x")
    for i, tag in enumerate(("WifiStateMachine", "Foo", "hostapd")):
        c = f"CanaryNet{i:02d}"
        add("ssid", c, tag, f"connect ssid={c} freq=5180")
        c = f"Pw{i:02d}SecretCanary"
        add("psk", c, tag, f"set psk={c} ok")
    for i, tag in enumerate(("Foo", "PhoneProjection", "DanpungLane")):
        c = f"010-{4710 + i}-5678"
        add("phone_dash", c, tag, f"call {c} now")
        c = f"+8210{4720 + i}5678"
        add("phone_intl", c, tag, f"call {c} now")
        c = f"+82-10-{4730 + i}-5678"
        add("phone_intl_dash", c, tag, f"call ({c}) now")
    for i, tag in enumerate(("Foo", "CarPlay_")):
        c = f"TEST851CGLU17{7330 + i}"
        add("vin", c, tag, f"vehicle {c} ok")
    c = "1234567890123" + "4567"
    add("vin_digits", c, "DanpungLane", f"turn seq={c} m=3")
    names = [("PhoneProjection", "getWLDevName = {}, devInfo x"),
             ("AAProjection", "WirelessExplorer : [AA >> PP] Wireless ==> Connecting, name: {}"),
             ("BTCMStateMachine", "<BTCM> Bluetooth Connection is successed to ({}, 11:22:33:44:55:66) from BTCMSM_TYPE_CON_AUTO"),
             ("BTCMService", "<> removeFactoryDevice : device name is {}"),
             ("LocalBluetoothManager", "devName = {} address"),
             ("CarPlay_", "showConnectedOSD deviceName : {}"),
             ("Iap2Service", "mDeviceName {}"),
             ("dnsmasq", "lease_set_hostname {}, x")]
    for i, (tag, fmt) in enumerate(names):
        c = "Jiwoo" + "Phone" + "abcdefghij"[i]
        add("device_name", c, tag, fmt.format(c))
    songs = [("ClusterService", "updateClusterWithArtistInfo::mode = DIPO,seconds = 3, title = {}, artist = {}, user input = true", "D"),
             ("ClusterService", "updateFileNameWithArtist::filename is {}, length is 5,  artistName is {}, length is 7", "D"),
             ("CarPlay_", "[ u ] title = {} artist = {}", "I"),
             ("AAProjection", "MediaSession : metadata title={} artist={}", "I")]
    for i, (tag, fmt, level) in enumerate(songs):
        t, a = "MidnightRain" + "pqrs"[i], "StellaVox" + "pqrs"[i]
        add("song_title", t, tag, fmt.format(t, a), level)
        items[-1]["also"] = a
    roads = [("PhoneProjection", "destinationName = {}, distance = 300"), ("CarPlay_", "[ u ] crossRoadName = {} turn = 2"),
             ("DanpungLane", "turn road={} sig=-"), ("PhoneProjection", "afterManeuverRoadName = {}, mDirection = 3")]
    for i, (tag, fmt) in enumerate(roads):
        c = "Teheranro" + "wxyz"[i]
        add("road", c, tag, fmt.format(c))
    for i, tag in enumerate(("Foo", "iAP2")):
        c = ("Q2FuYXJ5" * 6)[: 40 + i] + f"Zz{i}"
        add("b64", c, tag, f"token {c} end", "E" if tag == "iAP2" else "I")
    add("msg4301", "Blob4301x01", "iAP2", "send msgType=0x4301 Blob4301x01", "E")
    add("msg4301", "Blob17153x02", "iAP2", "recv msgType 17153 Blob17153x02", "E")
    add("link_key", "LinkCanary77", "Foo", "linkKey=LinkCanary77")
    return items


CANARIES = _canary_catalogue()


def _fuzz_strata():
    """(층 이름, 함수(rng, stamp, pid, tid) -> 줄)."""
    strata = []
    for name, vecs in basic_groups().items():
        if name.startswith("tables"):
            continue
        strata.append((f"basic:{name}", lambda r, s, p, t, v=vecs: _vec_line(r.choice(v), s, p, t)))
    for name, vecs in detail_groups().items():
        strata.append((f"detail:{name}", lambda r, s, p, t, v=vecs: _vec_line(r.choice(v), s, p, t)))
    for table, tag, fmt, fixed in ROUTES:
        fields = TABLES[table]

        def valid(r, s, p, t, fields=fields, tag=tag, fmt=fmt, fixed=fixed):
            return tt(tag, fmt(table_body(fields, table_values(r)["rnd"], fixed))[0], r.choice("VDIWEF"), s, p, t)

        def bad(r, s, p, t, fields=fields, tag=tag, fmt=fmt, fixed=fixed):
            body = mutate_body(fields, fixed, r.choice(TABLE_MUTATIONS), r.randrange(64))
            return tt(tag, fmt(body)[0], "I", s, p, t)
        strata.append((f"table:{table}:{tag}:{fixed}", valid))
        strata.append((f"mutant:{table}:{tag}:{fixed}", bad))
    for item in CANARIES:
        strata.append((item["stratum"], lambda r, s, p, t, i=item: tt(i["tag"], i["msg"], i["level"], s, p, t)))
    noise_tags = ("Foo", "ActivityManager", "AndroidRuntime", "CarPlay_", "TccCarPlay", "iAP2", "AAProjection", "DanpungLane",
                  "PhoneProjection", "BTCMService", "hostapd", "WifiService", "UsbHostManager", "GalReceiver", "MicomAudioManager")
    words = ("title", "artist", "serial", "session", "teardown", "keepalive", "timeout", "rtsp", "socket", "has", "died", "ByeBye",
             "onSessionFinalized()", "x=1", "m=200", "pid=12", "src=aa", "navdiag", "0x1d02", "AP-STA-CONNECTED", "link", "down",
             "Gala***", "<NAME>", "=", ":", "-1", "007", "2147483648", "\t", "  ", "[ DipoService ]", "[ CarPlayService ]")
    strata.append(("noise:words", lambda r, s, p, t: tt(r.choice(noise_tags), " ".join(r.choice(words) for _ in range(r.randint(0, 12))),
                                                        r.choice("VDIWEFS"), s, p, t)))
    strata.append(("noise:bytes", lambda r, s, p, t: tt(r.choice(noise_tags), "".join(chr(r.randrange(256)) for _ in range(r.randint(0, 80))).replace("\n", " "), "I", s, p, t)))
    strata.append(("noise:long", lambda r, s, p, t: tt(r.choice(noise_tags), "w" * r.choice((470, 480, 500, 2000, 2010, 2020, 2100, 5000)), "I", s, p, t)))
    strata.append(("noise:shape", lambda r, s, p, t: r.choice((
        f"{s} {p} {t} I", "", " ", f"{s[:5]}  {s[6:]} {p} {t} I Foo: x", f"99-99 {s[6:]} {p} {t} I DanpungBt: {GUARDS[0]}",
        f"{s} {p} {t} I DanpungLogEpoch: {TOKEN}", f"{s} x y I DanpungBt: {GUARDS[1]}", "--------- beginning of /dev/log/main"))))
    return strata


def _vec_line(vec, stamp, pid, tid):
    return tt(vec["tag"], vec["msg"], vec["level"], stamp, vec.get("pid", pid), vec.get("tid", tid))


LINE_MUTATIONS = ("tab", "double", "cr", "ctrl", "trail", "nul", "high", "oversize", "exact2048", "level", "nocolon",
                  "stamp", "truncate", "lead0pid")


def mutate_line(r, line, kind):
    if kind == "tab":
        return line.replace(" ", "\t", r.randint(1, 4))
    if kind == "double":
        i = r.randrange(len(line) + 1)
        return line[:i] + "  " + line[i:]
    if kind == "cr":
        return line + "\r"
    if kind == "ctrl":
        i = r.randrange(len(line) + 1)
        return line[:i] + chr(r.choice((1, 8, 11, 12, 27, 31, 127))) + line[i:]
    if kind == "trail":
        return line + " " * r.randint(1, 3)
    if kind == "nul":
        i = r.randrange(len(line) + 1)
        return line[:i] + "\x00" + line[i:]
    if kind == "high":
        return line + " \xc3\xa9\xea\xb0\x80" * r.randint(1, 3)
    if kind == "oversize":
        return line + " " + "o" * max(0, 2049 - len(line) + r.randint(0, 3))
    if kind == "exact2048":
        return (line + " " + "e" * 2048)[:2048]
    if kind == "level":
        return line[:30] + line[30:].replace(" I ", " X ", 1)
    if kind == "nocolon":
        return line.replace(": ", " ", 1)
    if kind == "stamp":
        return r.choice(("1", "2", "3")) + line[1:]
    if kind == "truncate":
        return line[: r.randrange(len(line) + 1)]
    return line.replace(" 101 ", " 0101 ", 1)


class Fuzz:
    """seed와 줄 번호만으로 줄이 정해진다. 블록마다 앞부분에서 모든 층을 한 번씩 섞어 낸다."""

    PIDS = ((101, 202), (300, 301), (300, 302), (300, 303), (500, 501), (1234, 1240))

    def __init__(self, seed):
        self.seed = seed
        self.strata = _fuzz_strata()
        if len(self.strata) > BLOCK // 2:
            raise AssertionError("층이 블록보다 많습니다")

    def block(self, b):
        r = random.Random(f"{self.seed}:{b}")
        order = list(range(len(self.strata)))
        r.shuffle(order)
        burst = is_burst(b)
        base = ms_of("08:00:00.000") + b * (BLOCK * 25 + 1000)
        out = []
        for j in range(BLOCK):
            idx = order[j] if j < len(order) else r.randrange(len(self.strata))
            name, fn = self.strata[idx]
            ms = base + (j if burst else j * 25)
            pid, tid = r.choice(self.PIDS)
            line = fn(r, stamp_of(ms), pid, tid)
            if not name.startswith("canary:") and r.random() < 0.12:
                line = mutate_line(r, line, r.choice(LINE_MUTATIONS))
            out.append((name, line.replace("\n", " ")))
        return out

    def lines(self, start, count):
        out = []
        b = start // BLOCK
        skip = start % BLOCK
        while len(out) < count:
            rows = self.block(b)[skip:]
            out.extend(rows[: count - len(out)])
            b += 1
            skip = 0
        return out


def leak_scan(files, canaries=CANARIES):
    """출력 파일(이름→바이트)에서 카나리 문자열이 나온 (카나리, 파일) 목록."""
    hits = []
    for item in canaries:
        needles = [item["canary"]] + ([item["also"]] if "also" in item else [])
        for needle in needles:
            raw = needle.encode("latin-1")
            for name, data in files.items():
                if raw in data:
                    hits.append((needle, item["kind"], item["tag"], name))
    return hits


# ---------------------------------------------------------------------------------------------------------------
# 회전·한도 사례(원본 자체 점검과 동등성 시험이 함께 쓴다)
# ---------------------------------------------------------------------------------------------------------------
def _lines_in(files, name):
    return files.get(name, b"").count(b"\n")


def rotation_cases():
    """(이름, 종류, 입력, 원본 점검 함수(stats, files) -> 실패 문자열 목록)."""
    seg = "seg/s000001/"

    def nav_lines(st, f):
        return [] if st["nav_rotations"] == "1" and _lines_in(f, seg + "navlog.txt.1") == 16384 else [f"nav {st['nav_rotations']}"]

    def nav_bytes(st, f):
        ok = int(st["nav_discarded_lines"]) > 0 and seg + "navlog.txt.7" in f and seg + "navlog.txt.8" not in f
        return [] if ok else [f"nav discard {st['nav_discarded_lines']}"]

    def events(st, f):
        ok = int(st["event_discarded_lines"]) > 0 and st["event_first_lines"] == "256" and st["event_first_limit_reached"] == "1"
        return [] if ok else [f"events {st['event_discarded_lines']} {st['event_first_lines']}"]

    def events_bytes(st, f):
        ok = st["event_first_lines"] == "255" and st["event_first_limit_reached"] == "1" and int(st["event_rotations"]) >= 1
        return [] if ok else [f"events-first bytes {st['event_first_lines']} {st['event_rotations']}"]

    def head_pairs(st, f):
        head = f.get(seg + "events-first.txt", b"")
        rows = head.count(b"\n")
        ok = (st["event_first_repeat_dropped"] == "3" and rows == 256 and b"domain=4" not in head
              and b"btdev" not in head and b"domain=4" in f.get(seg + "events.txt", b""))
        return [] if ok else [f"head {st['event_first_repeat_dropped']} {rows}"]

    def hud(st, f):
        return [] if st["hud_budget_dropped_lines"] == "20" else [st["hud_budget_dropped_lines"]]

    def detail_lines(st, f):
        ok = st["rotations"] == "1" and _lines_in(f, seg + "detail.txt.1") == 32768
        return [] if ok else [f"detail rotations {st['rotations']}"]

    def detail_bytes(st, f):
        ok = int(st["rotations"]) >= 8 and int(st["rotated_out_lines"]) > 0 and int(st["cut_lines"]) > 0
        return [] if ok else [f"detail bytes {st['rotations']} {st['rotated_out_lines']}"]

    def buckets(st, f):
        ok = st["rate_dropped"] == "200" and st["rate_dropped_iap2"] == "100"
        return [] if ok else [f"buckets {st['rate_dropped']} {st['rate_dropped_iap2']}"]

    def sessions(st, f):
        ok = _lines_in(f, seg + "sessions.txt.1") == 1024 and _lines_in(f, seg + "sessions.txt") == 76
        return [] if ok else ["sessions"]

    def faults(st, f):
        old, new = f.get("faults/fault-cp-end.txt.1", b""), f.get("faults/fault-cp-end.txt", b"")
        rows = (old + new).splitlines()
        counts = (old.count(b"\n"), new.count(b"\n"))
        ok = counts == (512, 8) and all(len(r) < 128 for r in rows)
        return [] if ok else [f"faults {counts}"]

    hud_rows = [tt("DanpungLane", NAVHEAD + "src=aa hudtrap " + table_body(TABLES["HUDTRAP"], table_values()["lo"], {"path": 1}),
                   "I", stamp_of(ms_of("09:10:00.000") + i * 100)) for i in range(200)]
    bucket_rows = ([tt("Foo", f"ordinary trace {i}", "I", stamp_of(ms_of("09:20:00.000") + i % 1000)) for i in range(3100)]
                   + [tt("iAP2", f"ordinary trace {i}", "E", stamp_of(ms_of("09:20:00.000") + i % 1000)) for i in range(1600)])
    sess_rows = [tt("CarPlayService", CPS + "onSessionCreated()", "I", s) for s in steady(1100, ms_of("09:30:00.000"), 20)]
    fault_rows = [tt("CarPlayService", CPS + "onSessionFinalized()", "I", s) for s in steady(520, ms_of("09:40:00.000"), 20)]
    return [
        ("nav-lines", "basic", encode(nav_rows(16384 + 40)), nav_lines),
        ("nav-bytes", "basic", encode(nav_rows(9600, long=True)), nav_bytes),
        ("events", "basic", encode(event_rows(9000)), events),
        ("events-bytes", "basic", encode([exact_session_row(s) for s in steady(600, ms_of("09:50:00.000"), 20)]), events_bytes),
        ("events-first-pairs", "basic", encode(head_first_rows()), head_pairs),
        ("hud-budget", "basic", encode(hud_rows), hud),
        ("detail-lines", "detail", encode(detail_rows(33000)), detail_lines),
        ("detail-bytes", "detail", encode(detail_rows(34000, size=600)), detail_bytes),
        ("detail-buckets", "detail", encode(bucket_rows), buckets),
        ("sessions", "detail", encode(sess_rows), sessions),
        ("faults", "detail", encode(fault_rows), faults),
    ]


def fuzz_config():
    env = os.environ
    lines = int(env["DANPUNG_DLOGD_FUZZ_LINES"]) if env.get("DANPUNG_DLOGD_FUZZ_LINES") else (1000000 if FULL else 50000)
    return {"lines": lines, "seed": env.get("DANPUNG_DLOGD_FUZZ_SEED", "danpung-dlogd-1"),
            "batches": int(env.get("DANPUNG_DLOGD_FUZZ_BATCHES") or (20 if FULL else 4)),
            "batch_lines": int(env.get("DANPUNG_DLOGD_FUZZ_BATCH_LINES") or (5000 if FULL else BLOCK)),
            "chunk": int(env.get("DANPUNG_DLOGD_FUZZ_CHUNK") or 5000)}


def is_burst(block):
    """버스트 블록: 2,500줄을 2.5초에 몰아 토큰 버킷·초당 한도를 소진시킨다."""
    return block % 7 == 3


def batch_offsets(cfg):
    """고르게 흩어진 표본 위치. 간격이 7의 배수와 겹쳐 버스트 블록을 놓치지 않도록 하나는 버스트에 둔다."""
    span = max(0, cfg["lines"] - cfg["batch_lines"])
    count = cfg["batches"]
    offsets = sorted({(k * span // max(1, count - 1)) // BLOCK * BLOCK for k in range(count)})
    burst = 3 * BLOCK
    if not any(is_burst(o // BLOCK) for o in offsets) and burst + cfg["batch_lines"] <= cfg["lines"]:
        offsets[min(1, len(offsets) - 1)] = burst
    return sorted(set(offsets))


def report(title, rows):
    width = max(len(k) for k, _ in rows)
    print(f"\n[{title}]", file=sys.stderr)
    for key, value in rows:
        print(f"  {key:<{width}}  {value}", file=sys.stderr)


def r3_targeted_snapshot(kind, name, lines, metas, files):
    """r2 고정 원본의 출력에 r3 명세로 추가된 행만 합성한다. 나머지 파일·필드도 전부 비교한다."""
    base="seg/s000001/"
    def update_stats(filename, changes):
        path=base+filename
        parts=files[path].decode("latin-1").splitlines(keepends=True)
        for index,part in enumerate(parts):
            key=part.partition("=")[0]
            if key in changes:
                parts[index]=f"{key}={changes.pop(key)}\n"
        if changes:
            raise AssertionError(f"기존 통계 키 누락 {changes}")
        files[path]="".join(parts).encode("latin-1")
    if kind=="basic":
        if name=="display":
            # r2의 독립 고정 스키마 오라클이 승인한 실제 aacompact 행을 복제한다.
            copies=[row for row in files[base+"events.txt"].splitlines(keepends=True)
                    if b"DanpungLane: aacompact v=1 " in row]
            assert copies and not files[base+"navlog.txt"]
            files[base+"navlog.txt"]=b"".join(copies)
            update_stats("filter.stats", {
                **{f"nav_{label}_lines":len(copies) for label in ("accepted","retained")},
                **{f"nav_{label}_bytes":sum(map(len,copies)) for label in ("accepted","retained")},
                "nav_first_retained":copies[0][:18].decode(),"nav_last_retained":copies[-1][:18].decode()})
            return
        media_v3_added = []
        for line, (stamp, vec) in zip(lines, metas, strict=True):
            msg = vec["msg"]
            if vec["tag"] == "DanpungMedia" and vec["level"] == "I" and msg.startswith("media v=3 "):
                if "  " in msg or "\t" in msg or msg.endswith(" "):
                    continue
                spec = list(TABLES["MEDIA"])
                if " dir=" in msg and " phone_titles=" in msg:
                    spec = list(TABLES["MEDIA_DIR"])
                spec[0] = ("v", 3, 3)
                toks = msg[len("media "):].split(" ")
                if len(toks) == len(spec):
                    ok = True
                    for tok, (k, lo, hi) in zip(toks, spec):
                        if not tok.startswith(k + "="):
                            ok = False
                            break
                        raw_v = tok[len(k) + 1:]
                        d = raw_v[1:] if raw_v.startswith("-") else raw_v
                        if not d.isdigit() or raw_v == "-0" or (len(d) > 1 and d.startswith("0")):
                            ok = False
                            break
                        if not (lo <= int(raw_v) <= hi):
                            ok = False
                            break
                    if ok:
                        pid = vec.get("pid", 101)
                        tid = vec.get("tid", 202)
                        media_v3_added.append(f"{stamp} {pid} {tid} I DanpungMedia: {msg}\n".encode("latin-1"))
        if media_v3_added:
            ev_rows = sorted(files[base+"events.txt"].splitlines(keepends=True) + media_v3_added, key=lambda r: r[:18])
            ef_rows = sorted(files[base+"events-first.txt"].splitlines(keepends=True) + media_v3_added, key=lambda r: r[:18])
            files[base+"events.txt"] = b"".join(ev_rows)
            files[base+"events-first.txt"] = b"".join(ef_rows)
            st = stats_of(files[base+"filter.stats"])
            added_bytes = sum(map(len, media_v3_added))
            added_n = len(media_v3_added)
            last_ev = ev_rows[-1][:18].decode()
            last_ef = ef_rows[-1][:18].decode()
            update_stats("filter.stats", {
                "accepted_lines": int(st["accepted_lines"]) + added_n,
                "rejected_lines": int(st["rejected_lines"]) - added_n,
                "last_stamp": max(st["last_stamp"], last_ev) if st["last_stamp"] != "none" else last_ev,
                "event_accepted_lines": int(st["event_accepted_lines"]) + added_n,
                "event_accepted_bytes": int(st["event_accepted_bytes"]) + added_bytes,
                "event_retained_lines": int(st["event_retained_lines"]) + added_n,
                "event_retained_bytes": int(st["event_retained_bytes"]) + added_bytes,
                "event_last_retained": max(st["event_last_retained"], last_ev) if st["event_last_retained"] != "none" else last_ev,
                "event_first_lines": len(ef_rows),
                "event_first_bytes": sum(map(len, ef_rows)),
                "event_first_last": last_ef,
                "rejected_tag_other": int(st["rejected_tag_other"]) - added_n,
            })
            if base + "live.kv" in files:
                kv = stats_of(files[base + "live.kv"])
                # live.kv에는 accepted만 있다. CP 요약으로 새로 생긴 파일에도 같은 r3 증분을 적용한다.
                changes = {"accepted": int(kv["accepted"]) + added_n}
                if "rejected" in kv:
                    changes["rejected"] = int(kv["rejected"]) - added_n
                update_stats("live.kv", changes)
        return
    owners={
        "cp auto arm gen=5":(0,1), "cp auto arm gen=9":(0,1),
        "cp recovery hold screen":(1,1), "cp recovery hold vehicle audio mode=49":(2,2),
        "cp recovery hold vehicle audio mode=50":(2,2), "cp recovery hold paused":(2,1),
        "cp auto enter fallback Z(0) gen=1":(1,2), "cp auto enter already_fg gen=1":(1,3),
        "cp auto enter blocked gen=1":(1,4), "cp auto play sent gen=1 main=1":(2,3),
        "cp auto play noop_playing gen=1":(2,5), "cp auto play focus_denied gen=1":(2,4),
        "cp auto play teardown gen=1":(2,6)}
    bodies={
        "[AirPlay] Teardown rtsp://x":"cp transport peer_teardown",
        "AirPlay session ended: reason=-6753":"cp transport session_ended err=-6753",
        "### Failure: -6722":"cp transport session_died err=6722",
        "free text from owner":"<WITHHELD>", "free text from lane":"<WITHHELD>",
        **{msg:f"cpauto v=1 op={op} why={why}" for msg,(op,why) in owners.items()}}
    rows=files[base+"detail.txt"].splitlines(keepends=True)
    added=[]
    shape=0
    withheld_extra=0
    uuid_stamps=set()
    for line,(stamp,vec) in zip(lines, metas, strict=True):
        msg=vec["msg"]
        if msg.startswith("uuid="):
            uuid_stamps.add(stamp.encode("latin-1"))
            added.append((stamp+" <WITHHELD>\n").encode("latin-1"))
            withheld_extra+=1
            continue
        body=bodies.get(msg)
        if vec["tag"] == "DanpungMedia" and msg.startswith("media v=2 ") and vec["sess"]:
            body = msg  # r2's numeric media session summary already admitted the complete row.
        if vec["tag"]=="TccCarPlay" and msg.startswith("danpung-cp-link ") and vec["sess"]:
            body=msg
        if body is None:
            continue
        if msg=="free text from lane":
            shape+=1
        header=line.split(": ",1)[0]
        added.append((header+": "+body+"\n").encode("latin-1"))
    if added:
        rows=[r for r in rows if r[:18] not in uuid_stamps]
        rows=sorted(rows+added,key=lambda row:row[:18])
        files[base+"detail.txt"]=b"".join(rows)
        stats=stats_of(files[base+"detail.stats"])
        size=sum(map(len,rows))
        update_stats("detail.stats",dict(stored_lines=len(rows),stored_bytes=size,
                     file_lines=f"{len(rows)} 0 0 0 0 0 0 0",file_bytes=f"{size} 0 0 0 0 0 0 0",
                     first_stamp=rows[0][:18].decode(),last_stamp=rows[-1][:18].decode(),
                     withheld_lines=int(stats["withheld_lines"])+withheld_extra,
                     shape_rejected=int(stats["shape_rejected"])-shape))


# ---------------------------------------------------------------------------------------------------------------
# 시험 기반
# ---------------------------------------------------------------------------------------------------------------
class Harness(unittest.TestCase):
    maxDiff = None

    @classmethod
    def setUpClass(cls):
        mksh = find_mksh()
        if os.name != "posix" or not mksh:
            raise RuntimeError("Linux/WSL의 mksh R43이 필요합니다 (MKSH 또는 ~/.cache/danpung/privacy-mksh-R43/mksh)")
        cls.oracle = OracleEngine(mksh)

    def world(self, **kw):
        tmp = tempfile.TemporaryDirectory(prefix="dlogd-")
        self.addCleanup(tmp.cleanup)
        return World(tmp.name, **kw)

    def oracle_run(self, kind, data, args=(), world_kw=None, setup=None, seg_name="s000001", timeout=900):
        w = self.world(**(world_kw or {}))
        seg = w.seg(seg_name)
        if setup:
            setup(w, seg)
        res = self.oracle.run(w, kind, seg, args, data, timeout=timeout)
        return w, res, snapshot(w)

    _logd_checked = None

    def rust(self):
        engine, error = rust_engine()
        if engine is None:
            self.fail(f"Rust DCore를 준비하지 못했습니다:\n{error}")
        if Harness._logd_checked is None:
            res = engine.raw("logd", "--spec")
            Harness._logd_checked = "" if res.rc == 0 else f"`DCore logd --spec` rc={res.rc} err={res.err[:300]!r}"
        if Harness._logd_checked:
            self.fail(f"DCore에 logd 엔진이 없습니다: {Harness._logd_checked}")
        return engine

    def pair(self, kind, data, args=(), world_kw=None, setup=None, seg_name="s000001", flag_form=False, label="",
             engine=None, seg_arg=None, timeout=900, cwd_log=False, expected=None):
        """같은 세계 두 개에서 원본과 Rust를 실행하고 바이트 동등성을 단언한다."""
        engine = engine or self.rust()
        results = []
        for eng in ((self.oracle if expected else R3Oracle(self.oracle.mksh)), engine):
            w = self.world(**(world_kw or {}))
            if kind == "basic" and isinstance(eng, OracleEngine):
                enable_cp_probe_reference(w)
            seg = w.seg(seg_name)
            if setup:
                setup(w, seg)
            target = seg_arg(w, seg) if seg_arg else seg
            cwd = str(w.log) if cwd_log else None
            res = eng.run(w, kind, target, args, data, timeout=timeout,
                          flag_form=flag_form and eng is engine, cwd=cwd)
            results.append((res, snapshot(w)))
        if expected is not None:
            expected(results[0][1])
        self.assert_parity(label or kind, results[0], results[1])
        return results

    def assert_parity(self, label, oracle, rust):
        (o, of), (r, rf) = oracle, rust
        problems = []
        if o.rc != r.rc:
            problems.append(f"종료 코드 oracle={o.rc} rust={r.rc}")
        if o.out != r.out:
            problems.append(f"stdout oracle={o.out[:200]!r} rust={r.out[:200]!r}")
        # 원본이 stderr를 쓰는 경우는 기록만 하고 Rust는 stdout만 비교한다.
        if not o.err and r.err:
            problems.append(f"Rust stderr={r.err[:400]!r}")
        diff = describe_diff(of, rf)
        if diff:
            problems.append("산출물 차이:\n" + diff)
        if problems:
            self.fail(f"[{label}] 원본과 Rust가 다릅니다\n" + "\n".join(problems))


# ---------------------------------------------------------------------------------------------------------------
# 원본 자체 점검(Rust 없이 실행)
# ---------------------------------------------------------------------------------------------------------------
class OracleSelfCheckTest(Harness):
    def test_canary_scan_precedes_clock_normalization(self):
        world = self.world()
        needle = CANARIES[0]["canary"]
        (world.seg() / "filter.stats").write_bytes(f"filter_utime={needle}\n".encode())
        hits = []
        files = snapshot(world, canary_hits=hits)
        self.assertEqual(files["seg/s000001/filter.stats"], b"filter_utime=*\n")
        self.assertIn((needle, CANARIES[0]["kind"], CANARIES[0]["tag"], "seg/s000001/filter.stats"), hits)

    def test_program_rewrite_is_minimal_and_complete(self):
        w = self.world()
        counts = prepare_program(w.root / "probe", w.root)
        self.assertGreater(counts["logfilter.sh"], 4)
        self.assertGreater(counts["common.sh"], 3)
        for name in SCRIPTS:
            before = oracle_bytes(name).split(b"\n")
            after = (w.root / "probe" / name).read_bytes().split(b"\n")
            self.assertEqual(len(before), len(after), name)
            changed = [a for a, b in zip(before, after) if a != b]
            for row in changed:
                self.assertTrue(re.search(rb"/proc/(uptime|net/tcp6?|sys/kernel/random/boot_id)|LL_ROOT=", row), row)
        self.assertIn(b"/proc/self/stat", (w.root / "probe/logfilter.sh").read_bytes())
        self.assertNotIn(str(w.root).encode() + b"/proc/self", (w.root / "probe/logfilter.sh").read_bytes())

    def test_basic_targeted_vectors_hit_every_classifier(self):
        seen, routes = set(), set()
        for name, vecs in basic_groups().items():
            with self.subTest(group=name):
                lines, metas = lay_out(vecs)
                _, res, files = self.oracle_run("basic", encode(lines))
                self.assertEqual((res.rc, res.out, res.err), (0, b"", b""))
                problems = check_basic_expectations(metas, files)
                self.assertEqual(problems, [], "\n".join(problems[:20]))
                for outs in saved_by_stamp(files).values():
                    for out in outs:
                        m = re.match(r"systemevent v=1 domain=(\d+) event=(\d+) ", out)
                        if m:
                            seen.add((int(m.group(1)), int(m.group(2))))
                routes |= {v["route"] for v in vecs if v.get("route") and v["out"]}
        self.assertEqual(emit_pairs() - seen, set(), "표적 벡터가 닿지 않은 system_emit 쌍")
        self.assertEqual(set(TABLES) - UNROUTED_TABLES - routes, set(), "표적 벡터가 없는 표")

    def test_btdev_numbering_with_fake_am(self):
        rows = [tt("A2dpStateMachine", f"Connection state 00:11:22:AA:BB:{i:02X}: 0->2", "I", stamp_of(ms_of("09:00:00.000") + i * 1000))
                for i in range(18)]
        rows.append(tt("A2dpStateMachine", "Connection state 00-11-22-aa-bb-00: 2->0", "I", "12-01 09:01:00.000"))
        rows.append(tt("ActivityManager", "Start proc com.daudio.app.phoneprojection for service x: pid=77", "I", "12-01 09:01:01.000"))
        rows.append(tt("A2dpStateMachine", "Connection state 00:11:22:AA:BB:00: 0->2", "I", "12-01 09:01:02.000"))
        _, res, files = self.oracle_run("basic", encode(rows), world_kw={"am": 103})
        self.assertEqual(res.rc, 0)
        events = files["seg/s000001/events.txt"].decode()
        # 16개 보관 한도: 17·18번째 MAC은 묻지 않고 src=3, PP 재시작 뒤 같은 MAC은 다시 묻는다.
        self.assertEqual(events.count("btdev v=2 domain=4 event=1 dev=3 src=1"), 18)
        self.assertEqual(events.count("src=3"), 2)
        self.assertIn("12-01 09:01:00.000 101 202 I A2dpStateMachine: btdev v=2 domain=4 event=1 dev=3 src=1", events)
        self.assertEqual(stats_of(files["seg/s000001/filter.stats"])["btdev_ask_count"], "17")

    def test_detail_targeted_vectors(self):
        sessions = b""
        for name, vecs in detail_groups().items():
            with self.subTest(group=name):
                lines, metas = lay_out(vecs)
                _, res, files = self.oracle_run("detail", encode(lines))
                self.assertEqual((res.rc, res.out, res.err), (0, b"", b""))
                problems = check_detail_expectations(metas, files)
                self.assertEqual(problems, [], "\n".join(problems[:20]))
                sessions += b"".join(v for k, v in files.items() if "sessions.txt" in k)
        text = sessions.decode("latin-1")
        triples, whys = detail_reasons()
        self.assertEqual({t for t in triples if f"proto={t[0]} ev={t[1]} why={t[2]} " not in text}, set(),
                         "표적 벡터가 닿지 않은 sessions 사유")
        self.assertEqual({w for w in whys if f" why={w} " not in text}, set(), "표적 벡터가 닿지 않은 _why 값")

    def test_rotation_inputs_reach_every_cap(self):
        for name, kind, data, check in rotation_cases():
            with self.subTest(case=name):
                _, res, files = self.oracle_run(kind, data)
                self.assertEqual((res.rc, res.out, res.err), (0, b"", b""))
                st = stats_of(files["seg/s000001/" + ("filter.stats" if kind == "basic" else "detail.stats")])
                self.assertEqual(check(st, files), [])

    def test_byte_mode_nul_and_edge_contract(self):
        plain, nul_tail = edge_input()
        _, res, files = self.oracle_run("basic", nul_tail)
        self.assertEqual((res.rc, res.out, res.err), (0, b"", b""))
        st = stats_of(files["seg/s000001/filter.stats"])
        events = files["seg/s000001/events.txt"]
        # mksh read는 NUL을 지우고, NUL만 남은 마지막 조각은 줄로 세지 않는다.
        self.assertIn(b"btguard v=1 ev=1", events)
        self.assertEqual(st["input_lines"], str(plain.count(b"\n") + 1))
        # 바이트 단위 길이: 2045 + ' ' + 2바이트 문자 = 2048은 통과, 2049는 oversize.
        self.assertGreaterEqual(int(st["oversized_lines"]), 3)
        self.assertIn(b"12-01 11:00:00.000", events)  # CR로 끝나는 iAP2 줄
        self.assertNotIn(b"12-01 11:00:02.000", events)  # CR로 끝나는 다른 태그 줄은 제어 문자
        _, res, files = self.oracle_run("detail", plain)
        self.assertEqual((res.rc, res.out, res.err), (0, b"", b""))
        detail = files["seg/s000001/detail.txt"]
        self.assertIn(b"\r\n", detail)  # 상세 필터는 CR을 그대로 저장한다.
        self.assertTrue(all(len(row) <= 512 for row in detail.split(b"\n")))

    def test_epoch_and_skip_scenarios(self):
        for name, args, date, data, rc in EPOCH_CASES:
            for kind in ("basic", "detail"):
                with self.subTest(case=name, kind=kind):
                    w, res, files = self.oracle_run(kind, data, args, world_kw={"date": date})
                    self.assertEqual((res.rc, res.out, res.err), (rc, b"", b""))
                    if rc == 76:
                        request = "reattach.request" if kind == "basic" else "reattach.detail"
                        self.assertRegex(files["run/" + request], (BOOT_ID + r" 12-0[12]\n\Z").encode())

    def test_fuzz_generator_is_deterministic_and_stratified(self):
        fuzz = Fuzz("selfcheck")
        self.assertEqual(fuzz.lines(0, 3000), Fuzz("selfcheck").lines(0, 3000))
        self.assertEqual(fuzz.lines(1000, 3000), fuzz.lines(0, 4000)[1000:])
        self.assertNotEqual(fuzz.lines(0, 100), Fuzz("other").lines(0, 100))
        names = {name for name, _ in fuzz.strata}
        self.assertEqual(len(names), len(fuzz.strata))
        for b in (0, 3, 17):
            self.assertEqual({name for name, _ in fuzz.block(b)}, names)
        for cfg in (fuzz_config(), {"lines": 1000000, "batches": 20, "batch_lines": 5000},
                    {"lines": 50000, "batches": 4, "batch_lines": BLOCK}):
            offsets = batch_offsets(cfg)
            self.assertTrue(any(is_burst(o // BLOCK) for o in offsets), offsets)
            self.assertTrue(all(o % BLOCK == 0 and o + cfg["batch_lines"] <= cfg["lines"] for o in offsets), offsets)
        seconds = {m.group(1) for _, line in fuzz.block(3) for m in [re.match(r"12-01 (08:\d\d:\d\d)\.\d{3} ", line)] if m}
        self.assertLessEqual(len(seconds), 4)  # 버스트 블록 2,500줄은 3초 안팎에 몰린다.
        canaries = [c["canary"] for c in CANARIES]
        self.assertEqual(len(canaries), len(set(canaries)))
        self.assertEqual({c["kind"] for c in CANARIES} >= {"mac_colon", "mac_dash", "mac_underscore", "mac_partial", "ipv4",
                                                           "ipv6_ll", "ipv6_global", "ssid", "psk", "phone_dash", "phone_intl",
                                                           "vin", "device_name", "song_title", "road", "b64", "msg4301"}, True)

    def test_oracle_fuzz_samples_and_canary_probe(self):
        cfg = fuzz_config()
        fuzz = Fuzz(cfg["seed"])
        probe = encode([tt(c["tag"], c["msg"], c["level"], stamp_of(ms_of("07:00:00.000") + i * 1000))
                        for i, c in enumerate(CANARIES)])
        leaks = {}
        for kind in ("basic", "detail"):
            _, res, files = self.oracle_run(kind, probe)
            self.assertEqual(res.rc, 0)
            for hit in leak_scan(files):
                leaks.setdefault(hit, "probe")
        for offset in batch_offsets(cfg)[:2]:
            rows = fuzz.lines(offset, cfg["batch_lines"])
            data = encode([line for _, line in rows])
            for kind in ("basic", "detail"):
                _, res, files = self.oracle_run(kind, data)
                self.assertEqual((res.rc, res.out), (0, b""), f"{kind} offset={offset} {res}")
                for hit in leak_scan(files):
                    leaks.setdefault(hit, f"batch@{offset}")
        report("원본 카나리 노출", [(f"{c} ({k}, {t})", f"{f} [{src}]") for (c, k, t, f), src in sorted(leaks.items())]
               or [("없음", "-")])
        report("원본 stderr 사례(이 프로세스 누적)", [(f"{kind} rc={rc}", repr(err)) for kind, rc, err in ORACLE_STDERR[:20]]
               or [("없음", "0건")])
        self.assertEqual(leaks, {})


# ---------------------------------------------------------------------------------------------------------------
# Rust 동등성(Rust가 없으면 실패)
# ---------------------------------------------------------------------------------------------------------------
class RustParityTest(Harness):
    def setUp(self):
        self.engine = self.rust()

    def test_cp_probe_session_reference_parity(self):
        def owner(table, **fields):
            key = "cpsess" if table == "CPSESS2" else "cplayout"
            return tt("DanpungPPOwner", key + " " + table_body(TABLES[table], table_values()["lo"], fields))

        start = owner("CPSESS2", n=4, tr=1, ev=1, why=16)
        stop = owner("CPSESS2", n=4, tr=1, ev=3)
        wired = owner("CPSESS2", n=5, tr=0, ev=1)
        layout = owner("CPLAYOUT2", ev=2, n=4, info=1, edge=2, wmm=320, hmm=120,
                       setup=1, offer=15, en=15, sg=1, sp=1)
        active = tt("DanpungCpLanes", "cpdiag v=1 seq=1 stage=7 " + CPDIAG_STAGES[7].replace("state=-1", "state=1"))
        for events, expected in (
            ([layout, stop], None),
            ([wired], ""),
            ([start, layout, wired], ""),
            ([start, layout.replace(" n=4 ", " n=5 ")], "4;1;-1;-1;-1;0;0;0;1;0"),
            ([start, layout.replace("offer=15", "offer=1")], "4;1;-1;-1;-1;320;120;2;1;0"),
            ([start, layout, active, stop], "4;0;2;15;15;320;120;2;1;1"),
            ([start, layout, stop, active], "4;0;2;15;15;320;120;2;1;0"),
            ([start, layout, active, active.replace("state=1", "state=0")], "4;1;2;15;15;320;120;2;1;2"),
        ):
            with self.subTest(expected=expected, rows=len(events)):
                reference, _ = self.pair("basic", encode(events), label="cp-probe")
                live = reference[1].get("seg/s000001/live.kv")
                if expected is None:
                    self.assertIsNone(live)
                else:
                    self.assertIsNotNone(live)
                    row = "v1;" + expected + ";0;0;0;0;-" if expected else None
                    self.assertEqual(stats_of(live).get("lane.cp_probe"), row)

    def test_cp_parked_probe_uses_received_sets_only(self):
        start = ("cpsess v=2 seq=22 ev=1 n=2 tr=1 up=182100 st=3 why=0 id=1 cr=1 trd=1 rp=1 "
                 "dur=-1 c32=0 c35=0 k32=0 k35=0 sk=-1 sr=0 sy=0 sm=0 kr=0 ka=0 gd=0 ge=-1 ow=-1 sw=-1 hd=1 gn=1")
        layout = ("cplayout v=2 seq=23 ev=1 n=2 info=1 vspi=14467 panels=2 area=1 edge=2 w=1920 h=720 "
                  "wmm=320 hmm=120 disp=2 tgate=1 treply=1 theme=1 only=0 il=2 iv=1 ia=0 ifst=0 setup=1 "
                  "offer=15 en=15 sg=1 sp=1 sb=3 lt=1 ls=1 lg=1 lw=1 lo=15 tx=-1 streams=8 s0=0 s1=0 s2=11 s3=0")
        active = "cpdiag v=1 seq=1 stage=18 active=1 item2=1"
        raw = "cpdiag v=1 seq=2 stage=16 recv=1 lanes=2 off=0 good=0 pref=3 marked=3 overlap=0 ok=1"
        rows = [tt("DanpungPPOwner", msg) for msg in (start, layout)]
        for extra, suffix in [
            ([active + " name=invalid", active.replace("item2=1", "item2=2")], "0;0;0;0;0;-"),
            ([active], "1;1;0;0;0;-"),
            ([active, raw], "1;1;1;0;2;22"),
            ([active, raw.replace("good=0 pref=3", "good=1 pref=2")], "1;1;1;1;1;12"),
        ]:
            with self.subTest(expected=suffix):
                world = self.world()
                seg = world.seg()
                data = encode(rows + [tt("DanpungCpLanes", msg) for msg in extra])
                res = self.engine.run(world, "basic", seg, (), data)
                self.assertEqual((res.rc, res.err), (0, b""))
                self.assertIn("lane.cp_probe=v1;2;1;2;15;15;320;120;2;0;" + suffix,
                              (seg / "live.kv").read_text().splitlines())

    def test_lane_origin_masks_only(self):
        wire = "cpdiag v=1 seq=1 stage=16 recv=1 lanes=2 off=0 good=1 pref=2 marked=3 overlap=3 ok=1"
        vs = "cpdiag v=1 seq=2 stage=17 shape=4 lanes=2 off=0 good=1 pref=2"
        invalid = [wire.replace("good=1", "good=256"), wire.replace("lanes=2", "lanes=9"),
                   vs + " text=extra", vs.replace("shape=4", "shape=5")]
        data = encode([tt("DanpungCpLanes", msg) for msg in [wire, vs, *invalid]])
        for mode, file in [("basic", "navlog.txt"), ("detail", "detail.txt")]:
            world = self.world()
            segment = world.seg()
            result = self.engine.run(world, mode, segment, (), data)
            self.assertEqual((result.rc, result.err), (0, b""))
            output = (segment / file).read_bytes()
            for msg in (wire, vs):
                self.assertIn(msg.encode(), output)
            for msg in invalid:
                self.assertNotIn(msg.encode(), output)

    def test_collect_retains_closed_detail_bytes_and_gzip_policy(self):
        from tests.core.test_storage_export import StorageExportTest

        world = self.world()
        seg = world.seg()
        row = "cpuisync v=1 seq=4 cmd=19 ui=99 map=-1"
        result = self.engine.run(world, "detail", seg, data=encode([tt("DanpungTheme", row)]))
        self.assertEqual((result.rc, result.err), (0, b""))
        expected = (seg / "detail.txt").read_bytes()
        self.assertIn(row.encode(), expected)

        fixture = StorageExportTest()
        fixture.binary = self.engine.exe
        self.addCleanup(fixture.doCleanups)
        fixture.setUp()
        self.addCleanup(fixture.tearDown)
        target = fixture.nemesis / "danpung-log/seg/s000001"
        target.mkdir(parents=True)
        (target / "detail.txt").write_bytes(expected)
        compressed = gzip.compress(expected, mtime=0)
        (target / "detail.txt.1.gz").write_bytes(compressed)
        (target / "detail.txt.2.gz").write_bytes(compressed[:-5])
        member = fixture.collect(1) / "seg/s000001"
        self.assertEqual((member / "detail.txt").read_bytes(), expected)
        self.assertEqual(gzip.decompress((member / "detail.txt.1.gz").read_bytes()), expected)
        self.assertEqual(gzip.decompress((member / "detail.txt.2.gz").read_bytes()), b"<WITHHELD>\n")

    def test_typed_header_and_identifier_boundaries(self):
        """구조화한 값과 손상된 헤더를 분리하고 식별자 경계를 보존한다."""
        fields = table_body(TABLES["MEDIA"], table_values()["lo"], {"v": 2, "src": 1, "key_ms": 42})
        media = "media " + fields
        controls = [1, 3, 8, 11, 12, 14, 18, 27, 31, 127]
        lines = [tt("DanpungMedia", media, pid="2" + chr(c) + "1", tid=4) for c in controls]
        lines.extend([tt("DanpungMedia", media),
                      tt("Foo", "uuid=ab\fcd0012-3456-7812-ff00-abc123de123f"),
                      tt("Foo", "aabbCCddeE09"), tt("Foo", "1aabbCCddeE09"),
                      tt("Foo", "0_0aabbCCddeE09"), tt("Foo", "123456789012")])
        body = "aacompact v=1 seq=6 vid=800x465 reg=800x465 surf=800x465 dpi=160"
        prefixed = "2026-12-01 09:00:00.000 t=1700000000000 up=123 src=aa " + body
        for tag in ("DanpungLane", "ExtraTag", "Extra  Tag"):
            lines.extend([tt(tag, prefixed), tt(tag, prefixed + " name=private"),
                          tt(tag, prefixed.replace("dpi=160", "dpi=65536"))])
        # 수치와 익명화 결과는 각 엔진에서 따로 확인한다. 양쪽이 같은 행을
        # 누락하거나 함께 원문을 노출해도 바이트 비교만으로 통과하지 못한다.
        for result, files in self.pair("detail", encode(lines), label="typed privacy"):
            self.assertEqual(result.rc, 0)
            base = "seg/s000001/"
            stored = files[base + "detail.txt"]
            self.assertEqual(stored.count(("0 0 I <MASKED>: " + media + "\n").encode("ascii")), len(controls))
            self.assertEqual(files[base + "sessions.txt"].count(b" ev=media_input "), 1)
            self.assertEqual(stored.count(b" <WITHHELD>\n"), 2)
            self.assertNotIn(b"abc123de123f", stored)
            self.assertNotIn(b": aabbCCddeE09", stored)
            self.assertIn(b": 1aabbCCddeE09\n", stored)
            self.assertIn(b": 0_0aabbCCddeE09\n", stored)
            self.assertIn(b"Foo : <NUM>\n", stored)
            self.assertEqual(stored.count((": " + body + "\n").encode("ascii")), 3)
            self.assertNotIn(b"private", stored)
            self.assertNotIn(b"65536", stored)
            stats = stats_of(files[base + "detail.stats"])
            self.assertEqual(stats["shape_rejected"], "6")
            self.assertEqual(stats["stored_lines"], str(len(controls) + 9))

    def test_legacy_compact_header_must_be_valid_before_masking(self):
        # A DEL in the tag was once hidden by the generic prefix sanitizer,
        # letting a damaged row take a slot from a genuine screen observation.
        body = "aacompact v=1 seq=6 vid=800x465 reg=800x465 surf=800x465 dpi=160"
        msg = "2026-12-01 09:00:00.000 t=1700000000000 up=123 src=aa " + body
        # A single 64-character hex token is an identifier, tested separately.
        label = "Panel UI " * 7 + "Z"
        self.assertEqual(len(label), 64)
        valid = [tt("DanpungLane", msg), tt("Extra  Tag", msg), tt(label, msg)]
        damaged = [tt("DanpungLa\x7fne", msg), tt(label + "X", msg),
                   tt("ExtraTag", msg, level="X"), tt("ExtraTag", msg, pid="3\x011")]
        for result, files in self.pair("detail", encode(damaged + valid), label="compact source"):
            self.assertEqual(result.rc, 0)
            detail = files["seg/s000001/detail.txt"]
            self.assertEqual(detail.count((": " + body + "\n").encode("ascii")), len(valid))
            self.assertNotIn(b"<MASKED>", detail)
            stats = stats_of(files["seg/s000001/detail.stats"])
            self.assertEqual(stats["shape_rejected"], str(len(damaged)))
            self.assertEqual(stats["stored_lines"], str(len(valid)))

    def test_r6_wireless_flood_and_lossless_probes(self):
        world = self.world()
        seg = world.seg()
        stamp = "12-01 09:00:00.001"
        rows = [tt(tag, "ordinary radio chatter", "I", stamp)
                for _ in range(90) for tag in ("hostapd", "wpa_supplicant")]
        producers = (
            ("cpdim", 1, "TccCarPlay", "[AirPlay] ### "),
            ("cpinfo_appear", 2, "TccCarPlay", "### "),
            ("cpnight_tx", 1, "cpnight_tx", ""),
            ("cpappear", 2, "DanpungTheme", ""),
            ("cpuisync", 2, "DanpungTheme", ""),
            ("cptheme_neg", 1, "DanpungLane", "src=cp "),
            ("climbridge", 1, "DanpungClimate", ""),
        )
        expected = []
        for name, version, tag, envelope in producers:
            for seq in range(70):
                fields = f"v={version} seq={seq} src=cp state=ready"
                if name == "climbridge":
                    fields = f"v=1 side=dcore stage=hello rc=0 n={seq}"
                body = f"{name} {fields}"
                expected.append(body)
                rows.append(tt(tag, envelope + (fields if tag == name else body), "I", stamp))
            for taint in ("stage=privatecanary", "path=/data/privatecanary", "ssid=1",
                          "peer=00:11:22:33:44:55", "seq=1 seq=2", "v=2", "src=cp free text"):
                rows.append(tt(tag, f"{envelope}{name} v={version} {taint}", "I", stamp))
        rows += [tt("hostapd", "radio failure", "E", stamp),
                 tt("wpa_supplicant", "CTRL-EVENT-CONNECTED", "I", stamp),
                 tt("Iap2Service", "ordinary service marker", "I", stamp),
                 tt("hostapd", "next second", "I", "12-01 09:00:01.001")]
        for mode in ("basic", "detail"):
            result = self.engine.run(world, mode, seg, data=encode(rows))
            self.assertEqual((result.rc, result.err), (0, b""))
        expected = set(expected)
        for file in ("events.txt", "detail.txt"):
            data = (seg / file).read_text()
            bodies = [row.split(": ", 1)[-1] for row in data.splitlines()]
            self.assertEqual(sorted(body for body in bodies if body in expected), sorted(expected))
            self.assertNotIn("privatecanary", data)
            self.assertFalse(any("free text" in b or "ssid=" in b or "seq=1 seq=2" in b for b in bodies))
        detail = (seg / "detail.txt").read_text()
        self.assertEqual(detail.count("ordinary radio chatter"), 10)
        for msg in ("radio failure", "CTRL-EVENT-CONNECTED", "ordinary service marker", "next second"):
            self.assertIn(msg, detail)
        self.assertIn("rate_dropped=170", (seg / "detail.stats").read_text().splitlines())

    def test_r6_dalvik_scope_and_privacy(self):
        world = self.world()
        seg = world.seg()
        kinds = ("VFY:", "Rejecting re-init", "Could not find", "VerifyError", "NoSuchMethod")
        rows = [tt("dalvikvm", f"{kind} {scope}.privatecanary from /data/privatecanary", "W")
                for kind in kinds for scope in ("kr.danpung", "com.ev6.cpwl.DanpungBridge")]
        rows += [tt("dalvikvm", "VFY: at com.unrelated.privatecanary", "W"),
                 tt("dalvikvm", "GC freed kr.danpung.privatecanary", "D")]
        result = self.engine.run(world, "detail", seg, data=encode(rows))
        self.assertEqual((result.rc, result.err), (0, b""))
        saved = (seg / "detail.txt").read_text()
        self.assertEqual(len(saved.splitlines()), len(kinds) * 2)
        self.assertNotIn("privatecanary", saved)
        for kind in kinds:
            for scope in ("kr.danpung", "com.ev6.cpwl.Danpung"):
                self.assertIn(f"dalvikvm: {kind} scope={scope}\n", saved)

    def test_r6_producer_fields_on_host_and_arm(self):
        # DanpungProjectionOwner, d-carplay arm/diag.rs and ui_sync.rs wire output,
        # including session rollover, signed sentinel pairs and appearance tickets.
        probes = [
            ("DanpungPPOwner", "cpdim v=1 seq=1 src=1 dim=-1 illum=-1 raw=-1 pol=0 set=0 eff=-1 skip=1"),
            ("DanpungPPOwner", "cpdim v=1 seq=999999 src=4 dim=255 illum=1 raw=1 pol=2 set=2 eff=1 skip=0"),
            ("DanpungPPOwner", "cptheme_neg v=1 seq=1 sess=0 gate=0 rx4300=0 req_tags=0 tx4301=0 asset=1 setup_of=0 setup_en=0"),
            ("DanpungPPOwner", "cptheme_neg v=1 seq=999999 sess=99999999 gate=1 rx4300=999999 req_tags=2047 tx4301=999999 asset=1 setup_of=15 setup_en=15"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=0 mode=0 root_nm=-1 c_ui=-1/-1 c_map=-1/-1 k_ui=-1/-1 k_map=-1/-1 stock_nm=-10 stock_ad=-1 src=0"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=4294967295 mode=2 root_nm=1 c_ui=1/2 c_map=0/1 k_ui=-1/0 k_map=0/-1 stock_nm=89 stock_ad=99 src=1"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=12 mode=2 root_nm=0 c_ui=0/1 c_map=0/2 k_ui=0/1 k_map=0/1 stock_nm=1 stock_ad=-1 src=1 prof=3"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=13 mode=2 root_nm=0 c_ui=0/1 c_map=0/1 k_ui=0/1 k_map=0/1 stock_nm=1 stock_ad=-1 src=1 prof=0 cplug=1"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=14 mode=2 root_nm=0 c_ui=-1/-1 c_map=-1/-1 k_ui=-1/-1 k_map=-1/-1 stock_nm=1 stock_ad=-1 src=1 prof=5 cplug=0"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=15 mode=0 root_nm=0 c_ui=0/2 c_map=0/2 k_ui=-1/-1 k_map=-1/-1 stock_nm=1 stock_ad=-1 src=1 prof=6"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=16 mode=2 root_nm=1 c_ui=1/2 c_map=1/2 k_ui=-1/-1 k_map=-1/-1 stock_nm=0 stock_ad=-1 src=1 prof=6 cplug=0"),
            ("TccCarPlay", "cpappear v=2 gen=15 why=1 target=1 mode=0 setting=2 serial=3 status=0 http=200"),
            ("TccCarPlay", "cpappear v=2 gen=16 why=1 target=0 mode=1 setting=2 serial=4 status=-6735 http=501"),
            ("DanpungTheme", "projlight v=1 side=1 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=-1 raw=1 out=1 why=3"),
            ("DanpungTheme", "projlight v=1 side=1 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=-1 raw=-1 out=1 why=4"),
            ("DanpungTheme", "projlight v=1 side=1 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=321 raw=1 out=0 why=1"),
            ("DanpungTheme", "projlight v=1 side=2 dim=-1 illum=-1 ui=0 theme=-1 clock=-1 new=-1 sensor=-1 raw=0 out=0 why=0"),
            ("TccCarPlay", "cpnight_tx v=1 gen=4294967295 sess=1 arg=0 rc=-2147483648 mode=2 pol=2"),
            ("TccCarPlay", "cpappear v=2 gen=1 why=1 target=0 mode=0 setting=0 serial=1 status=-6735"),
            ("TccCarPlay", "cpappear v=2 gen=4294967295 why=4 target=3 mode=1 setting=2 serial=67108863 status=2147483647"),
            ("DanpungTheme", "cpuisync v=2 seq=1 dir=0 pkg=0 cmd=-1 ui=-1 map=-1 pref=-1 keys=0 unk=0"),
            ("DanpungTheme", "cpuisync v=2 seq=2 dir=1 pkg=1 cmd=-1 ui=-1 map=-1 pref=-1 keys=0 unk=0"),
            ("DanpungTheme", "cpuisync v=2 seq=3 dir=0 pkg=2 cmd=-1 ui=-1 map=-1 pref=-1 keys=0 unk=0"),
            ("DanpungTheme", "cpuisync v=2 seq=999999 dir=1 pkg=3 cmd=19 ui=1 map=0 pref=2 keys=65535 unk=99"),
        ]
        for stage, rc, ms, count in (("start", 0, 0, 0), ("listeners", -1, 505, 1), ("caps", 0, 506, 10),
                                     ("hello", 0, 507, 46), ("served", 0, 512, 1), ("closed", -1, 4294967296, 2147483647)):
            probes.append(("DanpungClimate", f"climbridge v=1 side=binder stage={stage} rc={rc} ms={ms} n={count}"))
        for stage in ("off", "retry", "waiting", "spawn", "hello"):
            probes.append(("DanpungClimate", f"climbridge v=1 side=dcore stage={stage} rc={-1 if stage == 'retry' else 0} n=4294967295"))
        probes.append(("DanpungClimate", "climbridge v=1 side=dcore ev=hello_ok role=1 why=0"))
        for why in ("no_start", "no_list", "uid", "dup_row", "cmdline", "ppid", "not_zygote", "start_changed"):
            probes.append(("DanpungClimate", f"climbridge v=1 side=dcore ev=reject role=2 why={why}"))
        invalid = [
            ("TccCarPlay", "cpappear v=2 gen=1 why=1 target=0 mode=0 setting=0 serial=67108864 status=0"),
            ("TccCarPlay", "cpappear v=2 serial=1234"),
            ("TccCarPlay", "cpnight_tx v=1 gen=4294967296 sess=1 arg=0 rc=0 mode=1 pol=1"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=7 mode=0 root_nm=1 c_ui=0/3 c_map=0/2 k_ui=1/1 k_map=1/2 stock_nm=0 stock_ad=-1 src=0"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=12 mode=2 root_nm=0 c_ui=0/1 c_map=0/2 k_ui=0/1 k_map=0/1 stock_nm=1 stock_ad=-1 src=1 prof=7"),
            ("TccCarPlay", "cpappear v=2 gen=15 why=1 target=1 mode=0 setting=2 serial=3 status=0 http=600"),
            ("TccCarPlay", "cpinfo_appear v=2 gen=13 mode=2 root_nm=0 c_ui=0/1 c_map=0/1 k_ui=0/1 k_map=0/1 stock_nm=1 stock_ad=-1 src=1 prof=0 cplug=3"),
            ("DanpungTheme", "projlight v=1 side=1 dim=0 illum=0 ui=16 theme=3 clock=1 new=1 sensor=321 raw=1 out=0 why=1 private=1"),
            ("DanpungTheme", "cpuisync v=2 seq=1 serial=1234"),
            ("DanpungClimate", "climbridge v=1 side=binder stage=privatecanary rc=0 ms=123 n=1"),
            ("DanpungClimate", "climbridge v=1 side=dcore ev=reject role=1 why=privatecanary"),
            ("DanpungClimate", "climbridge v=1 backend=bcm_vr"),
            ("DanpungClimate", "climbridge v=1 side=binder stage=served rc=0 ms=123 n=1 who=privatecanary"),
        ]
        engines = [("host", self.engine)]
        if arm := os.environ.get("DANPUNG_DCORE_BIN"):
            qemu = find_qemu()
            self.assertTrue(qemu and Path(arm).is_file(), "configured ARM DCore and qemu are required")
            engines.append(("arm", RustEngine(arm, qemu)))
        data = encode([tt(tag, ("[AirPlay] ### " if tag == "TccCarPlay" else "") + msg)
                       for tag, msg in probes + invalid])
        expected = [f"{tag}: {msg}" for tag, msg in probes]
        for name, engine in engines:
            world = self.world()
            seg = world.seg()
            for mode, filename in (("basic", "events.txt"), ("detail", "detail.txt")):
                with self.subTest(engine=name, mode=mode):
                    result = engine.run(world, mode, seg, data=data)
                    self.assertEqual((result.rc, result.err), (0, b""))
                    saved = (seg / filename).read_text().splitlines()
                    self.assertEqual([line.split(" I ", 1)[1] for line in saved], expected)

    def test_r5_fresh_bond_attach_owner_event(self):
        world = self.world()
        segment = world.seg()
        message = "cp fresh bond attach allowed during aa"
        data = encode([tt("DanpungPPOwner", message)])
        result = self.engine.run(world, "basic", segment, (), data)
        self.assertEqual((result.rc, result.err), (0, b""))
        for name in ("events.txt", "events-first.txt"):
            rows = (segment / name).read_bytes().splitlines()
            self.assertEqual(len(rows), 1, name)
            self.assertTrue(rows[0].endswith(b"DanpungPPOwner: ppowner v=1 event=94"), rows)

    def test_spec_is_deterministic_json(self):
        first, second = self.engine.raw("logd", "--spec"), self.engine.raw("logd", "--spec")
        self.assertEqual((first.rc, first.err), (0, b""))
        self.assertTrue(first.out.strip(), "`DCore logd --spec`가 아무것도 출력하지 않았습니다")
        self.assertEqual(first.out, second.out)
        json.loads(first.out.decode("utf-8"))

    def test_tee_shadow_passes_bytes_through(self):
        plain, nul_tail = edge_input()
        data = nul_tail + bytes(range(256)) + b"\r\n" * 3 + b"tail-without-newline"
        for kind in ("basic", "detail"):
            for shadow in (False, True):
                with self.subTest(kind=kind, shadow_dir=shadow):
                    w = self.world()
                    seg = w.seg()
                    args = ["logd", "tee", "--shadow", kind, "--seg", str(seg)]
                    if shadow:
                        args += ["--shadow-dir", str(w.seg("shadow"))]
                    res = self.engine.raw(*args, data=data, env=w.env(True))
                    self.assertEqual((res.rc, res.err), (0, b""))
                    self.assertEqual(res.out, data)
            world = self.world()
            seg, shadow = world.seg(), world.seg("shadow")
            small = encode([tt("DanpungTheme", "cpuisync v=1 seq=4 cmd=19 ui=99 map=-1")])
            self.assertEqual(self.oracle.run(world, kind, seg, (), small).rc, 0)
            args = ["logd", "tee", "--shadow", kind, "--seg", str(seg), "--shadow-dir", str(shadow)]
            log = seg / ("events.txt" if kind == "basic" else "detail.txt")
            for expected in (0, 1):
                self.assertEqual(self.engine.raw(*args, data=small, env=world.env(True)).out, small)
                self.assertIn(f"line_hash_mismatches={expected}", (shadow / "shadow.summary").read_text().splitlines())
                if expected == 0:
                    with log.open("ab") as dest:
                        dest.write(b"oracle-only\n")

    def test_shadow_prunes_abandoned_work_and_preserves_live_owner(self):
        engines = [self.engine]
        arm, qemu = os.environ.get("DANPUNG_DCORE_BIN"), find_qemu()
        if arm and qemu:
            engines.append(RustEngine(arm, qemu))
        for engine in engines:
            for alias in (False, True):
                with self.subTest(exe=engine.exe, alias=alias):
                    self.check_shadow_cleanup(engine, alias)

    def check_shadow_cleanup(self, engine, alias):
        world = self.world()
        seg = world.seg()
        shadow = world.log / "shadow" / "detail-s000001"
        shadow.mkdir(parents=True)
        args = ["tee", "--shadow", "detail", "--seg", str(seg), "--shadow-dir", str(shadow)]
        command = [*engine.prefix(), "logd"]
        if alias:
            link = world.bin / "DLogd"
            link.symlink_to(Path(engine.exe).resolve())
            command = [engine.qemu, link] if engine.qemu else [link]
        dormant = shadow / "work-2147483647"
        dormant.mkdir()
        (dormant / "detail.txt").write_bytes(b"previous trial")
        outside = world.root / "outside"
        outside.mkdir()
        (outside / "detail.txt").write_bytes(b"keep")
        (shadow / "work-2147483646").symlink_to(outside, target_is_directory=True)
        with subprocess.Popen([*command, *args], env=world.env(True), stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE) as owner:
            try:
                live = shadow / f"work-{owner.pid}"
                deadline = time.monotonic() + 5
                while not live.is_dir() and owner.poll() is None and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue(live.is_dir())
                self.assertFalse(dormant.exists())
                self.assertEqual(engine.raw("logd", *args, env=world.env(True)).rc, 0)
                self.assertTrue(live.is_dir())
                dormant.mkdir()
                reused = shadow / f"work-{os.getpid()}"
                reused.mkdir()
                subprocess.run([self.oracle.mksh, "-c", '. "$1"; ll_prune "$2"', "test",
                                world.program() / "common.sh", seg], env=world.env(False),
                               capture_output=True, timeout=5, check=True)
                self.assertTrue(live.is_dir())
                self.assertFalse(dormant.exists())
                self.assertFalse(reused.exists())
            finally:
                owner.communicate(timeout=5)
        self.assertEqual(owner.returncode, 0)
        self.assertFalse(live.exists())
        self.assertEqual((outside / "detail.txt").read_bytes(), b"keep")

    def test_air_direction_and_temperature_records_use_their_real_ranges(self):
        # These two events postdate the frozen shell oracle. Exercise valid
        # producer rows directly and keep its old invalid table vectors intact.
        good = [
            (18, 0, 3, 1, 1), (18, 0, 3, 1, 2), (18, 1, 3, 1, 0),
            (18, 2, 10, 0, 1), (18, 2, 4, 1, 2), (18, 3, -1, 0, 1),
            (18, 4, 1, -1, 1), (18, 5, 3, 0, 1), (18, 6, -1, -1, -1),
            (19, 0, 5, 33, 55), (19, 1, 1, 33, 55), (19, 2, 2, 34, 64),
            (19, 3, 3, 34, 54), (19, 4, 5, 34, 54), (19, 5, 1, 34, 54),
        ]
        bad = [
            (18, 1073741823, 1073741696, 1073736824, 1073741696),
            (18, 3, 8, 1, 1), (18, 2, 1, 1, 2), (18, 6, 2, 1, 1),
            (18, 1, 2, 1, 2), (18, 0, 1, 2, 1), (18, 7, 1, 0, 1),
            (19, 2, 2, 33, 55), (19, 1, 9, 33, 55), (19, 6, 1, 34, 54),
        ]
        cases = [f"src=aa aactl v=1 seq={i} ev={ev} a={a} b={b} c={c} d={d}"
                 for i, (ev, a, b, c, d) in enumerate(good + bad, 1)]
        data = encode([tt("DanpungLane", NAVHEAD + row, "I",
                          stamp_of(ms_of("07:00:00.000") + i * 1000)) for i, row in enumerate(cases)])
        engines = [self.engine]
        if arm := os.environ.get("DANPUNG_DCORE_BIN"):
            self.assertTrue(find_qemu())
            engines.append(RustEngine(arm, find_qemu()))
        for engine in engines:
            with self.subTest(engine=engine.exe):
                world = self.world()
                seg = world.seg()
                result = engine.run(world, "basic", seg, (), data)
                self.assertEqual(result.rc, 0)
                rows = (seg / "navlog.txt").read_text().splitlines()
                self.assertEqual([line.split("DanpungLane: ", 1)[-1] for line in rows], cases[:len(good)])

    def test_basic_targeted_parity(self):
        for name, vecs in basic_groups().items():
            with self.subTest(group=name):
                lines, metas = lay_out(vecs)
                self.pair("basic", encode(lines), label=f"basic/{name}",
                          expected=lambda files: r3_targeted_snapshot("basic", name, lines, metas, files))

    def test_detail_targeted_parity(self):
        for name, vecs in detail_groups().items():
            with self.subTest(group=name):
                lines, metas = lay_out(vecs)
                self.pair("detail", encode(lines), label=f"detail/{name}",
                          expected=lambda files: r3_targeted_snapshot("detail", name, lines, metas, files))

    def test_detail_without_fault_layout(self):
        lines, _ = lay_out(detail_session_vectors() + detail_pcm_vectors())
        self.pair("detail", encode(lines), seg_name="not-a-segment", label="detail/no-faults")
        self.pair("detail", encode(lines), world_kw={"faults": False}, label="detail/no-fault-dir")

    def test_btdev_with_fake_am_parity(self):
        rows = [tt("A2dpStateMachine", f"Connection state 00:11:22:AA:BB:{i:02X}: 0->2", "I", stamp_of(ms_of("09:00:00.000") + i * 1000))
                for i in range(18)]
        rows += [tt("ActivityManager", "Process com.daudio.app.phoneprojection (pid 77) has died.", "I", "12-01 09:01:01.000"),
                 tt("BTCMService", "<> btcmSppConnect :: device is 00-11-22-aa-bb-01, vendor id = 76", "I", "12-01 09:01:02.000")]
        for result in (103, 109, 110, "x"):
            with self.subTest(am=result):
                self.pair("basic", encode(rows), world_kw={"am": result}, label=f"btdev/am={result}")
        lines, _ = lay_out(system_vectors())
        self.pair("basic", encode(lines), world_kw={"am": 101}, label="btdev/system")

    def test_flag_form_parity(self):
        lines, _ = lay_out(owner_vectors())
        self.pair("basic", encode(lines), flag_form=True, label="flag/plain")
        self.pair("detail", encode(lines), flag_form=True, label="flag/plain-detail")
        for name, args, date, data, _ in EPOCH_CASES:
            if name in ("skip-n", "epoch-1", "epoch-empty-floor", "epoch-reattach"):
                for kind in ("basic", "detail"):
                    with self.subTest(case=name, kind=kind):
                        self.pair(kind, data, args, world_kw={"date": date}, flag_form=True, label=f"flag/{name}/{kind}")

    def test_rotation_and_cap_parity(self):
        for name, kind, data, _ in rotation_cases():
            with self.subTest(case=name):
                self.pair(kind, data, label=f"rotation/{name}")

    def test_edge_input_parity(self):
        plain, nul_tail = edge_input()
        for kind in ("basic", "detail"):
            for label, data in (("plain", plain), ("nul-tail", nul_tail), ("empty", b""), ("newline", b"\n"),
                                ("cr-only", b"\r\r\n"), ("no-newline", plain.rstrip(b"\n"))):
                with self.subTest(kind=kind, input=label):
                    self.pair(kind, data, label=f"edge/{kind}/{label}")

    def test_epoch_and_skip_parity(self):
        for name, args, date, data, _ in EPOCH_CASES:
            for kind in ("basic", "detail"):
                with self.subTest(case=name, kind=kind):
                    self.pair(kind, data, args, world_kw={"date": date}, label=f"epoch/{name}/{kind}")
        rows = encode([tt("DanpungBt", GUARDS[0], "I", "12-02 00:00:01.000")])
        for kind in ("basic", "detail"):
            with self.subTest(case="reattach-without-run-dir", kind=kind):
                self.pair(kind, rows, ["12-01 09:00:05.000|2"], world_kw={"date": "12-02 00:00:05", "run": False},
                          label=f"epoch/no-run/{kind}")
                self.pair(kind, rows, ["12-01 09:00:05.000|2"], world_kw={"date": "12-02 00:00:05", "boot": False},
                          label=f"epoch/no-boot/{kind}")

    def test_exit_code_preconditions_parity(self):
        rows = encode([tt("DanpungBt", GUARDS[0], "I", "12-01 09:00:00.000")])

        def link_dir(w, seg):
            # 상대 대상: 두 세계의 스냅숏이 같은 링크 내용을 갖도록 한다.
            os.symlink(seg.name, w.log / "seg/link")
            return str(w.log / "seg/link")

        def touch(name):
            return lambda w, seg: (seg / name).write_bytes(b"")

        def link(name):
            return lambda w, seg: os.symlink("/nonexistent", seg / name)
        both = [
            ("relative", None, lambda w, seg: "seg/s000001", (), True),
            ("dotdot", None, lambda w, seg: str(w.log) + "/../danpung-log/seg/s000001", (), False),
            ("symlink-dir", None, link_dir, (), False),
            ("missing-dir", None, lambda w, seg: str(seg) + "-missing", (), False),
            ("newline", None, lambda w, seg: str(seg) + "\nx", (), False),
            ("three-args", None, None, ("12-01 09:00:00.000|1", TOKEN), False),
            ("markers-3", None, None, ("12-01 09:00:00.000|1", TOKEN, "3"), False),
            ("markers-0", None, None, ("12-01 09:00:00.000|1", TOKEN, "0"), False),
            ("five-args", None, None, ("a", "b", "1", "x"), False),
        ]
        for name, setup, seg_arg, args, cwd in both:
            for kind in ("basic", "detail"):
                with self.subTest(case=name, kind=kind):
                    self.pair(kind, rows, args, setup=setup, seg_arg=seg_arg, cwd_log=cwd, label=f"exit/{name}/{kind}")
        for name in ("navlog.txt", "events.txt.3", "filter.stats", "filter.done.tmp", "live.kv", "near", "audiowant.tmp"):
            with self.subTest(case="preexisting " + name):
                self.pair("basic", rows, setup=touch(name), label=f"exit/pre/{name}")
                self.pair("basic", rows, setup=link(name), label=f"exit/link/{name}")
        for name in ("detail.txt", "detail.txt.7", "detail.stats", "detail.done.tmp", "sessions.txt.1"):
            with self.subTest(case="detail link " + name):
                self.pair("detail", rows, setup=link(name), label=f"exit/link/{name}")
        for kind in ("basic", "detail"):
            with self.subTest(case="no-seg-arg", kind=kind):
                engine = self.engine
                w1, w2 = self.world(), self.world()
                o = subprocess.run([self.oracle.mksh, str(w1.program() / ("logfilter.sh" if kind == "basic" else "detailfilter.sh"))],
                                   env=w1.env(False), capture_output=True, input=rows)
                r = subprocess.run([*engine.prefix(), "logd", kind], env=w2.env(True), capture_output=True, input=rows)
                self.assertEqual((o.returncode, r.returncode, r.stdout), (64, 64, b""))

    def test_write_failure_parity(self):
        if os.geteuid() == 0:
            self.skipTest("root는 쓰기 금지 디렉터리에도 쓸 수 있습니다")
        rows = encode([tt("DanpungBt", GUARDS[0], "I", "12-01 09:00:00.000")])
        for kind in ("basic", "detail"):
            with self.subTest(kind=kind):
                results = []
                for eng in (self.oracle, self.engine):
                    w = self.world()
                    seg = w.seg()
                    seg.chmod(0o500)
                    try:
                        res = eng.run(w, kind, seg, (), rows)
                    finally:
                        seg.chmod(0o700)
                    results.append((res, snapshot(w)))
                self.assertEqual(results[0][0].rc, 74)
                self.assert_parity(f"write-failure/{kind}", results[0], results[1])

    def test_detail_restart_parity(self):
        first, _ = lay_out(detail_session_vectors() + detail_pcm_vectors() + detail_signal_vectors())
        second, _ = lay_out(detail_reconnect_vectors() + detail_session_vectors(), start="09:00:30.000")
        w = self.world(date="12-01 10:00:00")
        seg = w.seg()
        res = self.oracle.run(w, "detail", seg, (), encode(first))
        self.assertEqual(res.rc, 0)
        state = {p.relative_to(w.log): p.read_bytes() for p in w.log.rglob("*") if p.is_file()}

        def restore(w2, seg2, mutate=None):
            for rel, data in state.items():
                (w2.log / rel).parent.mkdir(parents=True, exist_ok=True)
                (w2.log / rel).write_bytes(data)
            if mutate:
                mutate(w2, seg2)
        variants = {
            "continue": None,
            "odd-stats": lambda w2, s2: (s2 / "detail.stats").write_text(
                "input_lines=12x\nrestarts=2\nfile_lines=1 2 3\nfile_bytes=9\npcm_counts_v1=1 2 3\nlast_stamp=garbage\n"
                "processed_stamp=12-01 09:00:40.000\nmasked_lines=007\n"),
            "no-stats": lambda w2, s2: (s2 / "detail.stats").unlink(),
            "full-sessions": lambda w2, s2: (s2 / "sessions.txt").write_bytes(b"old\n" * 1024),
        }
        for name, mutate in variants.items():
            for args in ((), ("12-01 09:00:20.000|0",)):
                with self.subTest(variant=name, args=args):
                    self.pair("detail", encode(second), args, world_kw={"date": "12-01 10:00:00"},
                              setup=lambda w2, s2, m=mutate: restore(w2, s2, m), label=f"restart/{name}/{args}")

    def test_signal_parity(self):
        rows = encode(event_rows(512))
        for kind in ("basic", "detail"):
            for sig, rc in ((signal.SIGTERM, 143), (signal.SIGINT, 130)):
                with self.subTest(kind=kind, signal=sig):
                    results = []
                    for eng in (self.oracle, self.engine):
                        w = self.world()
                        seg = w.seg()
                        proc = eng.popen(w, kind, seg)
                        try:
                            proc.stdin.write(rows)
                            proc.stdin.flush()
                            stats = seg / ("filter.stats" if kind == "basic" else "detail.stats")
                            deadline = time.monotonic() + 30
                            while time.monotonic() < deadline:
                                if stats.is_file() and stats_of(stats.read_bytes()).get("input_lines") == "512":
                                    break
                                time.sleep(0.02)
                            self.assertEqual(stats_of(stats.read_bytes()).get("input_lines"), "512", eng.name)
                            # 다음 줄을 기다리며 read에 막힐 때까지 기다린 뒤 신호를 보낸다.
                            deadline = time.monotonic() + 5
                            while time.monotonic() < deadline:
                                state = Path(f"/proc/{proc.pid}/stat").read_text().rsplit(")", 1)[1].split()[0]
                                if state == "S":
                                    break
                                time.sleep(0.01)
                            time.sleep(0.3)
                            # stdin은 열어 둔다: EOF가 아니라 신호 자체로 끝나야 한다.
                            proc.send_signal(sig)
                            try:
                                proc.wait(timeout=30)
                            except subprocess.TimeoutExpired:
                                self.fail(f"{eng.name}: 신호 {sig}를 받은 뒤 30초 안에 끝나지 않았습니다 (stdin 열림)")
                            out, err = proc.stdout.read(), proc.stderr.read()
                        finally:
                            if proc.poll() is None:
                                proc.kill()
                                proc.wait()
                            for stream in (proc.stdin, proc.stdout, proc.stderr):
                                stream.close()
                        results.append((Outcome(proc.returncode, out, err), snapshot(w)))
                    self.assertEqual(results[0][0].rc, rc)
                    self.assert_parity(f"signal/{kind}/{sig}", results[0], results[1])
                    w = self.world()
                    seg = w.seg()
                    with subprocess.Popen(self.engine.argv(w, kind, seg, ("-",), flag_form=True),
                                          env=w.env(True), stdin=subprocess.PIPE) as proc:
                        done, stats = (("filter.done", "filter.stats") if kind == "basic"
                                       else ("detail.done", "detail.stats"))
                        ready = seg / ("filter.stats" if kind == "basic" else "detail.txt")
                        deadline = time.monotonic() + 5
                        while not ready.exists() and time.monotonic() < deadline:
                            time.sleep(0.01)
                        self.assertTrue(ready.exists())
                        proc.stdin.write(rows)
                        proc.stdin.flush()
                        proc.send_signal(sig)
                        self.assertEqual(proc.wait(timeout=15), 0)
                        self.assertTrue((seg / done).is_file())
                        self.assertEqual(stats_of((seg / stats).read_bytes())["input_lines"], "512")


# ---------------------------------------------------------------------------------------------------------------
# 100만 줄 차등·개인정보 퍼즈
# ---------------------------------------------------------------------------------------------------------------
def compare_fuzz_chunk(job):
    mksh, exe, qemu, seed, offset, count = job
    data = encode([line for _, line in Fuzz(seed).lines(offset, count)])
    group = []
    for kind in ("basic", "detail"):
        outputs = []
        for engine in (R3Oracle(mksh), RustEngine(exe, qemu)):
            with tempfile.TemporaryDirectory(prefix="dlogd-fuzz-") as temp:
                world = World(temp)
                if kind == "basic" and isinstance(engine, OracleEngine):
                    enable_cp_probe_reference(world)
                result = engine.run(world, kind, world.seg(), (), data, timeout=1800)
                hits = []
                outputs.append((result, snapshot(world, canary_hits=hits), hits))
        (oracle, left, oracle_hits), (rust, right, rust_hits) = outputs
        error = (oracle.rc or rust.rc or oracle.out or rust.out or rust.err)
        diff = describe_diff(left, right)
        stats = stats_of(right.get(f"seg/s000001/{'filter' if kind == 'basic' else 'detail'}.stats", b""))
        lost = sum(int(stats.get(k, "0")) for k in
                   ("nav_discarded_lines", "event_discarded_lines", "rotated_out_lines"))
        group.append((kind, error, diff, int(stats.get("input_lines", "0")), lost, oracle_hits, rust_hits, bool(oracle.err)))
    return offset, group


class FuzzParityTest(Harness):
    def test_differential_and_privacy_fuzz(self):
        arm = os.getenv("DANPUNG_DCORE_BIN")
        if arm:
            qemu = find_qemu()
            self.assertIsNotNone(qemu, "ARM DCore 퍼즈에 사용할 qemu-arm-static을 찾지 못했습니다")
            engine = RustEngine(Path(arm).resolve(), qemu)
        else:
            engine = self.rust()
        image = Path(engine.exe).read_bytes()
        if arm:
            self.assertEqual((image[:6], int.from_bytes(image[18:20], "little")), (b"\x7fELF\x01\x01", 40))
        cfg = fuzz_config()
        if cfg["batch_lines"] < BLOCK:
            self.fail(f"표본 묶음은 모든 층을 담도록 {BLOCK}줄 이상이어야 합니다")
        oracle_leaks, rust_leaks, mismatches = {}, {}, []
        # 모든 카나리 문맥을 한 번씩 두 엔진에서 독립 검사한다.
        probe = encode([tt(c["tag"], c["msg"], c["level"], stamp_of(ms_of("07:00:00.000") + i * 1000))
                        for i, c in enumerate(CANARIES)])
        for kind in ("basic", "detail"):
            outputs = []
            for runner, leaks in ((R3Oracle(self.oracle.mksh), oracle_leaks), (engine, rust_leaks)):
                w = self.world()
                res = runner.run(w, kind, w.seg(), (), probe)
                self.assertEqual(res.rc, 0, f"canary-probe/{kind}/{runner.name}")
                hits = []
                files = snapshot(w, canary_hits=hits)
                for hit in hits:
                    leaks.setdefault(hit[0], hit)
                outputs.append((res, files))
            try:
                self.assert_parity(f"canary-probe/{kind}", *outputs)
            except AssertionError as error:
                mismatches.append(str(error)[:2000])
        # 모든 조각에 같은 입력을 주고, 양쪽이 실제로 보관한 파일 전체를 대조한다.
        crashes, counted, discarded = [], {"basic": 0, "detail": 0}, 0
        oracle_stderr = len(ORACLE_STDERR)
        start = time.monotonic()
        chunks = range(0, cfg["lines"], cfg["chunk"])
        jobs = ((self.oracle.mksh, engine.exe, engine.qemu, cfg["seed"], offset,
                 min(cfg["chunk"], cfg["lines"] - offset)) for offset in chunks)
        with ProcessPoolExecutor(max_workers=min(12, len(chunks), os.cpu_count() or 1)) as pool:
            for offset, group in pool.map(compare_fuzz_chunk, jobs):
                for kind, rc, diff, lines, lost, oracle_hits, rust_hits, stderr in group:
                    if rc:
                        crashes.append(f"{kind}@{offset}: {rc}")
                    if diff:
                        mismatches.append(f"{kind}@{offset}: {diff[:2000]}")
                    counted[kind] += lines
                    discarded += lost
                    oracle_stderr += stderr
                    for hit in oracle_hits:
                        oracle_leaks.setdefault(hit[0], hit)
                    for hit in rust_hits:
                        rust_leaks.setdefault(hit[0], (hit, offset))
        elapsed = time.monotonic() - start
        rows = [("줄 수", f"{cfg['lines']:,} (조각 {cfg['chunk']:,}, {elapsed:.1f}s)"),
                ("Rust 실행 대상", "ARMv7 / qemu-arm" if arm else "호스트"),
                ("DCore SHA-256", hashlib.sha256(image).hexdigest()),
                ("Rust 입력 줄 집계", f"basic={counted['basic']:,} detail={counted['detail']:,}"),
                ("회전으로 검사 밖에 버려진 줄", discarded),
                ("원본 stderr 사례", oracle_stderr),
                ("충돌·비정상 종료", len(crashes)),
                ("전수 차분", f"{len(chunks)}조각 × 2 필터"),
                ("원본↔Rust 불일치", len(mismatches)),
                ("원본 카나리 노출", len(oracle_leaks)),
                ("Rust 카나리 노출", len(rust_leaks))]
        report("dlogd 퍼즈 요약", rows)
        self.assertEqual(crashes, [], "\n".join(crashes[:10]))
        self.assertEqual(mismatches, [], "\n\n".join(mismatches[:3]))
        self.assertEqual(oracle_leaks, {})
        self.assertEqual(rust_leaks, {})
        self.assertEqual(counted, {"basic": cfg["lines"], "detail": cfg["lines"]})
        self.assertEqual(discarded, 0, "조각이 커서 회전으로 버려진 줄이 카나리 검사를 피했습니다 (DANPUNG_DLOGD_FUZZ_CHUNK)")


# ---------------------------------------------------------------------------------------------------------------
# ARM 산출물(선택)
# ---------------------------------------------------------------------------------------------------------------
class ArmQemuParityTest(Harness):
    def test_arm_spec_and_small_parity(self):
        exe, qemu = os.environ.get("DANPUNG_DCORE_BIN"), find_qemu()
        if not exe or not Path(exe).is_file():
            self.skipTest("DANPUNG_DCORE_BIN(ARM DCore)이 지정되지 않아 ARM 동등성 시험을 건너뜁니다")
        if not qemu:
            self.skipTest("qemu-arm-static을 찾지 못해 ARM 동등성 시험을 건너뜁니다 (DANPUNG_TEST_QEMU)")
        image = Path(exe).read_bytes()[:20]
        self.assertEqual((image[:6], int.from_bytes(image[18:20], "little")), (b"\x7fELF\x01\x01", 40))
        arm = RustEngine(exe, qemu)
        spec = arm.raw("logd", "--spec")
        self.assertEqual((spec.rc, spec.err), (0, b""))
        json.loads(spec.out.decode("utf-8"))
        alias_world = self.world()
        for alias in ("DLogd", "DLogBasic", "DLogDetail"):
            link = alias_world.bin / alias
            link.symlink_to(Path(exe).resolve())
            if alias == "DLogd":
                self.assertEqual(subprocess.check_output([qemu, link, "--spec"]), spec.out)
                continue
            seg = alias_world.seg(alias)
            with subprocess.Popen([qemu, link, "--seg", seg, "--skip", "-"], stdin=subprocess.PIPE,
                                  env=alias_world.env(True)) as proc:
                ready = seg / ("detail.txt" if alias == "DLogDetail" else "filter.stats")
                deadline = time.monotonic() + 5
                while not ready.exists() and time.monotonic() < deadline:
                    time.sleep(0.01)
                self.assertTrue(ready.exists())
                self.assertEqual(Path(f"/proc/{proc.pid}/comm").read_text().strip(), alias)
                proc.communicate(timeout=5)
                self.assertEqual(proc.returncode, 0)
        host, _ = rust_engine()
        if host is not None:
            self.assertEqual(host.raw("logd", "--spec").out, spec.out)
        lines, _ = lay_out(own_vectors() + owner_vectors())
        self.pair("basic", encode(lines), engine=arm, label="arm/basic")
        lines, _ = lay_out(detail_session_vectors() + detail_privacy_vectors())
        self.pair("detail", encode(lines), engine=arm, label="arm/detail")


def load_tests(loader, tests, pattern):
    if os.name != "nt":
        return tests

    def wsl_suite():
        env = os.environ.copy()
        forwarding = [v for v in env.get("WSLENV", "").split(":") if v]
        for name in FORWARD_ENV:
            if name in env and not any(v.partition("/")[0] == name for v in forwarding):
                value = env[name]
                forwarding.append(name + ("/p" if (":" in value[1:3] or "\\" in value) else ""))
        env["WSLENV"] = ":".join(forwarding)
        subprocess.run(["wsl.exe", "--cd", str(REPO), "--exec", "env", "PYTHONDONTWRITEBYTECODE=1",
                        "python3", "-I", "-B", "tests/core/" + Path(__file__).name, "-v"],
                       check=True, timeout=None if FULL else 7200, env=env)

    return unittest.TestSuite([unittest.FunctionTestCase(wsl_suite)])


if __name__ == "__main__":
    unittest.main()
