// SPDX-License-Identifier: GPL-3.0-or-later
mod input;
mod panel;
#[cfg(test)]
mod react_tests;

use super::domain::{self, Call, ClimateStateCore, Command};
use super::identity::Identities;
use super::platform::{self, Cred, PollFd, IN, OUT};
use super::storage::{self, Bound, Cache, Probe, TxRing};
use d_climate_wire::{
    dcc4::{self, word},
    status, CallerRole, Dcb1, Dcl1, MethodId, OemService, Protocol,
};
use std::{
    collections::{BTreeMap, VecDeque},
    io::{self, Read, Write},
    os::{
        fd::{AsRawFd, RawFd},
        unix::net::UnixStream,
    },
    time::{Duration, Instant},
};

type Words = [i32; dcc4::REPLY_WORDS];
type Snapshot = (u64, Words);
// 호출자 600ms 마감에는 수신과 REP 송신 스케줄링도 포함된다.
const CALL_TIME: Duration = Duration::from_millis(500);
/// 쓰기 사이의 최소 간격. 확인이 더 빨라도 다음 쓰기는 이만큼 기다린다.
const HOLD: Duration = Duration::from_millis(80);
const EVT_RATE: Duration = Duration::from_millis(100);
// AA reads every 1 s, CP every 400 ms. Neither an open UDS nor SUB is a keep-awake request.
const DEMAND_TTL: Duration = Duration::from_millis(1500);
const RESUME_LIMIT: Duration = Duration::from_millis(200);
const CONFIRM_GAPS: [u64; 5] = [60, 60, 80, 120, 200];
/// TD-070. 알림 뒤에 같은 값을 게터로 한 번 더 읽는 시각이자, 알림이 이어질 때 다시 읽는 최소 간격이다.
/// 알림이 게터 캐시보다 먼저 올 수 있다.
const RECHECK: Duration = Duration::from_millis(100);
const WHY_LOCKED: i32 = dcc4::WHY_FOREGROUND;
const WHY_UNAVAILABLE: i32 = dcc4::WHY_CAR;

/// 공조 도우미와 끊은 이유. DCore가 직접 본 것만 구분하며 숫자는 `stage=exit`의 `why`다.
#[derive(Clone, Copy, Debug, PartialEq)]
enum Lost {
    Hello = 1,
    Call = 2,
    Data = 3,
    Closed = 4,
    Write = 5,
    Exited = 6,
    Off = 7,
}

struct Peer {
    socket: UnixStream,
    proto: Protocol,
    // None은 DCore가 만든 비공개 socketpair에만 쓴다. DCL1은 언제나 SO_PEERCRED를 검사한다.
    cred: Option<Cred>,
    auth: Option<(CallerRole, u64)>,
    hello_due: Instant,
    input: Vec<u8>,
    output: Vec<u8>,
    failed: bool,
    subscribed: bool,
    demand_until: Option<Instant>,
    resume_read: Option<(u32, Instant)>,
    last: Option<Snapshot>,
}
impl Peer {
    fn new(socket: UnixStream, proto: Protocol, cred: Option<Cred>, hello_due: Instant) -> Self {
        Self {
            socket,
            proto,
            cred,
            auth: None,
            hello_due,
            input: Vec::new(),
            output: Vec::new(),
            failed: false,
            subscribed: false,
            demand_until: None,
            resume_read: None,
            last: None,
        }
    }
    fn queue(&mut self, buffer: &[u8], len: Option<usize>) {
        let frame = len.and_then(|n| buffer.get(..n))
            .filter(|bytes| bytes.len() <= 65536usize.saturating_sub(self.output.len()));
        match frame {
            Some(bytes) if !bytes.is_empty() => self.output.extend_from_slice(bytes),
            _ => self.failed = true,
        }
    }
    fn client(&mut self, msg: Dcl1) {
        let mut buf = [0; 128];
        let n = msg.encode(&mut buf).ok();
        self.queue(&buf, n);
    }
}

const GATE_METHODS: [MethodId; 5] = [
    MethodId::IsRearViewOn,
    MethodId::IsReverseStatus,
    MethodId::GetGearPStatus,
    MethodId::GetVehicleSpeed,
    MethodId::GetStatus,
];
const FRESH: Duration = Duration::from_secs(1);
/// TD-099. 안전 값을 읽는 간격. 매번 읽는 값은 조회 하나가 `CALL_TIME`까지 늦어져도 `FRESH` 안에 새로 온다.
const GATE_GAP: Duration = Duration::from_millis(450);
struct DrivingSafetyGate {
    kr: bool,
    values: [Option<(i32, Instant)>; 5],
    denied: [Option<Instant>; 2],
    /// 다섯 값을 모두 읽게 한 마지막 차례.
    full: Option<Instant>,
    /// AA만 쓰는 셋 가운데 하나를 읽는 일이 마지막으로 끝난 때. 오류로 끝난 조회도 시간을 썼으므로 센다.
    ended: Option<Instant>,
}
impl DrivingSafetyGate {
    fn new() -> Self {
        Self {
            kr: crate::prop::get("ro.product.locale.region").is_ok_and(|s| s.trim() == "KR"),
            values: [None; 5],
            denied: [None; 2],
            full: None,
            ended: None,
        }
    }
    fn clear(&mut self) {
        self.values = [None; 5];
        self.denied = [None; 2];
        self.full = None;
    }
    fn update(&mut self, method: MethodId, value: Option<i32>, now: Instant) {
        if let Some(i) = GATE_METHODS.iter().position(|&m| m == method) {
            self.values[i] = value.map(|v| (v, now));
            if i >= 2 {
                self.ended = Some(now);
            }
        }
    }
    fn reads(role: CallerRole) -> impl DoubleEndedIterator<Item = Call> {
        GATE_METHODS
            .into_iter()
            .take(if role == CallerRole::Aa { 5 } else { 2 })
            .map(|m| Call::new(m, &[]))
    }
    /// `due`에 온 이번 차례에 다섯 값을 모두 읽는가. 카메라와 후진은 AA와 CP가 함께 쓰므로 매번 읽는다. 나머지 셋은
    /// AA만 쓰므로 AA가 공조를 보지 않으면 한 차례 걸러 0.9초마다 읽는다. 다음 차례가 지난 한 벌에서 1초를 넘기면
    /// 거르지 않는다. 거르면 그 전에 만료되어, 그사이 들어온 AA가 막힌 상태로 답을 받는다. 다음 차례는 `next`보다
    /// 이르지 않고, 카메라나 후진이 늘 늦은 차에서는 지난 간격만큼 뒤에 온다.
    fn round(&mut self, aa: bool, due: Instant, next: Instant) -> bool {
        let full = aa || self.full.is_none_or(|t| next.max(due + (due - t)) > t + FRESH);
        if full {
            self.full = Some(due);
        }
        full
    }
    /// 공조를 보는 폰이 쓰는 안전 값 가운데 `age`만큼 묵은 것이 있다. 읽지 못한 값은 세지 않는다.
    fn older(&self, aa: bool, age: Duration, now: Instant) -> bool {
        self.values[..if aa { 5 } else { 2 }].iter().flatten().any(|(_, t)| now >= *t + age)
    }
    fn for_display(&self, mut reading: Snapshot, role: CallerRole, now: Instant) -> Snapshot {
        ClimateStateCore::set_write_mode(&mut reading.1, self.mode(role, now, true));
        reading
    }

    fn mode(&self, role: CallerRole, now: Instant, display: bool) -> i32 {
        let fresh = |i: usize| {
            self.values[i]
                .filter(|(_, t)| now < *t + FRESH)
                .map(|(v, _)| v)
        };
        if (display && self.denied[role as usize - 1].is_some_and(|t| now < t))
            || fresh(0) != Some(0)
            || fresh(1) != Some(0)
        {
            return 0;
        }
        if role == CallerRole::Cp {
            return 1;
        }
        match (fresh(2), fresh(3), fresh(4)) {
            (Some(1), Some(0), Some(0)) => 1,
            (Some(0..=1), Some(speed), Some(reg)) if self.kr && speed >= 0 && reg >= 0 => 2,
            _ => 0,
        }
    }
}

struct Request {
    fd: RawFd,
    role: CallerRole,
    id: u32,
    op: u8,
    expected: i32,
    step_option: Option<i32>,
    deadline: Instant,
    checks: VecDeque<Call>,
}
struct Confirmation {
    command: Command,
    step_option: Option<i32>,
    role: CallerRole,
    started: Instant,
    next: Instant,
    round: usize,
    reads: VecDeque<Call>,
    /// 마지막으로 보낸 쓰기와 그 RET 상태(시트 수집기 기록용).
    method: MethodId,
    rc: i32,
    fallback_sent: bool,
}
impl Confirmation {
    fn reserves_bridge(&self) -> bool {
        !self.command.readback.is_empty() && self.round < CONFIRM_GAPS.len()
    }
}
/// 시트 쓰기 한 건의 결과(`last_wr=seat,goal,method,rc,rb,ms fb=0|1`). 기록 전에는 NONE.
struct SeatWrite {
    seat: i32,
    goal: i32,
    method: u16,
    rc: i32,
    readback: i32,
    ms: u32,
    fallback: bool,
}
impl SeatWrite {
    const NONE: Self = Self {
        seat: -1,
        goal: -1,
        method: 0,
        rc: 0,
        readback: -1,
        ms: 0,
        fallback: false,
    };
}
/// 알림 때문에 다시 읽을 게터. `heard`면 마지막으로 읽은 뒤에 알림이 더 왔고, `carried`면 값이 알림에 실려 왔다.
struct Reread {
    call: Call,
    due: Instant,
    heard: bool,
    carried: bool,
}
#[derive(Clone, Copy, Debug, PartialEq)]
enum Purpose {
    Probe,
    Check,
    Write,
    FollowUpCheck,
    Confirm,
    /// 확인 단계에서 한 번만 보내는 B-CAN 대체 쓰기. 요청에는 이미 응답했다.
    Fallback,
}
struct InFlight {
    sent: bool,
    id: u32,
    role: CallerRole,
    call: Call,
    purpose: Purpose,
    due: Instant,
}
#[derive(Default)]
struct WriteConfirmQueue {
    fence: crate::hub::Fence,
    request: Option<Request>,
    command: Option<Command>,
    confirm: Option<Confirmation>,
    flight: Option<InFlight>,
    /// 현재 명령의 첫 쓰기 발송 시각.
    write_at: Option<Instant>,
    /// 기록용. 그 명령을 받은 시각과 목표가 차량 값에 처음 보인 시각.
    asked: Option<Instant>,
    seen: Option<Instant>,
}
fn elapsed_ms(from: Instant, to: Instant) -> u32 {
    let ms = to.saturating_duration_since(from).as_millis();
    u32::try_from(ms).map_or(99_999, |ms| ms.min(99_999))
}
/// 폰에 알린 공조 값의 변화. 차량 알림에서 온 변화면 받은 때부터 보낼 때까지의 시간을 함께 남긴다.
#[inline(never)]
fn note_change(
    seq: u32,
    old: &Words,
    new: &Words,
    own: bool,
    heard: &mut Option<(i32, Instant)>,
    now: Instant,
) {
    // 온도, 풍량, 좌석, 전원류, 송풍 방향, 통풍과 핸들 열선. 권한과 외기 온도는 뺀다.
    const SHOWN: u32 = 0x013d_ff7e;
    let changed = |i: &usize| SHOWN >> *i & 1 != 0 && old.get(*i) != new.get(*i);
    let Some(field) = (0..new.len()).find(changed) else { return };
    let (kind, ms) = heard
        .take()
        .filter(|&(_, at)| now.saturating_duration_since(at) < FRESH)
        .map_or((0, -1), |(kind, at)| (kind, elapsed_ms(at, now) as i32));
    storage::alog(
        "DanpungClimate",
        &format!(
            "ccbind v=1 evt={seq} ev={kind} ms={ms} word={field} val={} n={} own={}",
            new.get(field).copied().unwrap_or(-1),
            (0..new.len()).filter(changed).count(),
            u8::from(own)
        ),
    );
}
struct Server {
    hub_epoch: u32,
    peers: BTreeMap<RawFd, Peer>,
    ids: Identities,
    bridge: Option<RawFd>,
    closing_socket: Option<UnixStream>,
    lost: Option<Lost>,
    core: ClimateStateCore,
    panel: panel::Feedback,
    range_log: Option<[i32; 7]>,
    disk: Cache,
    gate: DrivingSafetyGate,
    queue: WriteConfirmQueue,
    probes: VecDeque<Call>,
    refreshing_after_idle: bool,
    /// 쉬었다가 처음 읽는 한 벌에서 아직 답이 없는 조회. 대기열에 넣기 전에는 None이다.
    first_reads: Option<Vec<Call>>,
    /// 그 한 벌을 다 읽은 뒤 만료된 안전 값을 한 번 더 읽었다. 늘 느린 차에서도 답이 끝내 나가도록 한 번만 읽는다.
    renewed: bool,
    gate_due: Option<Instant>,
    /// AA만 쓰는 셋을 앞에 세운 차례에 맨 뒤에서 기다리던 다른 조회와, 그 뒤로 다른 조회가 쓴 시간.
    passed: Option<(Call, Duration)>,
    state_due: Option<Instant>,
    rereads: Vec<Reread>,
    // (마감, DATC 옵션 판독이 미완료일 때만 실행)
    probe_times: VecDeque<(Instant, bool)>,
    listener_probe_due: Option<Instant>,
    listener_probe_after: Option<Instant>,
    last_auth_event: [Option<&'static str>; 2],
    seq: u32,
    epoch: u32,
    next_id: u32,
    next_event: Instant,
    cache_due: Option<Instant>,
    probe: Probe,
    txring: TxRing,
    tx_seq: u32,
    /// 기록용. 마지막 OEM 알림의 종류와 받은 시각.
    heard: Option<(i32, Instant)>,
    /// HELLO·정기 사양 조회가 끝나면 수집기를 한 번 기록한다.
    probe_due: bool,
    last_write: Option<SeatWrite>,
}

impl Server {
    fn new() -> Self {
        let (disk, mut core) = Cache::load();
        storage::properties(&mut core);
        Self::with(disk, core, Probe::new(), TxRing::new())
    }
    fn with(disk: Cache, core: ClimateStateCore, probe: Probe, txring: TxRing) -> Self {
        Self {
            peers: BTreeMap::new(),
            ids: Identities::new(),
            bridge: None,
            closing_socket: None,
            lost: None,
            core,
            panel: panel::Feedback::default(),
            range_log: None,
            disk,
            gate: DrivingSafetyGate::new(),
            queue: WriteConfirmQueue::default(),
            probes: VecDeque::new(),
            refreshing_after_idle: false,
            first_reads: None,
            renewed: false,
            gate_due: None,
            passed: None,
            state_due: None,
            rereads: Vec::new(),
            probe_times: VecDeque::new(),
            listener_probe_due: None,
            listener_probe_after: None,
            hub_epoch: 0,
            last_auth_event: [None; 2],
            seq: 0,
            epoch: std::process::id(),
            next_id: 0,
            next_event: Instant::now(),
            cache_due: Some(Instant::now()),
            probe,
            txring,
            tx_seq: 0,
            heard: None,
            probe_due: false,
            last_write: None,
        }
    }
    #[inline(never)]
    fn emit_probe(&mut self) {
        let w = self.last_write.as_ref().unwrap_or(&SeatWrite::NONE);
        let line = format!(
            "v=1 {} last_wr={},{},0x{:04x},{},{},{} fb={}",
            self.core.probe_fields(),
            w.seat,
            w.goal,
            u64::from(w.method),
            w.rc,
            w.readback,
            w.ms,
            u8::from(w.fallback)
        );
        self.probe.emit(&line);
    }
    /// 쓰기가 끝났다(확인·기한 초과·거부). 되읽기 값과 함께 수집기에 남긴다. 8건 링에는 시트와 핸들만 넣는다.
    #[inline(never)]
    fn note_tx_write(
        &mut self,
        role: CallerRole,
        command: Option<&Command>,
        method: MethodId,
        rc: i32,
        fallback: bool,
        now: Instant,
    ) {
        // 비좌석 명령도 완료 시점에 시작 시각을 소비한다.
        let issued = self.queue.write_at.take();
        let (asked, seen) = (self.queue.asked, self.queue.seen.take());
        let Some(cmd) = command else { return };
        let (target, goal) = match cmd.seat {
            Some((seat, raw_goal)) => (seat as i32, raw_goal),
            None if cmd.field == word::STEER_HEAT => (4, cmd.goal),
            None => (-1, cmd.goal),
        };
        let ms = issued.map_or(0, |t| elapsed_ms(t, now));
        let rb = match target {
            -1 => self.core.words(0).get(cmd.field).copied().unwrap_or(-1),
            4 => self.core.steer_raw(),
            seat => self.core.seat_raw(seat as usize),
        };
        self.tx_seq = if self.tx_seq >= 99_999_999 {
            1
        } else {
            self.tx_seq + 1
        };
        let tx_line = format!(
            "v=1 seq={} role={} op={} target={} goal={} m=0x{:04x} rc={} rb={} ms={} fb={} pre={} car={}",
            self.tx_seq,
            role as u8,
            cmd.op,
            target,
            goal,
            u64::from(method as u16),
            rc,
            rb,
            ms,
            u8::from(fallback),
            asked.zip(issued).map_or(0, |(from, to)| elapsed_ms(from, to)),
            seen.zip(issued).map_or(-1, |(to, from)| elapsed_ms(from, to) as i32),
        );
        if target < 0 {
            storage::alog("DanpungClimate", &format!("ccbind {tx_line}"));
            return;
        }
        self.txring.record(&tx_line);
        if target < 4 {
            self.last_write = Some(SeatWrite {
                seat: target,
                goal,
                method: method as u16,
                rc,
                readback: rb,
                ms,
                fallback,
            });
            self.emit_probe();
        }
    }
    fn live(&self, fd: RawFd) -> bool {
        self.peers.get(&fd).is_some_and(|p| match p.cred {
            Some(cred) => p
                .auth
                .is_some_and(|(_, start)| self.ids.start(cred.pid) == Some(start)),
            None => self.bridge == Some(fd) && p.proto == Protocol::Dcb1,
        })
    }
    fn snapshot(&self, role: CallerRole, now: Instant) -> Snapshot {
        self.gate.for_display(self.reading(now), role, now)
    }

    // Shared only within a single event pass. A reading is always read-only
    // until the current peer's gate is evaluated for the same instant.
    fn reading(&self, now: Instant) -> Snapshot {
        let mut words = self.core.words(0);
        if self.bridge.is_none() || words[word::STATUS] == 3 {
            words[word::STATUS] = 3;
            words[word::WHY] = WHY_UNAVAILABLE;
            words[word::CAN_WRITE] = 0;
            return (0, words);
        }
        // 쓴 목표를 차량이 보고한 값처럼 보여 주지 않는다. 폰의 보류가 거기서 끝나 옛 값으로 되튄다.
        self.panel.display(&mut words, now);
        (self.core.caps(), words)
    }
    fn has_demand(&self, now: Instant) -> bool {
        [CallerRole::Aa, CallerRole::Cp].into_iter().any(|role| self.demands(role, now))
    }
    fn demands(&self, role: CallerRole, now: Instant) -> bool {
        self.peers.values().any(|p| {
            p.proto == Protocol::Dcl1 && p.auth.is_some_and(|(r, _)| r == role)
                && p.demand_until.is_some_and(|until| now < until)
        })
    }

    // Coalesce all missed option reads. A long-idle client must not relaunch one
    // probe round per elapsed deadline or receive the old dynamic state as fresh.
    fn renew_demand(&mut self, fd: RawFd, now: Instant) -> Option<bool> {
        let resume = !self.has_demand(now) && self.state_due.is_some_and(|t| t <= now);
        // 공조 값은 새것이어도 막 들어온 폰이 쓰는 안전 값은 만료되었을 수 있다. 0.9초 묵었으면 한 차례 읽고 답한다.
        let (role, _) = self.peers.get(&fd)?.auth?;
        let old = !self.demands(role, now) && self.gate.older(role == CallerRole::Aa, 2 * GATE_GAP, now);
        self.peers.get_mut(&fd)?.demand_until = Some(now.checked_add(DEMAND_TTL)?);
        if resume {
            self.refreshing_after_idle = true;
            self.first_reads = None;
            self.renewed = false;
            self.gate.clear();
            self.gate_due = Some(now);
            self.state_due = Some(now);
        } else if old {
            self.gate_due = Some(now);
        }
        Some(self.refreshing_after_idle || old)
    }
    fn reply(&mut self, fd: RawFd, id: u32, why: i32, status_word: i32, now: Instant) {
        let Some((role, _)) = self.peers.get(&fd).and_then(|p| p.auth) else {
            return;
        };
        let (_, mut words) = self.snapshot(role, now);
        words[word::STATUS] = status_word;
        if status_word == 3 {
            words[word::WHY] = why;
            words[word::CAN_WRITE] = 0;
        }
        if let Some(p) = self.peers.get_mut(&fd) {
            p.client(Dcl1::Rep {
                req_id: id,
                why,
                words,
            });
        }
    }
    fn finish(&mut self, why: i32, status_word: i32, now: Instant) {
        if let Some(r) = self.queue.request.take() {
            // OEM 쓰기를 보냈지만 확인까지 가지 못했다. 답이 없던 쓰기도 rc에 거절 이유를 넣어 한 줄 남긴다.
            if self.queue.write_at.is_some() {
                if let Some(c) = self.queue.command.take() {
                    self.note_tx_write(r.role, Some(&c), c.call.method, why, false, now);
                }
            }
            self.reply(r.fd, r.id, why, status_word, now);
        }
        self.queue.command = None;
        if self.queue.confirm.is_none() {
            self.queue.write_at = None;
        }
    }
    /// 확인을 끝내지 못하고 그만둔다. 이미 보낸 쓰기이므로 그때까지의 값을 남긴다.
    fn drop_confirm(&mut self, now: Instant) {
        if let Some(c) = self.queue.confirm.take() {
            self.note_tx_write(c.role, Some(&c.command), c.method, c.rc, c.fallback_sent, now);
        }
    }
    fn publish_clients(&mut self) {
        let mut flags = u32::from(self.bridge.is_some()) << 2;
        for peer in self.peers.values().filter(|p| p.proto == Protocol::Dcl1) {
            if let Some((role, _)) = peer.auth {
                flags |= if role == CallerRole::Aa {1} else {2};
                if peer.subscribed {flags |= if role==CallerRole::Aa {8} else {16};}
            }
        }
        self.hub_epoch = crate::hub::climate(flags, self.epoch);
    }
    /// 도우미 연결은 처음 본 이유만 남긴다. 뒤에 보이는 것은 그 결과다.
    fn disconnect(&mut self, fd: RawFd, why: Lost, now: Instant) {
        if self.peers.get(&fd).is_some_and(|p| p.cred.is_none()) {
            self.lost.get_or_insert(why);
        }
        self.remove(fd, now);
    }
    fn remove(&mut self, fd: RawFd, now: Instant) {
        let notify = self.bridge == Some(fd) || self.peers.get(&fd).is_some_and(|p| p.proto == Protocol::Dcl1 && p.auth.is_some());
        if let Some(peer) = self.peers.remove(&fd) {
            if peer.cred.is_none() {
                // FD 0에 정상 EOF를 주고 읽기 쪽은 자식이 OEM 리스너를 해제할 때까지 유지한다.
                let _ = peer.socket.shutdown(std::net::Shutdown::Write);
                self.closing_socket = Some(peer.socket);
            }
        }
        if self.bridge == Some(fd) {
            self.bridge = None;
            self.drop_confirm(now);
            self.finish(WHY_UNAVAILABLE, 3, now);
            self.queue = WriteConfirmQueue::default();
            self.probes.clear();
            self.refreshing_after_idle = false;
            self.first_reads = None;
            self.probe_times.clear();
            self.listener_probe_due = None;
            self.listener_probe_after = None;
            self.gate_due = None;
            self.passed = None;
            self.state_due = None;
            self.rereads.clear();
            self.gate.clear();
            self.core.bridge(0, 0);
            self.panel = panel::Feedback::default();
            self.range_log = None;
        } else if self.queue.request.as_ref().is_some_and(|r| r.fd == fd) {
            // fd 재사용 뒤 이전 쓰기/응답이 새 피어로 넘어가지 않게 한다.
            // 이미 발송한 쓰기는 RET 뒤에 읽기로 확인한다.
            if let Some(r) = &mut self.queue.request {
                if self
                    .queue
                    .flight
                    .as_ref()
                    .is_some_and(|f| f.purpose == Purpose::Write)
                {
                    r.fd = -1;
                } else {
                    self.queue.request = None;
                    self.queue.command = None;
                    self.queue.write_at = None;
                }
            }
        }
        if notify {self.publish_clients();}
    }
    fn authenticate(&mut self, fd: RawFd, role: CallerRole) -> bool {
        let Some(p) = self.peers.get_mut(&fd) else {
            return false;
        };
        if p.auth.is_some() {
            return false;
        }
        let Some(cred) = p.cred else { return false };
        let start = match self.ids.verify(cred, role) {
            Ok(start) => start,
            Err(why) => {
                if p.proto == Protocol::Dcl1 {
                    self.auth_event(role, why.code());
                }
                return false;
            }
        };
        p.auth = Some((role, start));
        if p.proto == Protocol::Dcl1 {
            self.auth_event(role, "0");
            self.publish_clients();
        }
        true
    }
    fn auth_event(&mut self, role: CallerRole, why: &'static str) {
        let last = &mut self.last_auth_event[role as usize - 1];
        if *last != Some(why) {
            *last = Some(why);
            let ev = if why == "0" { "hello_ok" } else { "reject" };
            storage::alog(
                "DanpungClimate",
                &format!(
                    "climbridge v=1 side=dcore ev={ev} role={} why={why}",
                    role as u8
                ),
            );
        }
    }
    fn frame(&mut self, fd: RawFd, bytes: &[u8], now: Instant) -> bool {
        let Some(p) = self.peers.get(&fd) else {
            return false;
        };
        if self.bridge != Some(fd) && p.auth.is_none() && now >= p.hello_due {
            return false;
        }
        match p.proto {
            Protocol::Dcl1 => {
                let Ok(msg) = Dcl1::decode(bytes) else {
                    return false;
                };
                if let Dcl1::Hello { role, abi_ver, build_hash } = msg {
                    if abi_ver != d_climate_wire::VERSION as u32
                        || build_hash != d_climate_wire::BUILD_HASH
                        || !self.authenticate(fd, role)
                    {
                        return false;
                    }
                    let snap = self.snapshot(role, now);
                    let Some(p) = self.peers.get_mut(&fd) else { return false };
                    p.last = Some(snap);
                    p.client(Dcl1::HelloOk {
                        epoch: self.epoch,
                        caps_mask: snap.0,
                        words: snap.1,
                    });
                    return true;
                }
                let Some((role, _)) = p.auth else {
                    return false;
                };
                match msg {
                    Dcl1::Req {
                        req_id,
                        dcc4_op,
                        expected,
                        deadline_ms,
                    } => {
                        if !self.live(fd) {
                            return false;
                        }
                        if self.bridge.is_none()
                            || !self.core.supports(MethodId::GetVrClimateStatus)
                        {
                            self.reply(fd, req_id, WHY_UNAVAILABLE, 3, now);
                        } else if deadline_ms == 0 {
                            self.reply(fd, req_id, dcc4::WHY_EXPIRED, 3, now);
                        } else if dcc4_op == 0 {
                            if p.resume_read.is_some() {
                                // Only one outstanding read is supported while resuming.
                                self.reply(fd, req_id, dcc4::WHY_BUSY, 3, now);
                            } else {
                                match self.renew_demand(fd, now) {
                                    None => return false,
                                    Some(true) => {
                                        let budget = Duration::from_millis(u64::from(deadline_ms) / 2);
                                        let Some(peer) = self.peers.get_mut(&fd) else { return false };
                                        peer.resume_read = Some((req_id, now + RESUME_LIMIT.min(budget)));
                                    }
                                    Some(false) => self.reply(fd, req_id, dcc4::ANSWERED, 0, now),
                                }
                            }
                        } else if self.queue.request.is_some()
                            || self.queue.confirm.is_some()
                            || self.queue.flight.as_ref().is_some_and(|f| {
                                matches!(
                                    f.purpose,
                                    Purpose::Check | Purpose::Write | Purpose::FollowUpCheck
                                )
                            })
                        {
                            self.reply(fd, req_id, dcc4::WHY_BUSY, 3, now);
                        } else {
                            if self.renew_demand(fd, now).is_none() {
                                return false;
                            }
                            storage::properties(&mut self.core);
                            let checks = DrivingSafetyGate::reads(role)
                                .chain(self.core.preflight(dcc4_op))
                                .collect();
                            self.queue.fence = crate::hub::Fence::capture(role);
                            self.queue.asked = Some(now);
                            self.queue.request = Some(Request {
                                fd,
                                role,
                                id: req_id,
                                op: dcc4_op,
                                expected,
                                step_option: self.core.step_option(dcc4_op),
                                deadline: now
                                    + Duration::from_millis(u64::from(deadline_ms)).min(CALL_TIME),
                                checks,
                            });
                        }
                    }
                    Dcl1::Ping { nonce } => {
                        let Some(peer) = self.peers.get_mut(&fd) else { return false };
                        peer.client(Dcl1::Pong { nonce });
                    }
                    Dcl1::Sub { mask } => {
                        let Some(peer) = self.peers.get_mut(&fd) else { return false };
                        peer.subscribed = mask != 0;
                        self.publish_clients();
                    }
                    _ => return false,
                }
            }
            Protocol::Dcb1 => {
                let Ok(msg) = Dcb1::decode(bytes) else {
                    return false;
                };
                if let Dcb1::Hello {
                    abi_ok_mask,
                    service_caps,
                } = msg
                {
                    if self.bridge.is_some()
                        || (p.cred.is_some() && !self.authenticate(fd, CallerRole::Cp))
                    {
                        return false;
                    }
                    self.bridge = Some(fd);
                    self.epoch = self.epoch.wrapping_add(1);
                    self.core.bridge(abi_ok_mask, service_caps);
                    self.publish_clients();
                    self.schedule_probe();
                    self.probe_due = true;
                    self.probe_times.extend(
                        [(12, false), (25, false), (60, true), (120, true)]
                            .map(|(s, conditional)| (now + Duration::from_secs(s), conditional)),
                    );
                    self.gate_due = Some(now);
                    self.state_due = Some(now + FRESH);
                    return true;
                }
                if self.bridge != Some(fd) || !self.live(fd) {
                    return false;
                }
                match msg {
                    Dcb1::Ret {
                        call_id,
                        status,
                        valc,
                        vals,
                    } => {
                        if !self.complete_call(call_id, status, valc, vals, now) {
                            return false;
                        }
                    }
                    Dcb1::Lsn {
                        svc, kind, vals, ..
                    } => {
                        // HELLO에서 없는 서비스라고 보고한 리스너는 수용하지 않는다.
                        if !self.core.service_available(svc) {
                            return false;
                        }
                        self.heard = Some((i32::from(kind as u16), now));
                        if matches!(svc, OemService::Bcm | OemService::Datc) && self.probe_pending()
                        {
                            // 첫 알림은 바로, 3초 내 후속 알림은 한 번만 예약한다.
                            self.listener_probe_due
                                .get_or_insert(self.listener_probe_after.unwrap_or(now).max(now));
                        }
                        self.panel.receive(&mut self.core, kind, vals, now);
                        // 알림에 실려 온 값은 알림이 멈춘 뒤에만 대조한다. 바로 읽으면 옛 캐시가 새 값을 덮을 수 있다.
                        // 나머지는 첫 알림에 바로 읽고, 알림이 이어지면 RECHECK마다 한 번만 읽는다.
                        for call in self.core.event_reads(kind) {
                            let carried = domain::carried(kind, &call);
                            let due = now + RECHECK;
                            match self.rereads.iter_mut().find(|r| r.call == call) {
                                Some(r) if carried => r.due = due,
                                Some(r) => r.heard = true,
                                None => {
                                    if !carried && !self.probes.contains(&call) {
                                        self.probes.push_back(call.clone());
                                    }
                                    self.rereads.push(Reread { call, due, heard: false, carried });
                                }
                            }
                        }
                        self.dirty(now);
                    }
                    _ => return false,
                }
            }
        }
        true
    }
    fn dirty(&mut self, now: Instant) {
        self.cache_due.get_or_insert(now + EVT_RATE);
    }
    fn schedule_probe(&mut self) {
        storage::properties(&mut self.core);
        self.enqueue_reads(self.core.probes());
        self.probe_due = true;
    }
    fn probe_pending(&self) -> bool {
        self.core.capability_probe_pending() || self.core.seat_backend_label() == "none"
    }
    fn enqueue_reads(&mut self, calls: impl IntoIterator<Item = Call>) {
        for call in calls {
            if self.core.supports(call.method) && !self.probes.contains(&call) {
                self.probes.push_back(call);
            }
        }
    }
    fn issue(&mut self, role: CallerRole, call: Call, purpose: Purpose, due: Instant) {
        let Some(fd) = self.bridge else { return };
        // 마지막 500ms 감독 검사 뒤 킬 스위치가 생긴 경우 대체·후속 쓰기도 보내지 않는다.
        if call.method.is_write() && !platform::climate_switches_on() {
            self.disconnect(fd, Lost::Off, Instant::now());
            return;
        }
        if call.method.is_write() {
            let args = &call.args[..usize::from(call.method.argc())];
            if d_climate_wire::permissions(call.method, args) == 0 {
                self.drop_confirm(Instant::now());
                self.finish(dcc4::WHY_REQUEST, 3, Instant::now());
                return;
            }
        }
        if call.method.is_write() && !self.queue.fence.current(role) {
            self.drop_confirm(Instant::now());
            self.finish(dcc4::WHY_EXPIRED, 3, Instant::now());
            return;
        }
        let Some(p) = self.peers.get_mut(&fd) else { return };
        self.next_id = self.next_id.wrapping_add(1);
        let msg = Dcb1::Call {
            call_id: self.next_id,
            caller_role: role,
            svc: call.method.service(),
            method: call.method,
            is_write: call.method.is_write(),
            argc: call.method.argc(),
            args: call.args,
        };
        let mut buf = [0; 64];
        let encoded = msg.encode(&mut buf).ok();
        p.queue(&buf, encoded);
        if purpose == Purpose::Write && self.queue.write_at.is_none() {
            self.queue.write_at = Some(Instant::now());
        }
        self.queue.flight = Some(InFlight {
            sent: false,
            id: self.next_id,
            role,
            call,
            purpose,
            due,
        });
    }
    fn complete_call(&mut self, id: u32, status: i32, valc: u8, vals: [i32; 8], now: Instant) -> bool {
        let Some(f) = self.queue.flight.take() else {
            return false;
        };
        if f.id != id {
            return false;
        }
        if now >= f.due {
            self.finish(dcc4::WHY_TIMEOUT, 3, now);
            return false;
        }
        let value = vals[0];
        let write = f.call.method.is_write();
        if status == status::OK && f.call.method == MethodId::IsNewTempRange {
            if !self.core.range_features(valc, vals) {
                return false;
            }
        } else if status == status::OK && valc != u8::from(!write) {
            return false;
        }
        // 값을 실은 알림 뒤 RECHECK 안에 끝난 게터는 옛 캐시일 수 있다. 쓰기 전 확인과 되읽기도 그 답으로
        // 알림의 값을 덮지 않는다. 덮으면 알림을 보고 누른 다음 명령을 이미 이룬 상태로 잘못 본다.
        let heard = status == status::OK
            && self.rereads.iter().any(|r| r.carried && now < r.due && r.call == f.call);
        if status == status::OK && !write {
            if !heard {
                self.core.read(&f.call, value);
            }
            self.gate.update(f.call.method, Some(value), now);
            self.dirty(now);
        } else if !write {
            self.core.read(&f.call, -1);
            self.gate.update(f.call.method, None, now);
            self.dirty(now);
        }
        if f.call.method == MethodId::GetVrClimateStatus && !heard {
            self.panel.reconcile(&self.core, f.call.args[0], f.purpose == Purpose::Probe, now);
        }
        if f.purpose == Purpose::Probe {
            if let Some(first) = &mut self.first_reads {
                first.retain(|c| *c != f.call);
            }
            // 차가 느려도 다른 조회가 차례를 얻는다. 보는 폰이 쓰지 않는 안전 값은 그 다른 조회에 들어 차례를 미루지 않는다.
            // 쉬기 전에 보낸 조회의 답도 돌아온 폰의 첫 차례를 미루지 않는다.
            let aa = self.demands(CallerRole::Aa, now);
            if GATE_METHODS[..if aa { 5 } else { 2 }].contains(&f.call.method)
                && (!self.refreshing_after_idle || self.first_reads.is_some())
            {
                self.gate_due = self.gate_due.max(Some(now + GATE_GAP / 2));
            }
            if let Some(p) = self.passed.as_mut().filter(|_| !GATE_METHODS.contains(&f.call.method)) {
                p.1 += now.saturating_duration_since(f.due - CALL_TIME);
            }
        }
        if f.purpose == Purpose::Probe && f.call.method == MethodId::IsNewTempRange {
            let more = self.core.confirm_old_panel();
            if let Some(first) = &mut self.first_reads {
                first.extend(more.iter().cloned());
            }
            self.enqueue_reads(more);
        }
        if matches!(f.call.method, MethodId::IsNewTempRange | MethodId::GetTemperatureUnit) {
            let sample = self.core.range_diagnostic();
            if self.range_log != Some(sample) {
                self.range_log = Some(sample);
                let [unit, all, kind, new, ext, evhi, range] = sample;
                storage::alog("DanpungClimate", &format!(
                    "climrange v=1 unit={unit} all={all} type={kind} new={new} ext={ext} evhi={evhi} range={range}"
                ));
            }
        }
        if f.purpose == Purpose::Fallback {
            if let Some(c) = &mut self.queue.confirm {
                c.method = f.call.method;
                c.rc = status;
                if status == status::OK {
                    // 대체 쓰기 뒤에 되읽기 확인을 처음부터 다시 한다.
                    c.round = 0;
                    c.reads.clear();
                    c.next = now + Duration::from_millis(CONFIRM_GAPS[0]);
                } else {
                    c.round = CONFIRM_GAPS.len();
                }
            }
            if status == status::LOCKED {
                self.gate.denied[f.role as usize - 1] = Some(now + FRESH);
            }
            return true;
        }
        if status == status::LOCKED {
            self.gate.denied[f.role as usize - 1] = Some(now + FRESH);
            if f.purpose == Purpose::Write {
                let cmd = self.queue.command.clone();
                self.note_tx_write(f.role, cmd.as_ref(), f.call.method, status, false, now);
            }
            if matches!(
                f.purpose,
                Purpose::Check | Purpose::Write | Purpose::FollowUpCheck
            ) {
                self.finish(WHY_LOCKED, 3, now);
            }
            return true;
        }
        if f.purpose == Purpose::Check && status != status::OK {
            self.finish(
                if GATE_METHODS.contains(&f.call.method) {
                    WHY_LOCKED
                } else {
                    WHY_UNAVAILABLE
                },
                3,
                now,
            );
        }
        if matches!(f.purpose, Purpose::Write | Purpose::FollowUpCheck) {
            let Some(r) = self.queue.request.as_ref() else {
                return true;
            };
            let role = r.role;
            // B-CAN 앞좌석 VR 명령이 Binder에서 실패해도 대체 BCM 요청이 있으면 확인 단계로 넘겨
            // 되읽기 조건이 맞을 때 곧바로 한 번 보낸다(대체 경로는 확인 단계 하나뿐이다).
            let retry = status != status::OK
                && f.purpose == Purpose::Write
                && self
                    .queue
                    .command
                    .as_ref()
                    .is_some_and(|c| c.fallback.is_some());
            if status == status::OK || retry {
                if status == status::OK {
                    self.gate.denied[role as usize - 1] = None;
                }
                if status == status::OK
                    && self
                    .queue
                    .command
                    .as_ref()
                    .is_some_and(|c| c.follow_up.is_some())
                {
                    let fd = r.fd;
                    let due = r.deadline;
                    if now >= due || !self.live(fd) || self.gate.mode(role, now, false) == 0 {
                        self.finish(WHY_UNAVAILABLE, 3, now);
                        return true;
                    }
                    // fan으로 시동된 DATC가 운전석 전용 상태를 다시 제공하는지 확인한다.
                    if f.purpose == Purpose::Write {
                        if self.core.supports(MethodId::GetDriverOnlyValue) {
                            self.issue(
                                role,
                                Call::new(MethodId::GetDriverOnlyValue, &[]),
                                Purpose::FollowUpCheck,
                                due,
                            );
                        } else {
                            self.finish(WHY_UNAVAILABLE, 3, now);
                        }
                        return true;
                    }
                    let Some(call) = self.queue.command.as_mut().and_then(|c| c.follow_up.take())
                    else {
                        return false;
                    };
                    if !matches!(value, 0 | 1) || !self.core.supports(call.method) {
                        self.finish(WHY_UNAVAILABLE, 3, now);
                        return true;
                    } else if value != call.args[1] {
                        self.issue(role, call, Purpose::Write, due);
                        return true;
                    }
                }
                if let Some(command) = self.queue.command.take() {
                    self.queue.confirm = Some(Confirmation {
                        command,
                        step_option: r.step_option,
                        role,
                        started: now,
                        next: now + Duration::from_millis(CONFIRM_GAPS[0]),
                        round: if retry { CONFIRM_GAPS.len() } else { 0 },
                        reads: VecDeque::new(),
                        method: f.call.method,
                        rc: status,
                        fallback_sent: false,
                    });
                }
                self.finish(dcc4::ANSWERED, 1, now);
            } else {
                if f.purpose == Purpose::Write {
                    let cmd = self.queue.command.clone();
                    self.note_tx_write(role, cmd.as_ref(), f.call.method, status, false, now);
                }
                self.finish(WHY_UNAVAILABLE, 3, now);
            }
        }
        true
    }
    fn dispatch(&mut self, now: Instant) {
        let Some(bridge) = self.bridge else { return };
        if self.queue.flight.as_ref().is_some_and(|f| now >= f.due) {
            self.finish(dcc4::WHY_TIMEOUT, 3, now);
            // 응답이 늦은 쓰기를 재송신하지 않는다. 기한을 넘긴 브리지와 다음 세션의 호출 ID를 분리한다.
            self.disconnect(bridge, Lost::Call, now);
            return;
        }
        if self
            .queue
            .request
            .as_ref()
            .is_some_and(|r| now >= r.deadline)
        {
            self.finish(dcc4::WHY_TIMEOUT, 3, now);
        }
        let active = self.has_demand(now);
        if active {
            let mut due = false;
            while let Some(&(at, conditional)) = self.probe_times.front() {
                if now < at { break; }
                self.probe_times.pop_front();
                if conditional && !self.probe_pending() {
                    self.probe_times.clear();
                    break;
                }
                due = true;
            }
            if due {
                self.schedule_probe();
            }
        }
        if self.listener_probe_due.is_some_and(|due| now >= due) {
            self.listener_probe_due = None;
            if self.probe_pending() {
                self.schedule_probe();
                self.listener_probe_after = Some(now + Duration::from_secs(3));
            }
        }
        if self.queue.flight.is_some() {
            return;
        }
        if let Some(r) = &mut self.queue.request {
            let (fd, role, due, op, expected, step_option) =
                (r.fd, r.role, r.deadline, r.op, r.expected, r.step_option);
            if let Some(c) = r.checks.pop_front() {
                if self.core.supports(c.method) {
                    self.issue(role, c, Purpose::Check, due);
                } else {
                    self.finish(
                        if GATE_METHODS.contains(&c.method) {
                            WHY_LOCKED
                        } else {
                            WHY_UNAVAILABLE
                        },
                        3,
                        now,
                    );
                }
                return;
            }
            if !self.live(fd) {
                self.remove(fd, now);
                return;
            }
            let mode = self.gate.mode(role, now, false);
            if mode == 0 {
                self.finish(WHY_LOCKED, 3, now);
                return;
            }
            if self.core.step_option(op) != step_option {
                self.finish(dcc4::ANSWERED, 2, now);
                return;
            }
            match self.core.plan(role, op, expected, mode) {
                Ok(command) if self.core.supports(command.call.method) => {
                    let call = command.call.clone();
                    self.queue.command = Some(command);
                    self.issue(role, call, Purpose::Write, due);
                }
                Ok(_) => self.finish(WHY_UNAVAILABLE, 3, now),
                Err(dcc4::ANSWERED | dcc4::WHY_REQUEST) => self.finish(dcc4::ANSWERED, 2, now),
                Err(why) => self.finish(why, 3, now),
            }
            return;
        }
        if let Some(c) = &mut self.queue.confirm {
            let Some(&actual) = self.core.words(0).get(c.command.field) else {
                // Never schedule a fallback write for an unrepresentable field.
                self.queue.confirm = None;
                return;
            };
            let confirmed = actual == c.command.goal;
            if confirmed {
                self.queue.seen.get_or_insert(now);
            }
            let limit = c.started + Duration::from_millis(2500);
            // B-CAN 앞좌석: VR 명령이 Binder에서 실패했거나 모든 되읽기 회차가 끝났는데 좌석 상태가
            // 목표에 닿지 않았으면 BCM 시트 요청(0x020b 우선, 미지원 시 0x020a)을 한 번만 보낸다.
            let missed = c.rc != status::OK
                || c.command.seat.is_some_and(|(seat, goal)| {
                    let rb = self.core.seat_raw(seat);
                    (0..=15).contains(&rb) && rb != goal
                });
            if !confirmed
                && now < limit
                && !c.fallback_sent
                && c.round >= CONFIRM_GAPS.len()
                && c.reads.is_empty()
                && missed
                // A service change invalidates any delayed BCM fallback, too.
                && self.core.step_option(c.command.op) == c.step_option
                && self.gate.mode(c.role, now, false) != 0
            {
                if let Some(call) = c
                    .command
                    .fallback
                    .take()
                    .filter(|call| self.core.supports(call.method))
                {
                    c.fallback_sent = true;
                    let role = c.role;
                    self.issue(role, call, Purpose::Fallback, (now + CALL_TIME).min(limit));
                    return;
                }
            }
            if (confirmed && now >= c.started + HOLD) || now >= limit {
                if let Some(done) = self.queue.confirm.take() {
                    self.note_tx_write(
                        done.role,
                        Some(&done.command),
                        done.method,
                        done.rc,
                        done.fallback_sent,
                        now,
                    );
                }
            } else {
                if now >= c.next && c.reads.is_empty() {
                    if c.round < CONFIRM_GAPS.len() {
                        c.reads.extend(c.command.readback.iter().cloned());
                        c.round += 1;
                        c.next = CONFIRM_GAPS
                            .get(c.round)
                            .map_or(limit, |ms| now + Duration::from_millis(*ms));
                    } else {
                        c.next = limit;
                    }
                }
                while let Some(call) = c.reads.pop_front() {
                    if self.core.supports(call.method) {
                        let role = c.role;
                        self.issue(role, call, Purpose::Confirm, (now + CALL_TIME).min(limit));
                        return;
                    }
                }
                // 느린 정기 조회가 다음 60/80ms 확인 시각을 가로막지 않게 한다.
                if c.reserves_bridge() {
                    return;
                }
            }
        }
        // 공조를 보는 폰이 없으면 확인용으로 한 번 더 읽지 않는다. 그 사이에 온 알림의 값만 읽는다.
        let mut due = Vec::new();
        self.rereads.retain_mut(|r| {
            if now < r.due {
                return true;
            }
            let more = std::mem::take(&mut r.heard);
            if active || more {
                due.push(r.call.clone());
            }
            r.due = now + RECHECK;
            more
        });
        self.enqueue_reads(due);
        // 쉬었다가 처음 읽는 한 벌은 안전 값이 만료되기 전까지 다음 차례보다 먼저 끝낸다.
        let aa = self.demands(CallerRole::Aa, now);
        let expired = self.gate.older(aa, FRESH, now);
        let hold = self.first_reads.is_some() && !self.gate.older(aa, 2 * GATE_GAP, now);
        if hold {
            // 이렇게 미룬 차례는 늦은 것이 아니므로 한 벌이 끝난 때부터 센다.
            self.gate_due = self.gate_due.max(Some(now));
        }
        let last = expired && !self.renewed && self.first_reads.as_ref().is_some_and(Vec::is_empty);
        if active && (last || !hold && self.gate_due.is_none_or(|t| now >= t)) {
            self.renewed |= last;
            // CP만 볼 때 AA만 쓰는 조회가 이 차례를 늦췄어도 다음 차례는 제때 온다. 쌓이면 셋을 읽는 간격이 1초를 넘는다.
            let due = self.gate_due.unwrap_or(now).min(now);
            let late = !aa && self.gate.ended.is_some_and(|t| t > due);
            let due = if late { due } else { now };
            let next = (due + GATE_GAP).max(now + GATE_GAP / 2);
            let full = self.gate.round(aa, due, next);
            let role = if aa { CallerRole::Aa } else { CallerRole::Cp };
            // 안전 값은 기다리는 다른 조회보다 먼저 읽는다. 차에 없는 서비스는 읽지도 기다리지도 않는다.
            for call in DrivingSafetyGate::reads(role).filter(|c| self.core.supports(c.method)).rev() {
                // 한 벌이 끝나기 전에 만료된 안전 값은 새로 읽고 나서 답한다.
                if let Some(first) = &mut self.first_reads {
                    if expired && !first.contains(&call) {
                        first.push(call.clone());
                    }
                }
                self.probes.retain(|c| *c != call);
                self.probes.push_front(call);
            }
            // CP만 보면 AA만 쓰는 셋은 카메라와 후진 바로 뒤에 선다. 늦어져도 다음 차례의 카메라와 후진이 앞선다.
            // 이 차례가 그 셋 때문에 늦었으면 다른 조회가 읽히지 못했다. 지난번에 앞에 세운 뒤로 그때 기다리던 조회가 아직
            // 남았고 다른 조회가 0.11초도 쓰지 못했을 때도 같다. 그때는 맨 뒤에 세워 굶지 않게 한다.
            if full && !aa {
                let starved = self.passed.take().is_some_and(|p| p.1 < GATE_GAP / 4);
                if !late && !starved {
                    let last = self.probes.iter().rfind(|c| !GATE_METHODS.contains(&c.method));
                    self.passed = last.map(|c| (c.clone(), Duration::ZERO));
                    let at = self.probes.len().min(2);
                    for call in DrivingSafetyGate::reads(CallerRole::Aa).rev().take(3) {
                        if self.core.supports(call.method) && !self.probes.contains(&call) {
                            self.probes.insert(at, call);
                        }
                    }
                }
                self.enqueue_reads(DrivingSafetyGate::reads(CallerRole::Aa));
            }
            self.gate_due = Some(next);
        }
        if active && self.state_due.is_none_or(|t| now >= t) {
            self.enqueue_reads(self.core.state_reads());
            self.state_due = Some(now + FRESH);
        }
        if self.refreshing_after_idle && self.first_reads.is_none() {
            let waiting = self.probes.iter().filter(|c| self.core.supports(c.method));
            self.first_reads = Some(waiting.cloned().collect());
        }
        while let Some(c) = self.probes.pop_front() {
            self.passed.take_if(|p| p.0 == c);
            if self.core.supports(c.method) {
                let role = if GATE_METHODS.contains(&c.method) {
                    CallerRole::Aa
                } else {
                    CallerRole::Cp
                };
                self.issue(role, c, Purpose::Probe, now + CALL_TIME);
                return;
            }
        }
    }
    // Prepare one set of readings per tick. Keep each subscription's
    // permissions, elapsed time limits and last delivered value independent.
    fn publish_changes(&mut self, now: Instant) -> bool {
        let reading = self.reading(now);
        let mut pending = false;
        let mut sent = false;
        for p in self.peers.values_mut().filter(|p| p.subscribed) {
            let Some((role, _)) = p.auth else { continue };
            let snap = self.gate.for_display(reading, role, now);
            if p.last == Some(snap) {
                continue;
            }
            if now < self.next_event {
                pending = true;
                continue;
            }
            p.client(Dcl1::Evt {
                seq: self.seq,
                caps_mask: snap.0,
                words: snap.1,
            });
            if let Some(old) = p.last.filter(|_| !sent) {
                let own = self.queue.confirm.is_some();
                note_change(self.seq, &old.1, &snap.1, own, &mut self.heard, now);
            }
            p.last = Some(snap);
            sent = true;
        }
        if sent {
            self.seq = self.seq.wrapping_add(1);
            self.next_event = now + EVT_RATE;
        }
        pending
    }

    fn tick(&mut self, now: Instant) -> Option<Instant> {
        let dead: Vec<_> = self
            .peers
            .iter()
            .filter(|(&fd, p)| {
                p.failed || self.bridge != Some(fd) && p.auth.is_none() && now >= p.hello_due
            })
            .map(|(&fd, p)| (fd, if p.failed { Lost::Write } else { Lost::Hello }))
            .collect();
        for (fd, why) in dead {
            self.disconnect(fd, why, now);
        }
        self.dispatch(now);
        // The normal write/confirmation path retains priority. Replies are
        // bound to the Peer itself; a reused fd cannot inherit a request.
        // Only the first set after the pause counts. Later rounds may keep the queue busy for ever.
        let whole = self.refreshing_after_idle;
        let refreshed = self.first_reads.as_ref().is_some_and(Vec::is_empty)
            && (self.renewed || !self.gate.older(self.demands(CallerRole::Aa, now), FRESH, now));
        if refreshed || !self.has_demand(now) {
            self.refreshing_after_idle = false;
            self.first_reads = None;
        }
        let mut resumed = Vec::new();
        for (&fd, p) in &mut self.peers {
            if let (Some((id, due)), Some((role, _))) = (p.resume_read, p.auth) {
                // 안전 값만 기다린 폰에는 그 한 차례가 끝나면 답한다.
                let ready = if whole { refreshed } else { !self.gate.older(role == CallerRole::Aa, 2 * GATE_GAP, now) };
                if ready || now >= due || self.bridge.is_none() {
                    p.resume_read = None;
                    resumed.push((fd, id));
                }
            }
        }
        for (fd, id) in resumed {
            if self.bridge.is_none() {
                self.reply(fd, id, WHY_UNAVAILABLE, 3, now);
            } else if refreshed || !whole {
                // 안전 값만 늦었으면 거절하지 않는다. 공조 값은 새것이므로 조작만 막아 답한다.
                self.reply(fd, id, dcc4::ANSWERED, 0, now);
            } else {
                self.reply(fd, id, dcc4::WHY_TIMEOUT, 3, now);
            }
        }
        if self.probe_due
            && self.bridge.is_some()
            && self.probes.is_empty()
            && self.queue.flight.is_none()
            && self.queue.request.is_none()
            && self.queue.confirm.is_none()
        {
            self.probe_due = false;
            self.emit_probe();
        }
        if self.cache_due.is_some_and(|t| now >= t) {
            self.disk.save(&self.core.cache);
            self.cache_due = None;
        }
        let subscribed = self.peers.values().any(|p| p.subscribed);
        let pending = subscribed && !self.refreshing_after_idle && self.publish_changes(now);
        let mut next = self.cache_due;
        let mut wake = |time: Instant| {
            next = Some(next.map_or(time, |t| t.min(time)));
        };
        if pending {
            wake(self.next_event);
        }
        if let Some(f) = &self.queue.flight {
            wake(f.due);
        }
        if let Some(r) = &self.queue.request {
            wake(r.deadline);
        }
        for (_, t) in self.peers.values().filter_map(|p| p.resume_read) {
            wake(t);
        }
        let active = self.has_demand(now);
        if active {
            if let Some((t, _)) = self.probe_times.front() {
                wake(*t);
            }
        }
        if let Some(t) = self.listener_probe_due {
            wake(t);
        }
        if self.queue.flight.is_none() {
            let reserved = self
                .queue
                .confirm
                .as_ref()
                .is_some_and(Confirmation::reserves_bridge);
            if self.queue.request.is_some() || (!reserved && !self.probes.is_empty()) {
                wake(now);
            }
            if let Some(c) = &self.queue.confirm {
                wake(c.next);
            }
            // 확인 중인 명령이 브리지를 쓰면 그 명령이 끝난 뒤 읽는다.
            if let Some(t) = self.rereads.iter().map(|r| r.due).min().filter(|_| !reserved) {
                wake(t);
            }
            if !reserved && active {
                if let Some(t) = self.gate_due {
                    wake(t);
                }
                if let Some(t) = self.state_due {
                    wake(t);
                }
            }
        }
        if let Some(c) = &self.queue.confirm {
            if now < c.started + HOLD {
                wake(c.started + HOLD);
            }
        }
        for (_, p) in self
            .peers
            .iter()
            .filter(|(&fd, p)| self.bridge != Some(fd) && p.auth.is_none())
        {
            wake(p.hello_due);
        }
        // 브리지 조회가 지연되어도 CAN_WRITE 스냅샷의 1초 TTL은 만료된다.
        if subscribed {
            for (_, t) in self.gate.values.iter().flatten() {
                if *t + FRESH > now {
                    wake(*t + FRESH);
                }
            }
            for &t in self.gate.denied.iter().flatten() {
                if t > now {
                    wake(t);
                }
            }
        }
        next
    }
    fn peer_ready(&mut self, poll: &PollFd, now: Instant, batch: &mut input::FrameBatch) {
        let fd = poll.fd;
        if let Some(p) = self.peers.get_mut(&fd) {
            if poll.revents & IN != 0 {
                match batch.read(&mut p.socket, p.proto, &mut p.input) {
                    Ok(frames) => {
                        for f in frames {
                            if !self.frame(fd, f, Instant::now()) {
                                self.disconnect(fd, Lost::Data, now);
                                return;
                            }
                        }
                    }
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                        ) => (),
                    Err(e) => {
                        let invalid = e.kind() == io::ErrorKind::InvalidData;
                        self.disconnect(fd, if invalid { Lost::Data } else { Lost::Closed }, now);
                        return;
                    }
                }
            }
        }
        // A bridge has at most one DCB1 call pending. Check the owner again after POLLOUT.
        // A partially transmitted call has unknown effect: never truncate or replay that frame.
        if self.bridge == Some(fd) && self.queue.flight.as_ref().is_some_and(|f|
            !f.sent && f.call.method.is_write()
            && (!self.queue.fence.current(f.role) || !platform::climate_switches_on())) {
            if let Some(p) = self.peers.get_mut(&fd) { p.output.clear(); }
            self.queue.flight = None;
            self.drop_confirm(now);
            // 이 쓰기는 차량에 보내지 않았으므로 기록하지 않는다.
            self.queue.write_at = None;
            self.finish(dcc4::WHY_EXPIRED, 3, now);
        }
        if let Some(p) = self.peers.get_mut(&fd) {
            if !p.output.is_empty() && poll.revents & (IN | OUT) != 0 {
                match p.socket.write(&p.output) {
                    Ok(0) => p.failed = true,
                    Ok(n) => {
                        if self.bridge == Some(fd) {
                            if let Some(f) = self.queue.flight.as_mut() {f.sent = true;}
                        }
                        p.output.drain(..n);
                    }
                    Err(e)
                        if matches!(
                            e.kind(),
                            io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                        ) => (),
                    Err(_) => p.failed = true,
                }
            }
            if p.failed || poll.revents & !(IN | OUT) != 0 {
                let why = if p.failed { Lost::Write } else { Lost::Closed };
                self.disconnect(fd, why, now);
            }
        }
    }
}

struct RetiringBinder {
    child: platform::BinderChild,
    _socket: Option<UnixStream>,
    term_at: Instant,
    kill_at: Instant,
    term_sent: bool,
    why: Lost,
    life: Duration,
}
impl RetiringBinder {
    fn reap(&mut self, now: Instant) -> Option<(i32, i32)> {
        let end = self.child.status();
        if end.is_some() {
            return end;
        }
        if now >= self.kill_at {
            self.child.kill();
            self.term_sent = true;
        } else if !self.term_sent && now >= self.term_at {
            self.child.terminate();
            self.term_sent = true;
        }
        None
    }
}

struct BinderRuntime {
    // 마지막 값은 스폰 시 epoch다. HELLO 직후 같은 poll에서 끊겨도 성공을 식별한다.
    child: Option<(platform::BinderChild, RawFd, u32)>,
    retiring: Option<RetiringBinder>,
    fixture: bool,
    retry_at: Instant,
    failures: usize,
    wrapper: platform::WrapperMonitor,
    check_at: Instant,
    switches_on: bool,
    primary: super::primary::Supervisor,
    published: Option<bool>,
    status: Probe,
    status_retry: Option<Instant>,
    stage: &'static str,
    launches: u32,
    born: Instant,
    exits: TxRing,
}
impl BinderRuntime {
    fn new(fixture: bool, now: Instant) -> Self {
        Self {
            child: None,
            retiring: None,
            fixture,
            retry_at: now,
            failures: 0,
            wrapper: platform::WrapperMonitor::new(now),
            check_at: now,
            switches_on: false,
            primary: super::primary::Supervisor::default(),
            published: None,
            status: Probe::bridge(),
            status_retry: None,
            stage: "",
            launches: 0,
            born: now,
            exits: TxRing::exits(),
        }
    }
    fn publish(&mut self, enabled: bool) {
        if self.published != Some(enabled)
            && crate::prop::set(
                "sys.danpung.d.climate",
                if enabled { "dcore" } else { "off" },
            )
            .is_ok()
        {
            self.published = Some(enabled);
        }
    }
    fn transition(&mut self, stage: &'static str, rc: i32) {
        let now = Instant::now();
        if self.stage != stage || self.status_retry.is_some_and(|t| now >= t) {
            self.status.emit(&format!(
                "v=1 side=dcore stage={stage} rc={rc} n={}",
                self.launches
            ));
            self.status_retry = None;
            self.stage = stage;
        }
        if self.status.failed() {
            self.status_retry.get_or_insert(now + Duration::from_secs(1));
        }
    }
    fn retry(&mut self, now: Instant) {
        const DELAYS: [u64; 7] = [200, 500, 1000, 2000, 5000, 15000, 30000];
        let delay = DELAYS.get(self.failures).copied().unwrap_or(30_000);
        self.retry_at = now + Duration::from_millis(delay);
        self.failures = self.failures.saturating_add(1).min(DELAYS.len() - 1);
        self.transition("retry", -1);
    }
    fn retire(&mut self, server: &mut Server, why: Lost, now: Instant) {
        if let Some((child, fd, _)) = self.child.take() {
            let why = server.lost.take().unwrap_or(why);
            if server.peers.get(&fd).is_some_and(|p| p.cred.is_none()) {
                server.remove(fd, now);
            }
            self.retiring = Some(RetiringBinder {
                child,
                _socket: server.closing_socket.take(),
                // 운영 중 재시작은 Java의 세 차례 detach(사이 100ms)를 허용한다.
                term_at: now + Duration::from_millis(350),
                kill_at: now + Duration::from_millis(400),
                term_sent: false,
                why,
                life: now.saturating_duration_since(self.born),
            });
        }
    }
    fn shutdown(&mut self, server: &mut Server) {
        let now = Instant::now();
        self.retire(server, Lost::Off, now);
        self.publish(false);
        self.transition("off", 0);
        self.wrapper.cancel();
        // 서비스 감독자가 SIGTERM 뒤 최대 75ms에 DCore를 종료할 수 있다.
        if let Some(mut child) = self.retiring.take() {
            child.term_at = child.term_at.min(now + Duration::from_millis(35));
            child.kill_at = child.kill_at.min(now + Duration::from_millis(55));
            while child.reap(Instant::now()).is_none() {
                std::thread::sleep(Duration::from_millis(2));
            }
        }
    }
    fn step(&mut self, server: &mut Server, now: Instant) -> Instant {
        if self.child.as_ref().is_some_and(|(_, _, epoch)| *epoch != server.epoch) {
            self.failures = 0;
        }
        let check = now >= self.check_at;
        if check {
            self.switches_on = platform::climate_switches_on();
            // Reuse this existing lifecycle check. No separate wake-up during parking.
            if self.switches_on && server.bridge.is_some() && server.hub_epoch != crate::hub::epoch() {
                server.publish_clients();
            }
            self.check_at = now + Duration::from_millis(500);
        }
        let mut next_gate = if self.fixture {
            self.check_at
        } else {
            self.wrapper.step(now).min(self.check_at)
        };
        if let Some(retiring) = &mut self.retiring {
            if let Some((code, sig)) = retiring.reap(now) {
                self.exits.record(&format!(
                    "v=1 side=dcore stage=exit why={} code={code} sig={sig} killed={} life={} up={} n={}",
                    retiring.why as u8,
                    retiring.term_sent as u8,
                    retiring.life.as_millis() as u64,
                    crate::hub::clock_ms().unwrap_or(0) / 1000,
                    self.launches
                ));
                self.retiring = None;
            } else {
                next_gate = next_gate.min(now + Duration::from_millis(20));
            }
        }
        let wrapper = if self.fixture {
            Some(true)
        } else {
            self.wrapper.enabled
        };
        if check || wrapper != Some(true) {
            self.primary.update(!self.fixture && wrapper == Some(true) && self.switches_on, now);
        }
        if self.switches_on && wrapper.is_none() {
            self.transition("waiting", 0);
            return next_gate;
        }
        if !self.switches_on || wrapper == Some(false) {
            if self.fixture {
                if let Some(fd) = server.bridge {
                    server.remove(fd, now);
                }
            }
            if self.child.is_some() {
                self.retire(server, Lost::Off, now);
                next_gate = next_gate.min(now + Duration::from_millis(20));
            }
            self.publish(false);
            self.transition("off", 0);
            return next_gate;
        }
        if self.fixture {
            self.publish(true);
            self.transition(
                if server.bridge.is_some() {
                    "hello"
                } else {
                    "waiting"
                },
                0,
            );
            return next_gate;
        }
        if self.retiring.is_some() {
            return next_gate;
        }
        if let Some((child, fd, _)) = &mut self.child {
            let fd = *fd;
            // 같은 poll 회차에 회수된 FD 번호가 새 DCL1 앱에 재배정될 수 있다.
            let attached = server.peers.get(&fd).is_some_and(|p| p.cred.is_none());
            if !attached || (check && child.exited()) {
                self.retire(server, Lost::Exited, now);
                self.retry(now);
                return next_gate.min(now + Duration::from_millis(20));
            } else {
                if server.bridge == Some(fd) {
                    self.transition("hello", 0);
                }
                if check {
                    self.publish(true);
                }
                return next_gate;
            }
        }
        if now >= self.retry_at {
            if !platform::climate_switches_on() {
                self.check_at = now;
                return now;
            }
            self.publish(true);
            if let Ok((child, socket)) = platform::BinderChild::spawn() {
                let fd = socket.as_raw_fd();
                // 냉간 Dalvik 시작·OEM 콜백 등록을 포함한 HELLO 기한.
                server.peers.insert(
                    fd,
                    Peer::new(
                        socket,
                        Protocol::Dcb1,
                        None,
                        Instant::now() + Duration::from_secs(10),
                    ),
                );
                self.child = Some((child, fd, server.epoch));
                self.born = Instant::now();
                self.launches = self.launches.saturating_add(1);
                self.transition("spawn", 0);
                return next_gate;
            }
            self.retry(Instant::now());
        }
        next_gate.min(self.retry_at)
    }
}
impl Drop for BinderRuntime {
    fn drop(&mut self) {
        self.child.take();
        self.publish(false);
        self.transition("off", 0);
    }
}

// A one-way, root-only snapshot. No requests are parsed, no command or
// subscription is issued and a slow reader cannot hold the climate loop.
fn diagnostic_name() -> String {
    let mut name = "kr.danpung.seat-report-v1".to_owned();
    if let Ok(suffix) = std::env::var("DANPUNG_CLIMATE_SOCKET_SUFFIX") {
        name.push('.');
        name.push_str(&suffix);
    }
    name
}

fn diagnostic_listener() -> io::Result<std::os::unix::net::UnixListener> {
    use std::os::{linux::net::SocketAddrExt, unix::net::{SocketAddr, UnixListener}};
    let addr = SocketAddr::from_abstract_name(diagnostic_name())?;
    let listener = UnixListener::bind_addr(&addr)?;
    listener.set_nonblocking(true)?;
    Ok(listener)
}

fn unavailable(reason: &str) -> String {
    format!("seat.backend=none\nseat.driver.reason={reason}\nseat.passenger.reason={reason}\nseat.rear_left.reason={reason}\nseat.rear_right.reason={reason}\n")
}

// Keep the diagnostic format and bounded stream buffer off the normal command path.
#[inline(never)]
fn report(server: &Server, now: Instant) -> String {
    if !platform::climate_switches_on() {
        return unavailable("disabled");
    }
    if server.bridge.is_none() {
        return unavailable("unavailable");
    }
    let write = |role| {
        let gate = server.gate.mode(role, now, true);
        !server.refreshing_after_idle && server.core.words(gate)[word::CAN_WRITE] > 0
    };
    server.core.seat_report(now, write(CallerRole::Aa), write(CallerRole::Cp))
}

#[inline(never)]
fn current_report() -> Option<String> {
    let stream = platform::local_reader(diagnostic_name().as_bytes()).ok()?;
    if !platform::root_peer(&stream) { return None; }
    read_report(stream)
}

#[inline(never)]
fn read_report(mut stream: std::os::unix::net::UnixStream) -> Option<String> {
    let mut buf = [0u8; super::REPORT_MAX];
    let mut used = 0usize;
    let deadline = Instant::now().checked_add(Duration::from_millis(70))?;
    let text = loop {
        let rest = deadline.checked_duration_since(Instant::now())?;
        if rest.is_zero() || used == buf.len() { return None; }
        platform::wait(&mut [PollFd::new(stream.as_raw_fd(), IN)], rest.as_millis().max(1) as i32).ok()?;
        let n = stream.read(buf.get_mut(used..)?).ok()?;
        if n == 0 { return None; }
        used = used.checked_add(n)?;
        let slice = buf.get(..used)?;
        if slice.ends_with(b"\nend\n") { break std::str::from_utf8(slice).ok()?; }
    };
    let body = text.strip_prefix("DPS1\n")?.strip_suffix("end\n")?;
    (body.starts_with("seat.backend=") && body.ends_with('\n')
        && body.lines().all(|line| line.starts_with("seat.") && line.len() < 72
            && line.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b".=_-".contains(&b))))
        .then(|| body.to_owned())
}

pub(crate) fn diagnostic() -> String {
    if !platform::climate_switches_on() {
        return unavailable("disabled");
    }
    current_report().unwrap_or_else(|| unavailable("unavailable"))
}

pub fn serve() -> io::Result<()> {
    let fixture = platform::external_bridge_fixture();
    let bound = Bound::new(fixture)?;
    let reports = diagnostic_listener().ok();
    let signal = platform::signal_fd()?;
    storage::start();
    let mut binder = BinderRuntime::new(fixture, Instant::now());
    let mut server = Server::new();
    // The descriptors are rebuilt every turn. Reuse capacity, never revents.
    let mut fds = Vec::with_capacity(bound.sockets.len() + 6);
    let mut batch = input::FrameBatch::new();
    let result = loop {
        let now = Instant::now();
        let next = server.tick(now);
        let supervise_at = binder.step(&mut server, now);
        let timeout = next
            .map_or(supervise_at, |t| t.min(supervise_at))
            .saturating_duration_since(Instant::now())
            .as_micros()
            .div_ceil(1000)
            .min(i32::MAX as u128) as i32;
        fds.clear();
        fds.push(PollFd::new(signal, IN));
        fds.extend(
            bound
                .sockets
                .iter()
                .map(|(_, s)| PollFd::new(s.as_raw_fd(), IN)),
        );
        fds.extend(
            server
                .peers
                .iter()
                .map(|(&fd, p)| PollFd::new(fd, IN | if p.output.is_empty() { 0 } else { OUT })),
        );
        if let Some(listener) = &reports {
            fds.push(PollFd::new(listener.as_raw_fd(), IN));
        }
        if let Err(e) = platform::wait(&mut fds, timeout) {
            if e.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            break Err(e);
        }
        let report_ready = reports.is_some() && fds.pop().is_some_and(|p| p.revents & IN != 0);
        let Some((signal, sockets)) = fds.split_first() else {
            break Err(io::ErrorKind::InvalidData.into());
        };
        if signal.revents != 0 {
            break Ok(());
        }
        let Some((listeners, peers)) = sockets.split_at_checked(bound.sockets.len()) else {
            break Err(io::ErrorKind::InvalidData.into());
        };
        let now = Instant::now();
        // 기존 fd 이벤트를 먼저 소비해야 같은 poll 주기에 새로 수락한 fd와 충돌하지 않는다.
        for p in peers {
            if p.revents != 0 {
                server.peer_ready(p, now, &mut batch);
            }
        }
        if let Some(listener) = reports.as_ref().filter(|_| report_ready) {
            if let Ok((mut stream, cred)) = platform::accept(listener) {
                if cred.uid == 0 && cred.gid == 0 {
                    let snapshot = report(&server, now);
                    if snapshot.len() + 9 <= super::REPORT_MAX {
                        let _ = stream.write_all(format!("DPS1\n{snapshot}end\n").as_bytes());
                    }
                }
            }
        }
        for (poll, (proto, listener)) in listeners.iter().zip(&bound.sockets) {
            if poll.revents & IN == 0 {
                continue;
            }
            if let Ok((socket, cred)) = platform::accept(listener) {
                if server.peers.len() >= 32 {
                    continue;
                }
                server.peers.insert(
                    socket.as_raw_fd(),
                    Peer::new(socket, *proto, Some(cred), now + Duration::from_millis(350)),
                );
            }
        }
    };
    binder.shutdown(&mut server);
    storage::flush();
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fresh_oem_state_and_caller_role_control_writes() {
        let t = Instant::now();
        let mut gate = DrivingSafetyGate {
            kr: false,
            values: [None; 5],
            denied: [None; 2],
            full: None,
            ended: None,
        };
        for (m, value) in GATE_METHODS.into_iter().zip([0, 0, 1, 0, 0]) {
            gate.update(m, Some(value), t);
        }
        assert_eq!(gate.mode(CallerRole::Aa, t, true), 1);
        assert_eq!(gate.mode(CallerRole::Aa, t + FRESH, true), 0);
        gate.update(MethodId::GetVehicleSpeed, Some(5), t);
        assert_eq!(gate.mode(CallerRole::Aa, t, true), 0);
        assert_eq!(gate.mode(CallerRole::Cp, t, true), 1);
        gate.kr = true;
        assert_eq!(gate.mode(CallerRole::Aa, t, true), 2);
        gate.update(MethodId::GetStatus, None, t);
        assert_eq!(gate.mode(CallerRole::Aa, t, true), 0);
        gate.update(MethodId::GetStatus, Some(0), t);
        gate.denied[0] = Some(t + FRESH);
        assert_eq!(gate.mode(CallerRole::Aa, t, true), 0);
        assert_eq!(gate.mode(CallerRole::Cp, t, true), 1);
        gate.update(MethodId::IsReverseStatus, Some(1), t);
        assert_eq!(gate.mode(CallerRole::Aa, t, false), 0);
        assert_eq!(gate.mode(CallerRole::Cp, t, false), 0);
        gate.clear();
        assert_eq!(gate.mode(CallerRole::Cp, t, true), 0);
    }
}

#[cfg(test)]
mod seat_tests {
    use super::super::domain::DetectedCache;
    use super::*;
    use d_climate_wire::dcc4::ops;
    use std::path::{Path, PathBuf};

    const ON: i32 = 12;
    const FAN: i32 = 5;
    const TEMP: i32 = 2;
    const SYNC: i32 = 22;

    fn scratch(tag: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("dclimate-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }
    fn server(dir: &Path) -> Server {
        let core = ClimateStateCore::new(DetectedCache::default());
        Server::with(
            Cache::at(dir.join("d_climate.detected")),
            core,
            Probe::at(dir.join("d_climate.probe")),
            TxRing::at(dir.join("d_climate.txring")),
        )
    }
    fn peer(s: &mut Server, proto: Protocol) -> (RawFd, UnixStream) {
        let (ours, theirs) = UnixStream::pair().unwrap();
        let pid = std::process::id() as i32;
        let start = s.ids.start(pid).unwrap();
        let fd = ours.as_raw_fd();
        s.peers.insert(
            fd,
            Peer {
                socket: ours,
                proto,
                cred: Some(Cred {
                    pid,
                    uid: 0,
                    gid: 0,
                }),
                auth: Some((CallerRole::Cp, start)),
                hello_due: Instant::now(),
                input: Vec::new(),
                output: Vec::new(),
                failed: false,
                subscribed: false,
                demand_until: None,
                resume_read: None,
                last: None,
            },
        );
        (fd, theirs)
    }
    fn read(s: &mut Server, m: MethodId, v: i32) {
        s.core.read(&Call::new(m, &[]), v);
    }
    fn status(s: &mut Server, flag: i32, v: f32) {
        s.core
            .read(&Call::new(MethodId::GetVrClimateStatus, &[flag]), v.to_bits() as i32);
    }
    #[test]
    fn helper_loss_keeps_the_first_reason_and_ignores_app_clients() {
        let dir = scratch("lost");
        let mut s = server(&dir);
        let mut batch = input::FrameBatch::new();
        let start = Instant::now();
        let overdue = start + Duration::from_secs(10);
        for why in [Lost::Hello, Lost::Call, Lost::Data, Lost::Closed, Lost::Write] {
            for app in [false, true] {
                let (ours, mut theirs) = UnixStream::pair().unwrap();
                ours.set_nonblocking(true).unwrap();
                let fd = ours.as_raw_fd();
                let cred = app.then_some(Cred { pid: 1, uid: 0, gid: 0 });
                s.peers.insert(fd, Peer::new(ours, Protocol::Dcb1, cred, overdue));
                let ready = PollFd { fd, events: IN, revents: IN };
                match why {
                    Lost::Hello => {
                        s.tick(overdue - Duration::from_millis(1));
                        assert!(s.peers.contains_key(&fd));
                        s.tick(overdue);
                    }
                    Lost::Call => {
                        s.bridge = Some(fd);
                        s.issue(CallerRole::Cp, Call::new(MethodId::IsRearViewOn, &[]), Purpose::Probe, start);
                        s.dispatch(start);
                        // 뒤따르는 연결 끊김은 결과이므로 이유를 바꾸지 않는다.
                        s.disconnect(fd, Lost::Closed, start);
                    }
                    Lost::Data => {
                        theirs.write_all(b"not a DCB1 frame").unwrap();
                        s.peer_ready(&ready, start, &mut batch);
                    }
                    Lost::Closed => {
                        drop(theirs);
                        s.peer_ready(&ready, start, &mut batch);
                    }
                    _ => {
                        s.peers.get_mut(&fd).unwrap().failed = true;
                        s.tick(start);
                    }
                }
                assert!(!s.peers.contains_key(&fd), "{why:?}");
                assert_eq!(s.lost.take(), (!app).then_some(why));
                s.closing_socket = None;
            }
        }
        std::fs::remove_dir_all(dir).unwrap();
    }
    /// 캐스퍼형 차량: USM 시트 0, BCM 운전석 3단 열선·동승석 2단 열선, 상태는 모두 꺼짐.
    fn casper(s: &mut Server) {
        s.core.bridge(u64::MAX, 255);
        for (m, v) in [
            (MethodId::IsSetAllDatcResp, 1),
            (MethodId::GetTemperatureUnit, 1),
            (MethodId::IsNewTempRange, 1),
            (MethodId::GetDriverOnlyValue, 0),
            (MethodId::SupportARearLockSettings, 0),
            (MethodId::GetVrSeatDrvOption, 0),
        ] {
            read(s, m, v);
        }
        s.core.read(&Call::new(MethodId::GetVrStatus, &[0x52]), 0);
        for (flag, v) in [(ON, 1.0), (FAN, 4.0), (TEMP, 22.0), (SYNC, 0.0)] {
            status(s, flag, v);
        }
        let usm = [
            MethodId::GetFrontSeatHeatDrvOption,
            MethodId::GetFrontSeatHeatAstOption,
            MethodId::GetRearSeatHeatLeftOption,
            MethodId::GetRearSeatHeatRightOption,
        ];
        let bcm = [
            (MethodId::GetDrvSeatHeatOption, 2),
            (MethodId::GetAstSeatHeatOption, 1),
            (MethodId::GetRlSeatHeatOption, 0),
            (MethodId::GetRrSeatHeatOption, 0),
            (MethodId::GetDrvSeatHeatState, 2),
            (MethodId::GetAstSeatHeatState, 2),
            (MethodId::GetRlSeatHeatState, 0),
            (MethodId::GetRrSeatHeatState, 0),
        ];
        for m in usm {
            read(s, m, 0);
        }
        for (m, v) in bcm {
            read(s, m, v);
        }
    }
    fn answer(s: &mut Server, now: Instant, status: i32, value: i32) -> (MethodId, [i32; 8], Purpose) {
        let f = s.queue.flight.as_ref().expect("in flight");
        let (id, call, purpose) = (f.id, f.call.clone(), f.purpose);
        let valc = u8::from(status == status::OK && !call.method.is_write());
        assert!(s.complete_call(id, status, valc, [value; 8], now));
        (call.method, call.args, purpose)
    }
    fn begin(s: &mut Server, client: RawFd, now: Instant) {
        s.gate.update(MethodId::IsRearViewOn, Some(0), now);
        s.gate.update(MethodId::IsReverseStatus, Some(0), now);
        s.gate_due = Some(now + Duration::from_secs(3600));
        s.state_due = Some(now + Duration::from_secs(3600));
        s.queue.request = Some(Request {
            fd: client,
            role: CallerRole::Cp,
            id: 7,
            op: ops::SET_DRIVER_HEAT,
            expected: 2,
            step_option: s.core.step_option(ops::SET_DRIVER_HEAT),
            deadline: now + CALL_TIME,
            checks: VecDeque::new(),
        });
        s.dispatch(now);
    }
    /// 확인 회차를 모두 돌리며 되읽기 값을 돌려준다. 마지막 시각을 반환한다.
    fn rounds(s: &mut Server, mut t: Instant, readback: i32) -> Instant {
        for _ in 0..CONFIRM_GAPS.len() {
            // 각 회차의 예정 시각에 정확히 깨운다(운전 안전 판독 1초 유효 범위 안).
            t = t.max(s.queue.confirm.as_ref().expect("confirming").next);
            s.dispatch(t);
            let (method, _, purpose) = answer(s, t, status::OK, readback);
            assert_eq!(
                (method, purpose),
                (MethodId::GetDrvSeatHeatState, Purpose::Confirm)
            );
        }
        t
    }

    #[test]
    fn closed_rail_without_bridge_answers_unavailable_and_never_calls_oem() {
        let dir = scratch("closed");
        let mut s = server(&dir);
        let (client, _keep) = peer(&mut s, Protocol::Dcl1);
        let now = Instant::now();
        let (caps, words) = s.snapshot(CallerRole::Cp, now);
        assert_eq!(
            (caps, words[word::STATUS], words[word::WHY], words[word::CAN_WRITE]),
            (0, 3, WHY_UNAVAILABLE, 0)
        );
        let mut buf = [0; 64];
        let n = Dcl1::Req {
            req_id: 3,
            dcc4_op: ops::SET_DRIVER_HEAT,
            expected: 1,
            deadline_ms: 600,
        }
        .encode(&mut buf)
        .unwrap();
        assert!(s.frame(client, &buf[..n], now));
        assert!(s.queue.request.is_none() && s.queue.flight.is_none());
        let out = &s.peers[&client].output;
        match Dcl1::decode(out) {
            Ok(Dcl1::Rep { req_id: 3, why, words }) => {
                assert_eq!((why, words[word::STATUS]), (WHY_UNAVAILABLE, 3));
            }
            other => panic!("{other:?}"),
        }
        s.tick(now);
        assert!(!dir.join("d_climate.probe").exists(), "브리지 없이는 수집기를 쓰지 않는다");
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn non_seat_confirmation_releases_the_transaction_clock() {
        let dir = scratch("write-clock");
        let mut s = server(&dir);
        let t = Instant::now();
        let cmd = Command {
            op: ops::FAN_UP,
            field: word::FAN,
            goal: 2,
            seat: None,
            call: Call::new(MethodId::SetVrClimateStatus, &[5, 3, 0]),
            follow_up: None,
            fallback: None,
            readback: Vec::new(),
        };
        s.queue.write_at = Some(t);
        s.note_tx_write(
            CallerRole::Aa,
            Some(&cmd),
            cmd.call.method,
            0,
            false,
            t + HOLD,
        );
        assert!(s.queue.write_at.is_none());
        assert!(!dir.join("d_climate.txring").exists());
        let _ = std::fs::remove_dir_all(dir);
    }

    /// 답이 오지 않은 쓰기와 확인 중에 브리지가 끝난 쓰기도 한 줄씩 남는다. 쓰기 전에 거절되면 남지 않는다.
    #[test]
    fn a_write_the_car_never_answers_is_recorded_once() {
        let dir = scratch("write-lost");
        let mut s = server(&dir);
        let (bridge, _b) = peer(&mut s, Protocol::Dcb1);
        let (client, _c) = peer(&mut s, Protocol::Dcl1);
        s.bridge = Some(bridge);
        casper(&mut s);
        let ring = || std::fs::read_to_string(dir.join("d_climate.txring")).unwrap_or_default();
        let t = Instant::now();
        begin(&mut s, client, t);
        assert!(s.queue.flight.as_ref().unwrap().call.method.is_write());
        s.dispatch(t + CALL_TIME);
        assert!(s.bridge.is_none() && s.queue.request.is_none());
        let line = ring();
        assert!(line.starts_with("v=1 seq=1 role=2 ") && line.contains(" rc=5 ") && line.ends_with(" car=-1\n"), "{line}");
        let (bridge, _b) = peer(&mut s, Protocol::Dcb1);
        s.bridge = Some(bridge);
        casper(&mut s);
        begin(&mut s, client, t);
        answer(&mut s, t, status::OK, 0);
        assert!(s.queue.confirm.is_some());
        s.remove(bridge, t + HOLD);
        let lines = ring();
        let last = lines.lines().last().unwrap();
        assert!(last.starts_with("v=1 seq=2 ") && last.contains(" rc=0 ") && last.ends_with(" car=-1"), "{lines}");
        let (bridge, _b) = peer(&mut s, Protocol::Dcb1);
        s.bridge = Some(bridge);
        casper(&mut s);
        begin(&mut s, client, t);
        s.queue.flight = None;
        s.queue.write_at = None;
        s.finish(dcc4::WHY_EXPIRED, 3, t);
        assert_eq!(s.tx_seq, 2);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn stale_client_and_failed_encoder_do_not_start_work_or_emit_prefixes() {
        let dir = scratch("stale-client");
        let mut s = server(&dir);
        let now = Instant::now();
        s.state_due = Some(now);
        assert_eq!(s.renew_demand(-1, now), None);
        assert!(!s.refreshing_after_idle && s.gate_due.is_none());
        assert!(!s.frame(-1, &[], now));
        let (fd, _keep) = peer(&mut s, Protocol::Dcl1);
        let p = s.peers.get_mut(&fd).unwrap();
        for length in [None, Some(0), Some(3), Some(usize::MAX)] {
            p.failed = false;
            p.queue(&[0u8;2], length);
            assert!(p.failed && p.output.is_empty());
        }
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn subscriber_events_never_share_aa_and_cp_write_access() {
        let dir = scratch("subscriber-access");
        let mut s = server(&dir);
        let (bridge, _keep) = peer(&mut s, Protocol::Dcb1);
        let (aa, _aa) = peer(&mut s, Protocol::Dcl1);
        let (cp, _cp) = peer(&mut s, Protocol::Dcl1);
        s.bridge = Some(bridge);
        s.core.bridge(u64::MAX, 255);
        for (fd, role) in [(aa, CallerRole::Aa), (cp, CallerRole::Cp)] {
            let p = s.peers.get_mut(&fd).unwrap();
            p.subscribed = true;
            p.auth.as_mut().unwrap().0 = role;
        }
        let t = Instant::now();
        let mut step = 0;
        for kr in [false, true] {
            s.gate.kr = kr;
            for values in [[0, 0, 1, 0, 0], [0, 0, 0, 45, 1], [1, 0, 1, 0, 0], [0, 1, 1, 0, 0]] {
                for denied in 0..4 {
                    step += 1;
                    let now = t + EVT_RATE * step;
                    for (method, value) in GATE_METHODS.into_iter().zip(values) {
                        s.gate.update(method, Some(value), now);
                    }
                    s.gate.denied = [1, 2].map(|bit| (denied & bit != 0).then_some(now + FRESH));
                    for fd in [aa, cp] {
                        let peer = s.peers.get_mut(&fd).unwrap();
                        peer.last = None;
                        peer.output.clear();
                    }
                    s.next_event = now;
                    s.tick(now);
                    for (fd, role) in [(aa, CallerRole::Aa), (cp, CallerRole::Cp)] {
                        let (caps, expected) = s.snapshot(role, now);
                        let wire = Dcl1::decode(&s.peers[&fd].output).unwrap();
                        let permit = s.gate.mode(role, now, true);
                        assert_eq!(expected[word::CAN_WRITE], permit);
                        assert_eq!(expected, s.core.words(permit));
                        assert_eq!(wire, Dcl1::Evt {
                            seq: s.seq.wrapping_sub(1),
                            caps_mask: caps,
                            words: expected,
                        });
                    }
                }
            }
        }
        s.bridge = None;
        s.tick(t + EVT_RATE * (step + 1));
        for fd in [aa, cp] {
            let (caps, words) = s.peers[&fd].last.unwrap();
            assert_eq!((caps, words[word::STATUS], words[word::CAN_WRITE]), (0, 3, 0));
        }
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn old_panel_is_confirmed_before_first_cp_demand_without_continuous_polling() {
        let dir = scratch("idle-old-panel");
        let mut s = server(&dir);
        let (bridge, _bridge) = peer(&mut s, Protocol::Dcb1);
        let (client, _client) = peer(&mut s, Protocol::Dcl1);
        s.bridge = Some(bridge);
        s.core.bridge(u64::MAX, 255);
        s.peers.get_mut(&client).unwrap().subscribed = true;
        let t = Instant::now();
        assert!(!s.has_demand(t));
        s.enqueue_reads(s.core.probes());
        let mut count = 0;
        for _ in 0..64 {
            s.dispatch(t);
            let Some(f) = s.queue.flight.as_ref() else { break };
            let value = match f.call.method {
                MethodId::GetTemperatureUnit | MethodId::IsSetAllDatcResp => 1,
                MethodId::IsNewTempRange => { count += 1; 0 }
                _ => 0,
            };
            answer(&mut s, t, status::OK, value);
        }
        assert_eq!(count, 2);
        assert!(s.probes.is_empty() && s.queue.flight.is_none());
        assert_eq!(s.core.range_diagnostic(), [1, 1, 0, 0, -1, -1, dcc4::temperature::OLD]);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn idle_connections_defer_probe_times_and_share_a_refresh_on_resume() {
        let dir = scratch("idle-demand");
        let mut s = server(&dir);
        let (bridge, _bridge) = peer(&mut s, Protocol::Dcb1);
        let (a, _a) = peer(&mut s, Protocol::Dcl1);
        let (b, _b) = peer(&mut s, Protocol::Dcl1);
        s.bridge = Some(bridge);
        s.core.bridge(u64::MAX, 255);
        s.peers.get_mut(&b).unwrap().subscribed = true;
        let t = Instant::now();
        s.state_due = Some(t + FRESH);
        s.gate_due = Some(t);
        s.probe_times.extend(
            [12, 25].map(|sec| (t + Duration::from_secs(sec), false)),
        );
        let resume = t + Duration::from_secs(26);
        let next = s.tick(resume);
        assert!(next.is_none_or(|due| due > resume));
        assert!(s.queue.flight.is_none() && s.probes.is_empty());
        assert_eq!(s.probe_times.len(), 2);
        assert_eq!(s.renew_demand(a, resume), Some(true));
        s.dispatch(resume);
        assert!(s.probe_times.is_empty());
        assert!(s.queue.flight.is_some());
        assert_eq!(s.renew_demand(b, resume), Some(true), "second reader waits for the same refresh");
        assert!(s.has_demand(resume));
        assert!(!s.has_demand(resume + DEMAND_TTL));
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn listener_wakes_cold_probe_and_coalesces_until_three_seconds() {
        let dir = scratch("listener-probe");
        let mut s = server(&dir);
        let (bridge, _keep) = peer(&mut s, Protocol::Dcb1);
        s.bridge = Some(bridge);
        s.core.bridge(u64::MAX, 255);
        assert_eq!(s.core.seat_backend_label(), "none");
        let kind = d_climate_wire::ListenerEventKind::DatcFan;
        let mut frame = [0; 128];
        let n = Dcb1::Lsn {
            svc: kind.service(),
            kind,
            valc: kind.valc(),
            vals: [0; 8],
        }
        .encode(&mut frame)
        .unwrap();
        let t = Instant::now();
        assert!(s.frame(bridge, &frame[..n], t));
        s.dispatch(t);
        assert!(s.probe_due && s.queue.flight.is_some());
        let until = t + Duration::from_secs(3);
        for ms in [1, 40, 2500] {
            assert!(s.frame(bridge, &frame[..n], t + Duration::from_millis(ms)));
            assert_eq!(s.listener_probe_due, Some(until));
        }
        // 실제 RPC 지연과 무관하게 합성 시계를 진행해 후속 조회를 확인한다.
        s.queue.flight = None;
        s.dispatch(until);
        assert_eq!(s.listener_probe_due, None);
        assert_eq!(s.listener_probe_after, Some(until + Duration::from_secs(3)));
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn unsupported_selectors_never_enter_the_binder_queue() {
        let dir = scratch("permission");
        let mut s = server(&dir);
        let (bridge, _b) = peer(&mut s, Protocol::Dcb1);
        s.bridge = Some(bridge);
        let now = Instant::now();
        for role in [CallerRole::Aa, CallerRole::Cp] {
            for call in [
                Call::new(MethodId::SetVrClimateStatus, &[999, 1, 0]),
                Call::new(MethodId::SetFrontClimateControl, &[65536 + 24, 1]),
                Call::new(MethodId::RequestSeatHeaterVentInfo, &[-1; 4]),
                Call::new(MethodId::RequestHeatingSeatProfileCmd, &[3, 3, 3, 15, 15, 15, 15, 3]),
            ] {
                s.issue(role, call, Purpose::Write, now + CALL_TIME);
                assert!(s.peers[&bridge].output.is_empty());
                assert!(s.queue.flight.is_none() && s.queue.write_at.is_none());
            }
        }
        assert_eq!(s.tx_seq, 0);
        s.issue(CallerRole::Cp, Call::new(MethodId::SetVrClimateStatus, &[9, 1, 0]),
            Purpose::Write, now + CALL_TIME);
        assert!(!s.peers[&bridge].output.is_empty());
        assert!(s.queue.flight.is_some());
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn expired_owner_cannot_write_or_resend_after_backpressure() {
        let dir = scratch("hub-expired");
        let mut s = server(&dir);
        let (bridge, _b) = peer(&mut s, Protocol::Dcb1);
        let (client, _c) = peer(&mut s, Protocol::Dcl1);
        s.bridge = Some(bridge);
        casper(&mut s);
        let now = Instant::now();
        begin(&mut s, client, now);
        assert!(s.queue.flight.as_ref().unwrap().call.method.is_write());
        assert!(!s.peers[&bridge].output.is_empty());
        s.queue.fence = crate::hub::Fence::for_test();
        let mut event = PollFd::new(bridge, OUT);
        event.revents = OUT;
        s.peer_ready(&event, now, &mut input::FrameBatch::new());
        assert!(s.peers[&bridge].output.is_empty());
        assert!(s.queue.flight.is_none() && s.queue.confirm.is_none() && s.queue.request.is_none());
        assert_eq!(s.tx_seq, 0, "보내지 않은 쓰기는 기록하지 않는다");
        assert_eq!(s.bridge, Some(bridge));
        std::fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn a_late_usm_response_cancels_the_old_bcm_fallback() {
        let dir = scratch("seat-authority");
        let mut s = server(&dir);
        let (bridge, _b) = peer(&mut s, Protocol::Dcb1);
        let (client, _c) = peer(&mut s, Protocol::Dcl1);
        s.bridge = Some(bridge);
        casper(&mut s);
        read(&mut s, MethodId::GetRearSeatHeatLeftOption, 1);
        let t0 = Instant::now();
        begin(&mut s, client, t0);
        let (method, _, _) = answer(&mut s, t0, status::OK, 0);
        assert_eq!(method, MethodId::SetFlSeatHeatVrCmdAvn);
        let t = rounds(&mut s, t0, 2);
        // The current USM option has the same value as the BCM option.
        // Even then the original command no longer owns this seat.
        read(&mut s, MethodId::GetFrontSeatHeatDrvOption, 2);
        s.dispatch(t + Duration::from_millis(1));
        assert!(s.queue.flight.is_none());
        assert!(!s.queue.confirm.as_ref().is_some_and(|c| c.fallback_sent));
        std::fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn bcm_vr_front_write_falls_back_to_bcm_once_and_records_climprobe() {
        let dir = scratch("fallback");
        let mut s = server(&dir);
        let (bridge, _b) = peer(&mut s, Protocol::Dcb1);
        let (client, _c) = peer(&mut s, Protocol::Dcl1);
        s.bridge = Some(bridge);
        casper(&mut s);
        let t0 = Instant::now();
        begin(&mut s, client, t0);
        let (method, args, purpose) = answer(&mut s, t0 + Duration::from_millis(5), status::OK, 0);
        assert_eq!(
            (method, args[0], purpose),
            (MethodId::SetFlSeatHeatVrCmdAvn, 7, Purpose::Write)
        );
        assert!(s.queue.request.is_none() && s.queue.confirm.is_some());
        // VR 명령 뒤 다섯 회차 모두 꺼짐(2): 유효한 다른 값이므로 BCM 요청을 한 번 보낸다.
        let mut t = rounds(&mut s, t0, 2);
        t += Duration::from_millis(1);
        s.dispatch(t);
        let (method, args, purpose) = answer(&mut s, t, status::OK, 0);
        assert_eq!(
            (method, args, purpose),
            (
                MethodId::RequestHeatingSeatProfileCmd,
                [3, 3, 3, 7, 15, 15, 15, 3],
                Purpose::Fallback
            )
        );
        // 대체 뒤 되읽기가 목표(7)에 닿으면 확인을 마치고 수집기 및 txring에 기록한다.
        t += Duration::from_millis(100);
        s.dispatch(t);
        answer(&mut s, t, status::OK, 7);
        t += Duration::from_millis(100);
        s.dispatch(t);
        assert!(s.queue.confirm.is_none());
        let text = std::fs::read_to_string(dir.join("d_climate.probe")).unwrap();
        assert!(text.starts_with("v=1 abi=0xffffffffffffffff backend=bcm_vr "), "{text}");
        assert!(text.contains(" usm_opt=0,0,0,0 "), "{text}");
        assert!(text.contains(" bcm_opt=2,1,0,0 bcm_st=7,2,0,0 vr_opt=0,0 "), "{text}");
        assert!(text.contains(" last_wr=0,7,0x020b,0,7,"), "{text}");
        assert!(text.trim_end().ends_with(" fb=1"), "{text}");
        assert!(text.ends_with('\n') && text.lines().count() == 1);
        let ring = std::fs::read_to_string(dir.join("d_climate.txring")).unwrap();
        assert!(ring.contains("v=1 seq=1 role=2 op=23 target=0 goal=7 m=0x020b rc=0 rb=7 "), "{ring}");

        // 두 번째 쓰기: 대체 뒤에도 닿지 않으면 다시 보내지 않고 기한에 끝낸다.
        s.queue = WriteConfirmQueue::default();
        read(&mut s, MethodId::GetDrvSeatHeatState, 2);
        let t1 = t + Duration::from_secs(5);
        begin(&mut s, client, t1);
        answer(&mut s, t1, status::OK, 0);
        let mut t = rounds(&mut s, t1, 2);
        t += Duration::from_millis(1);
        s.dispatch(t);
        assert_eq!(answer(&mut s, t, status::OK, 0).2, Purpose::Fallback);
        let t = rounds(&mut s, t, 2);
        s.dispatch(t + Duration::from_millis(1));
        assert!(s.queue.flight.is_none(), "대체 쓰기는 한 번뿐이다");
        s.dispatch(t1 + Duration::from_millis(2600));
        assert!(s.queue.confirm.is_none());
        let text = std::fs::read_to_string(dir.join("d_climate.probe")).unwrap();
        assert!(text.contains(" last_wr=0,7,0x020b,0,2,"), "{text}");
        assert!(text.trim_end().ends_with(" fb=1"), "{text}");
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn usm_vehicle_write_has_no_fallback_and_vr_binder_failure_switches_to_bcm() {
        let dir = scratch("usm");
        let mut s = server(&dir);
        let (bridge, _b) = peer(&mut s, Protocol::Dcb1);
        let (client, _c) = peer(&mut s, Protocol::Dcl1);
        s.bridge = Some(bridge);
        casper(&mut s);
        let t0 = Instant::now();
        // VR 명령이 Binder 예외로 실패하면 같은 마감 안에서 BCM 요청으로 바꾼다.
        begin(&mut s, client, t0);
        assert_eq!(
            answer(&mut s, t0, status::ERR_BINDER, 0).0,
            MethodId::SetFlSeatHeatVrCmdAvn
        );
        assert!(s.queue.request.is_none() && s.queue.confirm.is_some());
        s.dispatch(t0);
        let (method, args, purpose) = answer(&mut s, t0, status::OK, 0);
        assert_eq!(
            (method, args[3], args[4], purpose),
            (MethodId::RequestHeatingSeatProfileCmd, 7, 15, Purpose::Fallback)
        );
        assert!(s
            .queue
            .confirm
            .as_ref()
            .is_some_and(|c| c.command.fallback.is_none() && c.fallback_sent && c.rc == 0));

        // 같은 차량에 USM 사양이 유효하면 USM 세터 하나만 쓰고 대체는 없다.
        s.queue = WriteConfirmQueue::default();
        read(&mut s, MethodId::GetFrontSeatHeatDrvOption, 2);
        read(&mut s, MethodId::GetFrontSeatHeatDrvState, 2);
        let t1 = t0 + Duration::from_secs(5);
        begin(&mut s, client, t1);
        let (method, args, _) = answer(&mut s, t1, status::OK, 0);
        assert_eq!((method, args[0]), (MethodId::SetFrontSeatHeatDrvStep, 7));
        let mut t = t1;
        for _ in 0..CONFIRM_GAPS.len() {
            t += Duration::from_millis(200);
            s.dispatch(t);
            assert_eq!(
                answer(&mut s, t, status::OK, 2).0,
                MethodId::GetFrontSeatHeatDrvState
            );
        }
        s.dispatch(t + Duration::from_millis(1));
        assert!(s.queue.flight.is_none());
        let _ = std::fs::remove_dir_all(dir);
    }
}

#[cfg(test)]
mod report_tests {
    use super::read_report;
    use std::{io::Write, os::unix::net::UnixStream};

    #[test]
    fn only_complete_bounded_responses() -> std::io::Result<()> {
        let text = format!("seat.backend=usm\n{}", "seat.rear_left.mode=unknown\n".repeat(35));
        assert!(text.len() > 768);
        for (frame, accept) in [
            (format!("DPS1\n{text}end\n"), true),
            (format!("DPS1\n{text}"), false),
            (format!("DPS1\n{text}{text}{text}end\n"), false),
            (format!("DPS1\n{text}wrong.key=1\nend\n"), false),
        ] {
            let (client, mut server) = UnixStream::pair()?;
            client.set_nonblocking(true)?;
            server.write_all(frame.as_bytes())?;
            drop(server);
            assert_eq!(read_report(client).as_deref(), accept.then_some(text.as_str()));
        }
        Ok(())
    }
}
