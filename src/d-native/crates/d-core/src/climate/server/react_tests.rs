// SPDX-License-Identifier: GPL-3.0-or-later
//! TD-070. 제품의 공조 서버를 가상 시각과 모의 차량으로 돌린다. 시간은 모의 값이며 실차 값이 아니다.
use super::*;
use crate::climate::domain::DetectedCache;
use d_climate_wire::ListenerEventKind as Event;

/// OEM 호출 한 번에 걸리는 시간과, 쓴 값이 게터에 보이기까지 걸리는 시간.
const COST: u64 = 2;
const LAG: u64 = 130;
const TEMP: i32 = 2;
const FAN: i32 = 5;
const AC: i32 = 9;
const SYNC: i32 = 22;
const AA: usize = 0;
const CP: usize = 1;

enum Due {
    Frame(Vec<u8>),
    Getter(u16, i32, i32),
    Read(usize, u64),
}
struct Bench {
    s: Server,
    bridge: RawFd,
    phones: [RawFd; 2],
    _far: Vec<UnixStream>,
    zero: Instant,
    ms: u64,
    lag: u64,
    cost: u64,
    /// 정해 둔 시각보다 서버가 늦게 깨어나는 시간.
    late: u64,
    /// 이만큼의 호출 뒤에 오는 호출 하나가 걸리는 시간.
    slow: Option<(usize, u64)>,
    /// 늘 이만큼 걸리는 조회.
    always: Vec<(MethodId, u64)>,
    /// 늘 값 대신 오류로 끝나는 조회.
    fails: Option<MethodId>,
    getters: BTreeMap<(u16, i32), i32>,
    due: Vec<(u64, Due)>,
    calls: Vec<(u64, MethodId)>,
    /// (시각, 폰, EVT인지 여부, 값)
    seen: Vec<(u64, usize, bool, Words)>,
}
fn float(v: i32) -> i32 {
    (v as f32).to_bits() as i32
}
impl Bench {
    fn new(tag: &str, readers: &[(usize, u64)]) -> Self {
        let dir = std::env::temp_dir().join(format!("dclimate-react-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let mut s = Server::with(
            Cache::at(dir.join("detected")),
            ClimateStateCore::new(DetectedCache::default()),
            Probe::at(dir.join("probe")),
            TxRing::at(dir.join("txring")),
        );
        let zero = Instant::now();
        s.next_event = zero;
        let pid = std::process::id() as i32;
        let start = s.ids.start(pid).unwrap();
        let mut far = Vec::new();
        let mut add = |proto, auth: Option<CallerRole>| {
            let (ours, theirs) = UnixStream::pair().unwrap();
            let fd = ours.as_raw_fd();
            let cred = auth.map(|_| Cred { pid, uid: 0, gid: 0 });
            let mut peer = Peer::new(ours, proto, cred, zero + Duration::from_secs(3600));
            peer.auth = auth.map(|role| (role, start));
            peer.subscribed = auth.is_some();
            s.peers.insert(fd, peer);
            far.push(theirs);
            fd
        };
        let phones = [CallerRole::Aa, CallerRole::Cp].map(|role| add(Protocol::Dcl1, Some(role)));
        let bridge = add(Protocol::Dcb1, None);
        let mut bench = Self {
            s,
            bridge,
            phones,
            _far: far,
            zero,
            ms: 0,
            lag: LAG,
            cost: COST,
            late: 0,
            slow: None,
            always: Vec::new(),
            fails: None,
            getters: BTreeMap::new(),
            due: readers.iter().map(|&(phone, gap)| (0, Due::Read(phone, gap))).collect(),
            calls: Vec::new(),
            seen: Vec::new(),
        };
        for (id, value) in [(0x101, 1), (0x107, 1), (0x108, 1), (0x109, 1), (0x10a, 1), (0x10c, 1),
                            (0x201, 2), (0x301, 2), (0x302, 2), (0x303, 2), (0x304, 2), (0x305, 6),
                            (0x306, 6), (0x307, 6), (0x308, 6), (0x401, 1)] {
            bench.getters.insert((id, 0), value);
        }
        for (flag, value) in [(TEMP, 22), (FAN, 4), (6, 1), (AC, 1), (11, 1), (12, 1)] {
            bench.getters.insert((0x103, flag), float(value));
        }
        let hello = Dcb1::Hello { abi_ok_mask: u64::MAX, service_caps: 0xff };
        bench.from_bridge(&hello);
        // 호스트에는 사양 속성이 없다. 사양 확인을 마친 차량으로 두어 그 조회가 섞이지 않게 한다.
        bench.ask(CP, 0, 0);
        bench.run(3200);
        bench.s.core.settings(35, Some(0x2a), Some(1));
        bench.s.probe_times.clear();
        assert!(!bench.s.probe_pending());
        bench.run(120);
        bench.calls.clear();
        bench.seen.clear();
        let _ = std::fs::remove_dir_all(dir);
        bench
    }
    fn at(&self, ms: u64) -> Instant {
        self.zero + Duration::from_millis(ms)
    }
    fn from_bridge(&mut self, msg: &Dcb1) {
        let mut buf = [0; 64];
        let n = msg.encode(&mut buf).unwrap();
        let now = self.at(self.ms);
        assert!(self.s.frame(self.bridge, &buf[..n], now));
    }
    fn ask(&mut self, phone: usize, op: u8, expected: i32) {
        self.request(phone, op, expected, 600);
    }
    fn request(&mut self, phone: usize, op: u8, expected: i32, deadline_ms: u16) {
        let mut buf = [0; 64];
        let msg = Dcl1::Req { req_id: 1, dcc4_op: op, expected, deadline_ms };
        let n = msg.encode(&mut buf).unwrap();
        let now = self.at(self.ms);
        assert!(self.s.frame(self.phones[phone], &buf[..n], now));
    }
    /// 휴대폰이 누른 명령. 쓰기 전에 다시 읽는 사양 속성이 호스트에는 없으므로 확인을 마친 듀얼존 차량의 값을 넣는다.
    fn tap(&mut self, phone: usize, op: u8, expected: i32) {
        self.ask(phone, op, expected);
        self.s.core.settings(35, Some(2), Some(1));
    }
    fn writes(&self) -> Vec<u64> {
        self.calls.iter().filter(|c| c.1.is_write()).map(|c| c.0).collect()
    }
    /// OEM 알림. DCore는 `after` ms 뒤에 받는다.
    fn callback(&mut self, after: u64, kind: Event, values: &[i32]) {
        let mut vals = [0; 8];
        vals[..values.len()].copy_from_slice(values);
        let msg = Dcb1::Lsn { svc: kind.service(), kind, valc: kind.valc(), vals };
        let mut buf = [0; 64];
        let n = msg.encode(&mut buf).unwrap();
        self.due.push((self.ms + after, Due::Frame(buf[..n].to_vec())));
    }
    fn getter(&mut self, after: u64, id: u16, arg: i32, value: i32) {
        self.due.push((self.ms + after, Due::Getter(id, arg, value)));
    }
    fn answer(&mut self, bytes: &[u8]) {
        let Ok(Dcb1::Call { call_id, method, is_write, args, .. }) = Dcb1::decode(bytes) else {
            panic!("bridge output")
        };
        self.calls.push((self.ms, method));
        let arg = if matches!(method, MethodId::GetVrClimateStatus) { args[0] } else { 0 };
        let mut vals = [0; 8];
        if !is_write {
            let unknown = if method == MethodId::GetVrClimateStatus && arg == 29 { float(100_000) } else { 0 };
            vals[0] = self.getters.get(&(method as u16, arg)).copied().unwrap_or(unknown);
        }
        if method == MethodId::SetVrClimateStatus {
            // SYNC만 끄기가 1, 켜기가 2다.
            self.getter(self.lag, 0x103, args[0], float(args[1] - i32::from(args[0] == SYNC)));
        }
        let ret = if self.fails == Some(method) {
            Dcb1::Ret { call_id, status: status::ERR_BINDER, valc: 0, vals: [0; 8] }
        } else {
            Dcb1::Ret { call_id, status: status::OK, valc: u8::from(!is_write), vals }
        };
        let mut buf = [0; 64];
        let n = ret.encode(&mut buf).unwrap();
        let cost = match self.slow {
            Some((0, ms)) => {
                self.slow = None;
                ms
            }
            Some((after, ms)) => {
                self.slow = Some((after - 1, ms));
                self.cost
            }
            None => self.cost,
        };
        let cost = self.always.iter().find(|a| a.0 == method).map_or(cost, |a| a.1);
        self.due.push((self.ms + cost, Due::Frame(buf[..n].to_vec())));
    }
    fn drain(&mut self) {
        for fd in [self.phones[AA], self.phones[CP], self.bridge] {
            let out = std::mem::take(&mut self.s.peers.get_mut(&fd).unwrap().output);
            let mut rest = out.as_slice();
            while !rest.is_empty() {
                let len = 8 + usize::from(u16::from_le_bytes([rest[6], rest[7]]));
                let (one, more) = rest.split_at(len);
                rest = more;
                if fd == self.bridge {
                    self.answer(one);
                    continue;
                }
                let phone = usize::from(fd == self.phones[CP]);
                match Dcl1::decode(one).unwrap() {
                    Dcl1::Evt { words, .. } => self.seen.push((self.ms, phone, true, words)),
                    Dcl1::Rep { words, .. } => self.seen.push((self.ms, phone, false, words)),
                    other => panic!("{other:?}"),
                }
            }
        }
    }
    fn run(&mut self, ms: u64) {
        let end = self.ms + ms;
        for _ in 0..100_000 {
            let wake = self.s.tick(self.at(self.ms));
            self.drain();
            let wake = wake.map(|t| t.saturating_duration_since(self.zero).as_micros().div_ceil(1000) as u64)
                .map(|t| if t > self.ms { t + self.late } else { t });
            let next = self.due.iter().map(|d| d.0).chain(wake).min().unwrap_or(end).max(self.ms);
            if next > end {
                self.ms = end;
                return;
            }
            self.ms = next;
            let (now, later) = std::mem::take(&mut self.due).into_iter().partition(|d| d.0 <= next);
            self.due = later;
            let now: Vec<(u64, Due)> = now;
            for (_, due) in now {
                match due {
                    Due::Frame(bytes) => {
                        let at = self.at(self.ms);
                        assert!(self.s.frame(self.bridge, &bytes, at));
                    }
                    Due::Getter(id, arg, value) => {
                        self.getters.insert((id, arg), value);
                    }
                    Due::Read(phone, gap) => {
                        self.ask(phone, 0, 0);
                        self.due.push((self.ms + gap, Due::Read(phone, gap)));
                    }
                }
            }
            if next == end && self.due.iter().all(|d| d.0 > end) {
                self.s.tick(self.at(end));
                self.drain();
                return;
            }
        }
        panic!("서버가 같은 시각에서 멈추지 않음");
    }
    /// `from` 뒤에 알림으로 받은 한 값의 변화. 같은 값이 이어지면 처음만 남긴다.
    fn shown(&self, phone: usize, from: u64, field: usize) -> Vec<(u64, i32)> {
        let mut out: Vec<(u64, i32)> = Vec::new();
        for &(at, who, event, words) in &self.seen {
            if event && who == phone && at >= from && out.last().is_none_or(|l| l.1 != words[field]) {
                out.push((at - from, words[field]));
            }
        }
        out
    }
    /// `from` 뒤에 폰이 처음 받은 값의 시각과 허용.
    fn first(&self, phone: usize, from: u64) -> Option<(u64, i32)> {
        let first = self.seen.iter().find(|s| s.1 == phone && s.0 >= from && s.3[word::STATUS] == 0)?;
        Some((first.0 - from, first.3[word::CAN_WRITE]))
    }
    /// 폰이 받은 조작 금지의 시각과 길이. 아직 풀리지 않았으면 길이는 지금까지다.
    fn locked(&self, phone: usize, from: u64) -> Vec<(u64, u64)> {
        let seen = self.shown(phone, from, word::CAN_WRITE);
        let end = |i: usize| seen.get(i + 1).map_or(self.ms - from, |s| s.0);
        seen.iter().enumerate().filter(|(_, s)| s.1 == 0).map(|(i, s)| (s.0, end(i) - s.0)).collect()
    }
}

/// TD-099. 어느 조회 하나가 0.1~0.5초 늦어져도 AA와 CP의 조작 허용은 끊기지 않는다. 늦은 조회가 안전 값이어도 같다.
#[test]
fn one_slow_car_read_never_expires_the_safety_values() {
    let mut lost = 0;
    for (phone, gap) in [(AA, 1000), (CP, 400)] {
        for ms in [200, 350, 499] {
            let mut car = Bench::new("slow", &[(phone, gap)]);
            let start = car.ms;
            for step in 0..12 {
                car.slow = Some((step * 7 % 30, ms));
                car.run(2600);
                assert!(car.slow.is_none());
            }
            let gaps = car.locked(phone, start);
            println!("SIM one read of {ms} ms, phone={phone}: {} of 12 stopped the buttons, longest {} ms",
                gaps.len(), gaps.iter().map(|g| g.1).max().unwrap_or(0));
            lost += gaps.len();
        }
    }
    assert_eq!(lost, 0);
}

/// 조회가 모두 느린 차에서도 허용은 유지되고, 다른 공조 값도 계속 새로 읽는다.
#[test]
fn a_car_that_is_always_slow_keeps_permission_and_all_other_reads() {
    let mut car = Bench::new("always-slow", &[(AA, 1000)]);
    car.cost = 40;
    car.run(5000);
    let start = car.ms;
    car.run(30_000);
    let gaps = car.locked(AA, start);
    let units: Vec<u64> = car.calls.iter().filter(|c| c.0 >= start && c.1 == MethodId::GetTemperatureUnit)
        .map(|c| c.0 - start).collect();
    let wait = units.windows(2).map(|t| t[1] - t[0]).max().unwrap();
    println!("SIM every read 40 ms: stopped {} times in 30 s, other values at most {wait} ms apart", gaps.len());
    assert!(gaps.is_empty() && wait <= 2500, "{gaps:?} {wait}");
}

/// 조회 수. 안전 값만 더 자주 읽는다. CP만 볼 때 늘어나는 것은 CP가 쓰는 카메라와 후진뿐이다.
/// 서버가 조금 늦게 깨어나도 같다.
#[test]
fn only_the_needed_safety_reads_are_added() {
    for (name, phone, gap, most, late) in [
        ("AA", AA, 1000, [200; 5], 0), ("CP", CP, 400, [200, 200, 100, 100, 100], 0),
        ("AA late", AA, 1000, [200; 5], 3), ("CP late", CP, 400, [200, 200, 100, 100, 100], 3),
    ] {
        let mut car = Bench::new("rate", &[(phone, gap)]);
        car.late = late;
        car.run(90_000);
        let count = |m: MethodId| car.calls.iter().filter(|c| c.1 == m).count();
        let gate = GATE_METHODS.map(count);
        let other = car.calls.len() - gate.iter().sum::<usize>();
        println!("SIM reads in 90 s, {name}: safety {gate:?}, other {other}, all {}", car.calls.len());
        assert!(gate.iter().zip(most).all(|(n, most)| (90..=most + 1).contains(n)), "{gate:?}");
        assert!(other <= 91 * 20, "{other}");
    }
    let mut idle = Bench::new("rate-idle", &[]);
    idle.run(3000);
    idle.calls.clear();
    idle.run(90_000);
    assert!(idle.calls.is_empty(), "{}", idle.calls.len());
}

/// 카메라가 켜진 때부터 첫 잠금까지의 시간. `before`는 켜지기 직전의 허용이고, `seen`은 그 뒤에 폰이 받은
/// 허용의 변화다. 이미 잠겨 있었거나, 잠금이 없거나 1초보다 늦거나, 닫기 전에 다시 풀렸으면 실패다.
fn lock_time(before: i32, seen: &[(u64, i32)]) -> Result<u64, String> {
    let first = seen.iter().position(|s| s.1 == 0).unwrap_or(seen.len());
    match seen[first..] {
        [(at, 0)] if before != 0 && at <= 1000 => Ok(at),
        _ => Err(format!("before {before}, then {seen:?}")),
    }
}

/// 위 판정이 늦은 잠금, 없는 잠금과 다시 풀린 잠금을 통과시키지 않는다.
#[test]
fn a_late_a_missing_and_a_reopened_lock_are_failures() {
    for at in [0, 1, 999, 1000] {
        assert_eq!(lock_time(1, &[(at, 0)]), Ok(at));
        assert_eq!(lock_time(2, &[(0, 2), (at, 0)]), Ok(at));
    }
    for (before, seen) in [
        (1, &[(1001, 0)][..]), (1, &[(5, 1), (1001, 0)]), (1, &[]), (1, &[(5, 1)]),
        (1, &[(300, 0), (600, 1)]), (1, &[(300, 0), (600, 1), (700, 0)]), (0, &[]), (0, &[(300, 0)]),
    ] {
        assert!(lock_time(before, seen).is_err(), "{before} {seen:?}");
    }
}

/// 느린 조회 중에 카메라가 켜지면 1초 안에 막히고, 켜져 있는 동안 다시 허용되거나 차에 쓰지 않는다.
#[test]
fn a_camera_that_opens_during_a_slow_read_locks_within_a_second() {
    for (phone, gap) in [(AA, 1000), (CP, 400)] {
        let (mut shut, mut back, mut safety) = (Vec::new(), Vec::new(), 0);
        let mut car = Bench::new("camera", &[(phone, gap)]);
        for ms in [100, 300, 499] {
            for after in [0, 20] {
                for into in [1, ms / 2, ms - 1] {
                    car.slow = Some((after, ms));
                    while car.slow.is_some() {
                        car.run(1);
                    }
                    safety += usize::from(GATE_METHODS.contains(&car.calls.last().unwrap().1));
                    car.run(into);
                    let before = car.s.peers[&car.phones[phone]].last.unwrap().1[word::CAN_WRITE];
                    car.getter(0, 0x501, 0, 1);
                    let open = car.ms;
                    car.run(1000);
                    car.tap(phone, 11, 1);
                    car.run(100);
                    car.slow = Some((after / 2, ms));
                    car.run(1400);
                    assert!(car.writes().is_empty());
                    shut.push(lock_time(before, &car.shown(phone, open, word::CAN_WRITE)).unwrap());
                    let closed = car.ms;
                    car.getter(0, 0x501, 0, 0);
                    car.run(2500);
                    let free = car.shown(phone, closed, word::CAN_WRITE);
                    back.push(free.iter().find(|s| s.1 != 0).unwrap().0);
                    assert!(car.locked(phone, closed + back.last().unwrap()).is_empty());
                    (car.calls, car.seen) = (Vec::new(), Vec::new());
                }
            }
        }
        for (what, all) in [("opened -> locked", &shut), ("closed -> allowed", &back)] {
            println!("SIM camera {what}, phone={phone}: mean {} ms, longest {} ms, {} cases, {safety} in a safety read",
                all.iter().sum::<u64>() / all.len() as u64, all.iter().max().unwrap(), all.len());
        }
        assert!(safety > 0 && safety < shut.len(), "{safety}");
        assert!(back.iter().all(|&t| t <= 450 + 100), "{back:?}");
    }
}

/// CP만 볼 때 AA만 쓰는 안전 값 하나가 늘 늦다. 카메라와 후진은 그 조회 하나보다 오래 기다리지 않으므로 잠금이 제때 온다.
/// 켜져 있는 동안 다시 허용되거나 차에 쓰지 않는다. AA가 떠나고 CP만 남아도 같다.
#[test]
fn a_slow_value_only_android_auto_needs_never_delays_the_camera_for_carplay() {
    let mut late = Vec::new();
    for (cost, sign, left) in [(1, 0x501, false), (10, 0x601, true), (30, 0x501, false), (45, 0x601, false), (90, 0x501, false), (90, 0x601, true)] {
        for (nth, method, ms) in [(3, MethodId::GetVehicleSpeed, 300), (4, MethodId::GetStatus, 420)] {
            let mut longest = 0;
            for open in (0..1900).step_by(110) {
                let mut car = Bench::new("camera-slow", &[(CP, 400)]);
                (car.cost, car.always) = (cost, vec![(method, ms)]);
                if left {
                    car.due.push((car.ms, Due::Read(AA, 1000)));
                    car.run(3000);
                    car.due.retain(|d| !matches!(d.1, Due::Read(AA, _)));
                }
                car.run(4000 + open);
                let before = car.s.peers[&car.phones[CP]].last.unwrap().1[word::CAN_WRITE];
                car.getter(0, sign, 0, 1);
                let start = car.ms;
                car.run(1100);
                // 이보다 느린 차에서는 누른 명령의 0.5초가 쓰기 전 확인을 마치기 전에 끝난다.
                if cost <= 10 {
                    car.tap(CP, 11, 1);
                }
                car.run(1400);
                assert!(car.writes().is_empty());
                match lock_time(before, &car.shown(CP, start, word::CAN_WRITE)) {
                    Ok(at) => longest = longest.max(at),
                    Err(why) => late.push(format!("{cost} {method:?} {why}")),
                }
            }
            // 다음 차례는 0.45초 뒤나 늦은 조회가 끝난 때에 오고, 카메라와 후진을 읽으면 끝난다.
            let limit = 450.max(nth * cost + ms) + 2 * cost;
            println!("SIM camera with {method:?} {ms} ms, every read {cost} ms, after AA left {left}: longest {longest} of {limit} ms");
            if longest > limit {
                late.push(format!("{cost} {method:?} {longest} > {limit}"));
            }
        }
    }
    assert!(late.is_empty(), "{late:?}");
}

/// 온도 단위처럼 안전과 무관한 값 하나가 늘 늦어도 CP만 볼 때 카메라를 읽는 간격은 길어지지 않는다.
#[test]
fn a_slow_value_that_is_not_for_safety_keeps_the_camera_on_time() {
    for cost in [1, 10, 20] {
        for ms in [300, 499] {
            let mut car = Bench::new("camera-other", &[(CP, 400)]);
            (car.cost, car.always) = (cost, vec![(MethodId::GetTemperatureUnit, ms)]);
            car.run(5000);
            car.calls.clear();
            car.run(60_000);
            let at: Vec<u64> = car.calls.iter().filter(|c| c.1 == MethodId::IsRearViewOn).map(|c| c.0).collect();
            let longest = at.windows(2).map(|w| w[1] - w[0]).max().unwrap();
            println!("SIM camera with GetTemperatureUnit {ms} ms, every read {cost} ms: read at most {longest} ms apart");
            assert!(longest <= 600, "{cost} {ms} {longest}");
        }
    }
}

/// 쉬었다가 돌아온 폰은 조회가 모두 느린 차에서도 한 벌을 읽는 시간 안에 값과 허용을 함께 받는다.
/// 그 뒤의 정기 조회가 대기열을 비우지 않아도 답이 막히지 않는다.
#[test]
fn values_come_back_after_a_pause_when_every_read_is_slow() {
    for (name, readers) in [("AA", &[(AA, 1000)][..]), ("CP", &[(CP, 400)]), ("both", &[(AA, 1000), (CP, 400)])] {
        let mut late = Vec::new();
        for cost in [2, 28, 30, 32, 34, 36, 38, 40, 50] {
            // 모의 차량의 한 벌은 안전 값 5번과 다른 값 20번이다. 그 안에 만료될 안전 값만 한 차례 더 읽는다.
            let limit = cost * if cost <= 38 { 25 } else { 30 };
            let mut car = Bench::new("pause", &[]);
            car.cost = cost;
            car.run(10_000);
            let start = car.ms;
            car.seen.clear();
            car.due.extend(readers.iter().map(|&(phone, gap)| (start, Due::Read(phone, gap))));
            car.run(6000);
            for &(phone, _) in readers {
                let mine: Vec<_> = car.seen.iter().filter(|s| s.1 == phone).collect();
                let first = mine.iter().position(|s| s.3[word::STATUS] == 0);
                println!("SIM back after 10 s, every read {cost} ms, {name} phone={phone}: values after {:?} ms",
                    first.map(|i| mine[i].0 - start));
                if first.is_none_or(|i| mine[i].0 - start > limit
                    || mine[i..].iter().any(|s| s.3[word::STATUS] != 0 || s.3[word::CAN_WRITE] == 0))
                {
                    late.push((phone, cost));
                }
            }
        }
        assert!(late.is_empty(), "{name} {late:?}");
    }
}

/// 돌아온 폰이 처음 받는 값에는 언제나 새로 읽은 안전 값이 들어 있다. 첫 한 벌의 어느 조회 하나가 늦어도 같다.
#[test]
fn one_slow_read_after_a_pause_never_shows_a_lock_first() {
    for (phone, gap) in [(AA, 1000), (CP, 400)] {
        for cost in [2, 30] {
            let mut car = Bench::new("pause-slow", &[]);
            car.cost = cost;
            for after in 0..25 {
                car.due.retain(|d| !matches!(d.1, Due::Read(..)));
                car.run(3000);
                assert!(car.due.is_empty() && !car.s.has_demand(car.at(car.ms)));
                car.seen.clear();
                car.slow = Some((after, 499));
                car.due.push((car.ms, Due::Read(phone, gap)));
                car.run(2000);
                assert!(car.slow.is_none());
                let first = car.seen.iter().find(|s| s.1 == phone && s.3[word::STATUS] == 0).unwrap();
                assert_ne!(first.3[word::CAN_WRITE], 0, "phone={phone} cost={cost} after={after}");
            }
        }
    }
}

/// 안전 값을 읽는 조회 둘이 함께 늦어 한 벌이 끝나기 전에 앞의 값이 만료되어도 처음 받는 값은 잠금이 아니다.
/// 마지막 조회 중에 다른 폰이 버튼을 눌러 차례를 가져가도 같다.
#[test]
fn two_slow_safety_reads_after_a_pause_never_show_a_lock_first() {
    let mut locked = Vec::new();
    for (phone, gap, cost, tap) in [
        (AA, 1000, 2, None), (CP, 400, 2, None), (AA, 1000, 10, Some(1220)), (CP, 400, 10, Some(1220)),
    ] {
        for one in 0..4 {
            for two in 0..4 - one {
                let mut car = Bench::new("pause-two", &[]);
                car.run(3000);
                car.seen.clear();
                car.cost = cost;
                let start = car.ms;
                car.due.push((start, Due::Read(phone, gap)));
                for after in [one, two] {
                    car.slow = Some((after, 499));
                    while car.slow.is_some() {
                        car.run(1);
                    }
                }
                if let Some(tap) = tap {
                    car.run(start + tap - car.ms);
                    car.tap(1 - phone, 11, 1);
                }
                car.run(2000);
                let (at, allowed) = car.first(phone, start).unwrap();
                if at > 1500 || allowed == 0 {
                    locked.push((phone, one, two, tap, at));
                }
            }
        }
    }
    assert!(locked.is_empty(), "{locked:?}");
}

/// 다시 읽는 것은 한 번뿐이다. 한 차례를 읽는 데만 1초가 넘는 차에서도 답은 끝내 나간다.
#[test]
fn a_car_that_needs_a_second_for_the_safety_values_still_answers() {
    for (phone, gap) in [(AA, 1000), (CP, 400)] {
        let mut car = Bench::new("pause-very-slow", &[]);
        car.run(3000);
        car.seen.clear();
        car.cost = 260;
        car.due.push((car.ms, Due::Read(phone, gap)));
        car.run(40_000);
        assert!(car.first(phone, car.ms - 40_000).is_some());
    }
}

/// 한 폰의 첫 한 벌을 읽는 동안 다른 폰이 버튼을 누른다. 누를 때마다 새로 읽는 카메라와 후진 값이
/// P단·속도·주행 규제 값의 만료를 가리지 않는다.
#[test]
fn taps_of_the_other_phone_during_the_first_reads_never_show_a_lock_first() {
    let mut locked = Vec::new();
    for tap in [5, 60, 200] {
        for every in [250, 350, 650] {
            let mut car = Bench::new("pause-taps", &[]);
            car.cost = 22;
            car.run(3000);
            car.seen.clear();
            let start = car.ms;
            car.due.push((start, Due::Read(AA, 1000)));
            car.run(tap);
            for i in 0..5 {
                car.tap(CP, 11, i % 2);
                car.run(every);
            }
            car.run(2000);
            match car.first(AA, start) {
                Some((_, allowed)) if allowed != 0 => {}
                other => locked.push((tap, every, other)),
            }
        }
    }
    assert!(locked.is_empty(), "{locked:?}");
}

/// CarPlay가 돌아와 첫 한 벌을 읽는 동안이나 그 뒤 2초 안에 AA가 들어온다. AA만 쓰는 P단·속도·주행 규제 값도
/// 만료되지 않았으므로 AA가 처음 받는 값은 잠금이 아니고, 그 뒤에도 끊기지 않는다.
#[test]
fn android_auto_that_joins_a_returning_carplay_is_not_locked() {
    for (cost, slow) in [(2, Some((3, 499))), (2, Some((4, 499))), (12, Some((23, 499))), (23, None), (25, None), (34, None)] {
        let (mut locked, mut longest) = (Vec::new(), 0);
        for join in (5..1900).step_by(35) {
            let mut car = Bench::new("join", &[]);
            car.run(3000);
            (car.cost, car.slow) = (cost, slow);
            car.seen.clear();
            car.due.push((car.ms, Due::Read(CP, 400)));
            car.run(join);
            let start = car.ms;
            car.due.push((start, Due::Read(AA, 1000)));
            car.run(2500);
            let gaps = car.locked(AA, start);
            if car.first(AA, start).unwrap().1 == 0 || !gaps.is_empty() {
                locked.push(join);
                longest = gaps.iter().map(|g| g.1).fold(longest, u64::max);
            }
        }
        println!("SIM AA joins CP, every read {cost} ms, slow {slow:?}: locked in {} of 55, longest {longest} ms", locked.len());
        assert!(locked.is_empty(), "{cost} {slow:?} {locked:?}");
    }
}

/// CarPlay가 보는 차에서 안전 값 하나가 늘 늦다. 그 조회가 다음 차례를 넘겨도 셋을 읽는 간격은 1초를 넘지 않는다.
/// 돌아온 CarPlay에도, 계속 보던 CarPlay에도 언제 들어온 AA든 처음부터 막히지 않는다.
#[test]
fn a_value_that_is_always_slow_never_locks_android_auto_that_joins_carplay() {
    let mut wrong = Vec::new();
    for (cost, method, ms) in [
        (1, MethodId::GetGearPStatus, 450), (2, MethodId::GetVehicleSpeed, 480), (10, MethodId::GetGearPStatus, 420),
        (10, MethodId::GetVehicleSpeed, 450), (20, MethodId::GetVehicleSpeed, 499), (20, MethodId::GetStatus, 499),
        (1, MethodId::IsReverseStatus, 300), (10, MethodId::IsRearViewOn, 300), (20, MethodId::IsRearViewOn, 420),
    ] {
        let mut locked = Vec::new();
        for watched in [0, 3000] {
            for join in (5..1900).step_by(130) {
                let mut car = Bench::new("join-slow", &[]);
                car.run(3000);
                (car.cost, car.always) = (cost, vec![(method, ms)]);
                car.seen.clear();
                car.due.push((car.ms, Due::Read(CP, 400)));
                car.run(watched + join);
                let start = car.ms;
                car.due.push((start, Due::Read(AA, 1000)));
                car.run(2500);
                let gaps = car.locked(AA, start);
                if car.first(AA, start).is_none_or(|f| f.1 == 0) || !gaps.is_empty() {
                    locked.push((watched + join, gaps.iter().map(|g| g.1).max().unwrap_or(0)));
                }
            }
        }
        if !locked.is_empty() {
            wrong.push(format!("every read {cost} ms, {method:?} {ms} ms: {} of 30, {locked:?}", locked.len()));
        }
    }
    println!("SIM AA joins CP, one value always slow: {wrong:#?}");
    assert!(wrong.is_empty(), "{}", wrong.len());
}

/// CarPlay만 볼 때 AA만 쓰는 안전 값이 늘 늦어도 온도·풍량·좌석처럼 CarPlay가 보여 주는 다른 값은 모두 계속 새로 읽는다.
/// 늦은 조회가 값 대신 오류로 끝나도 시간은 똑같이 썼으므로, 그 뒤의 조회는 순서도 시각도 달라지지 않는다.
#[test]
fn a_value_that_is_always_slow_leaves_time_for_all_other_reads() {
    use MethodId::{GetGearPStatus as Parked, GetStatus as Rule, GetVehicleSpeed as Speed};
    let mut wrong = Vec::new();
    for (costs, slow) in [
        (&[1, 10, 20, 60, 90][..], &[(Speed, 499)][..]), (&[1, 10, 20, 60, 90], &[(Rule, 499)]), (&[1, 10, 20, 30, 60, 90], &[(Rule, 420)]),
        (&[1, 20], &[(Parked, 499)]), (&[1, 10], &[(Parked, 250), (Rule, 250)]),
        (&[5, 10], &[(Speed, 499), (Rule, 350)]), (&[15], &[(Parked, 420), (Speed, 420)]),
        (&[1, 20], &[(Parked, 200), (Speed, 200), (Rule, 200)]),
    ] {
        for &cost in costs {
            let [good, bad] = [None, slow.last().map(|s| s.0)].map(|fails| {
                let mut car = Bench::new("starve", &[(CP, 400)]);
                (car.cost, car.always, car.fails) = (cost, slow.to_vec(), fails);
                car.run(5000);
                car.calls.clear();
                let start = car.ms;
                car.run(if cost <= 20 { 10_000 } else { 20_000 });
                let mut longest = 0;
                for other in car.s.core.state_reads() {
                    let mut last = start;
                    for at in car.calls.iter().filter(|c| c.1 == other.method).map(|c| c.0).chain([car.ms]) {
                        longest = longest.max(at - last);
                        last = at;
                    }
                }
                println!("SIM CP alone, every read {cost} ms, {slow:?}, {fails:?} fails: other values at most {longest} ms apart");
                if longest > if cost <= 20 { 3000 } else { 15_000 } {
                    wrong.push(format!("{cost} {slow:?} {fails:?}: {longest}"));
                }
                car.calls
            });
            if good != bad {
                wrong.push(format!("{cost} {slow:?}: other reads after an error"));
            }
        }
    }
    assert!(wrong.is_empty(), "{wrong:#?}");
}

/// CarPlay가 새 한 벌을 읽을 만큼 쉬지 않고 돌아오면 만료된 안전 값이 남아 있다. 그때 들어온 AA는 다섯 값을
/// 한 차례 읽는 동안만 막힌다.
#[test]
fn android_auto_that_joins_an_early_return_waits_for_one_round() {
    let cost = 34;
    for pause in (1500..2600).step_by(50) {
        for join in [0, 100, 200, 300, 400] {
            let mut car = Bench::new("early", &[]);
            car.cost = cost;
            for _ in 0..6 {
                car.ask(CP, 0, 0);
                car.run(400);
            }
            car.run(pause - 400);
            car.seen.clear();
            car.due.push((car.ms, Due::Read(CP, 400)));
            car.run(join);
            let start = car.ms;
            car.due.push((start, Due::Read(AA, 1000)));
            car.run(1500);
            let gaps = car.locked(AA, start);
            assert!(gaps.iter().all(|g| g.1 <= 6 * cost), "{pause} {join} {gaps:?}");
        }
    }
}

/// 1.5~2.4초 만에 돌아온 폰에는 새 한 벌을 읽지 않는다. 그때도 만료된 안전 값은 한 차례 읽고 답하므로, 알림을 받지 않고
/// 한 번만 묻는 폰도 막힌 답을 받지 않는다. 제품의 AA는 첫 값을 0.35초 안에 받아야 하므로 서버는 그 절반만 기다린다.
/// 그 안에 읽지 못하는 차에서도 거절하지 않고 받은 값을 보낸다.
#[test]
fn one_read_after_an_early_return_rests_on_new_safety_values() {
    let mut wrong = Vec::new();
    for (watched, back) in [(&[(CP, 400)][..], CP), (&[(CP, 400)], AA), (&[(AA, 1000), (CP, 400)], AA)] {
        for cost in [1, 10, 25, 60] {
            let (mut early, mut locked) = (0, 0);
            let mut car = Bench::new("early-one", &[]);
            car.cost = cost;
            for fd in car.phones {
                car.s.peers.get_mut(&fd).unwrap().subscribed = false;
            }
            for rest in (1000..2400).step_by(20) {
                car.due.extend(watched.iter().map(|&(phone, gap)| (car.ms, Due::Read(phone, gap))));
                car.run(1500 + 20 * cost + rest * 7 % 1000);
                car.due.retain(|d| !matches!(d.1, Due::Read(..)));
                car.run(rest);
                let now = car.at(car.ms);
                if car.s.has_demand(now) || car.s.state_due.unwrap() <= now {
                    continue;
                }
                early += 1;
                car.seen.clear();
                let start = car.ms;
                car.request(back, 0, 0, if back == AA { 345 } else { 600 });
                car.run(400);
                match car.first(back, start) {
                    Some((at, allowed)) if at <= 200 => locked += usize::from(allowed == 0),
                    other => wrong.push(format!("{cost} {rest} {other:?}")),
                }
            }
            println!("SIM one read after an early return, {watched:?} -> {back}, every read {cost} ms: locked {locked} of {early}");
            assert!(early >= 15, "{early}");
            if cost <= 25 && locked > 0 {
                wrong.push(format!("{watched:?} {back} {cost}: {locked} of {early}"));
            }
        }
    }
    assert!(wrong.is_empty(), "{wrong:?}");
}

/// 차에 없는 서비스의 안전 값은 기다리지 않는다. 한 벌이 늦어져 안전 값이 만료되어도 폰은 값을 받는다.
/// 그 서비스가 필요한 폰의 조작만 막힌다.
#[test]
fn a_missing_car_service_never_keeps_the_values_back() {
    for (service, open) in [(OemService::Regulation, [0, 1]), (OemService::System, [0, 1]), (OemService::Pgs, [0, 0])] {
        for readers in [&[(AA, 1000)][..], &[(CP, 400)], &[(AA, 1000), (CP, 400)]] {
            for after in 18..24 {
                let mut car = Bench::new("pause-missing", &[]);
                car.s.core.bridge(u64::MAX, 0xff & !(1 << (service as u8 - 1)));
                car.s.core.settings(35, Some(0x2a), Some(1));
                car.ask(CP, 0, 0);
                car.run(4000);
                car.seen.clear();
                car.cost = 25;
                car.slow = Some((after, 499));
                let start = car.ms;
                car.due.extend(readers.iter().map(|&(phone, gap)| (start, Due::Read(phone, gap))));
                car.run(4000);
                for &(phone, _) in readers {
                    let (at, allowed) = car.first(phone, start).unwrap();
                    assert!(at <= 2500 && allowed == open[phone], "{service:?} {phone} {after} {at} {allowed}");
                }
            }
        }
    }
}

/// 옛 온도 범위의 패널인지는 두 번 읽어 정한다. 첫 한 벌에서 시작한 두 번째 확인도 첫 답 전에 끝난다.
#[test]
fn an_old_panel_is_confirmed_before_the_first_answer_after_a_pause() {
    let mut car = Bench::new("pause-panel", &[]);
    car.getter(0, 0x107, 0, 0);
    car.run(3000);
    car.seen.clear();
    car.due.push((car.ms, Due::Read(CP, 400)));
    car.run(300);
    let first = car.seen.iter().find(|s| s.1 == CP && s.3[word::STATUS] == 0).unwrap();
    assert_eq!(first.3[word::OPERABLE] >> 20 & 7, dcc4::temperature::OLD);
}

/// 폰이 떠난 뒤 늦어진 안전 조회가 아직 열려 있을 때 폰이 돌아온다. 그 답은 새 안전 값을 읽는 차례를 미루지 않는다.
#[test]
fn a_phone_that_returns_during_a_slow_safety_read_is_not_locked() {
    let mut locked = Vec::new();
    for phone in [AA, CP] {
        for back in [2005, 2060, 2150, 2250] {
            let mut car = Bench::new("back", &[]);
            car.ask(phone, 0, 0);
            let zero = car.ms;
            car.run(330);
            car.ask(phone, 0, 0);
            car.run(1370);
            // 1800 ms의 안전 조회 한 차례에서 마지막 값이 늦는다.
            car.slow = Some((4, 499));
            car.run(back - 1700);
            assert_eq!(car.calls.last().unwrap(), &(zero + 1808, MethodId::GetStatus));
            assert!(car.s.queue.flight.is_some() && !car.s.has_demand(car.at(car.ms)));
            car.seen.clear();
            let start = car.ms;
            for _ in 0..4 {
                car.ask(phone, 0, 0);
                car.run(400);
            }
            let seen: Vec<_> = car.seen.iter().filter(|s| s.1 == phone && s.3[word::STATUS] == 0)
                .map(|s| (s.0 - start, s.3[word::CAN_WRITE])).collect();
            println!("SIM phone={phone} back at {back} ms during a slow safety read: {seen:?}");
            assert!(seen[0].0 <= 400, "{seen:?}");
            if seen.iter().any(|s| s.1 == 0) {
                locked.push((phone, back));
            }
        }
    }
    assert!(locked.is_empty(), "{locked:?}");
}

/// 폰이 없는 동안 카메라나 후진이 켜졌으면 돌아온 폰은 처음부터 막혀 있고, 누른 명령도 차에 가지 않는다.
#[test]
fn a_camera_or_reverse_during_the_pause_is_locked_from_the_first_answer() {
    for (phone, gap) in [(AA, 1000), (CP, 400)] {
        for (sign, cost) in [(0x501, 2), (0x601, 2), (0x501, 34), (0x601, 34)] {
            let mut car = Bench::new("pause-camera", &[]);
            car.cost = cost;
            car.run(1000);
            car.getter(0, sign, 0, 1);
            car.run(3000);
            (car.calls, car.seen) = (Vec::new(), Vec::new());
            car.due.push((car.ms, Due::Read(phone, gap)));
            car.run(30);
            car.tap(phone, 11, 1);
            car.run(3000);
            car.tap(phone, 11, 1);
            car.run(1000);
            let mut words = car.seen.iter().filter(|s| s.1 == phone).map(|s| s.3);
            assert!(words.clone().any(|w| w[word::STATUS] == 0) && words.all(|w| w[word::CAN_WRITE] == 0));
            assert!(car.writes().is_empty());
        }
    }
}

/// 답이 오지 않는 조회는 전처럼 0.5초에 끊고, 어떤 폰에도 조작을 허용하지 않는다.
#[test]
fn a_read_that_never_returns_still_closes_the_helper() {
    for after in 0..30 {
        let mut car = Bench::new("stuck", &[(AA, 1000)]);
        car.slow = Some((after, 60_000));
        while car.slow.is_some() {
            car.run(1);
        }
        let asked = car.calls.last().unwrap().0;
        car.run(asked + 499 - car.ms);
        assert!(car.s.bridge.is_some());
        car.s.tick(car.at(asked + 500));
        assert!(car.s.bridge.is_none() && car.s.lost == Some(Lost::Call));
        for role in [CallerRole::Aa, CallerRole::Cp] {
            let words = car.s.snapshot(role, car.at(asked + 500)).1;
            assert_eq!((words[word::STATUS], words[word::CAN_WRITE]), (3, 0));
        }
    }
}

/// 온도 알림은 게터를 읽게만 한다. 그때 게터가 아직 옛 값이면 0.1초 뒤 다시 읽어 양쪽 폰에 알린다.
#[test]
fn a_getter_behind_its_callback_is_read_once_more() {
    let mut car = Bench::new("late-getter", &[(CP, 400)]);
    let start = car.ms;
    let temperatures = [23.0f32.to_bits() as i32, 0, 73.0f32.to_bits() as i32, 0, 0, 0, 0, 0];
    car.callback(0, Event::DatcTemperatures, &temperatures);
    car.getter(50, 0x103, TEMP, float(23));
    car.run(1500);
    for phone in [AA, CP] {
        let seen = car.shown(phone, start, word::TEMP_HALF_C);
        println!("SIM late temperature getter phone={phone} {seen:?}");
        let at = seen.iter().find(|s| s.1 == 46).expect("new temperature").0;
        assert!(at <= 100 + 10 * COST, "{seen:?}");
    }
}

/// 알림에 실려 온 값은 게터의 옛 값으로 되돌아가지 않는다.
#[test]
fn a_value_in_the_callback_never_falls_back_to_the_old_getter() {
    let mut car = Bench::new("carried", &[(CP, 400)]);
    let start = car.ms;
    car.callback(0, Event::DatcClimate, &[1, 0, 0, 1, 0, 0]);
    car.getter(50, 0x103, AC, float(0));
    car.run(1500);
    for phone in [AA, CP] {
        let seen = car.shown(phone, start, word::AC);
        println!("SIM A/C button phone={phone} {seen:?}");
        assert_eq!(seen.iter().map(|s| s.1).collect::<Vec<_>>(), [0]);
        assert!(seen[0].0 <= COST, "{seen:?}");
    }
}

/// 알림이 이어져도 같은 게터는 100 ms에 한 번만 읽는다. 공조를 보는 폰이 없으면 확인용 조회도 더하지 않는다.
#[test]
fn frequent_callbacks_do_not_multiply_car_reads() {
    let turn = |tag: &str, readers: &[(usize, u64)], every: u64, steps: u64| {
        let mut car = Bench::new(tag, readers);
        let start = car.ms;
        for i in 0..steps {
            let value = 18 + (i % 9) as i32;
            let [c, f] = [value as f32, value as f32 * 1.8 + 32.0].map(|t| t.to_bits() as i32);
            car.callback(i * every, Event::DatcTemperatures, &[c, 0, f, 0, 0, 0, 0, 0]);
            car.getter(i * every, 0x103, TEMP, float(value));
        }
        // 이어지는 온도 알림 사이에 온 좌석 알림은 온도 조회의 간격을 기다리지 않는다.
        let seat = 5 * every + 3;
        car.callback(seat, Event::BcmDriverSeatHeat, &[2]);
        car.run(steps * every + 1000);
        // 단위 게터는 온도 알림마다 읽는 셋 가운데 하나다. 정기 조회는 1초에 한 번 읽는다.
        let at = |method| -> Vec<u64> {
            car.calls.iter().filter(|c| c.1 == method).map(|c| c.0 - start).collect()
        };
        let heat = at(MethodId::GetFrontSeatHeatDrvState);
        assert!(heat.iter().any(|t| (seat..seat + 10 * COST).contains(t)), "{heat:?}");
        let last = (steps - 1) * every;
        (at(MethodId::GetTemperatureUnit), last, car.shown(CP, start + last, word::TEMP_HALF_C))
    };
    for every in [40, 60, 90] {
        let steps = 9000 / every;
        let (hidden, last, _) = turn("burst-hidden", &[], every, steps);
        println!("SIM temperature callback every {every} ms, no phone: unit read {} times in 9 s", hidden.len());
        assert!(hidden.windows(2).all(|t| t[1] - t[0] >= 100), "{hidden:?}");
        assert!((last..=last + 100 + 10 * COST).contains(hidden.last().unwrap()), "{hidden:?}");
        let (shown, shown_last, phone) = turn("burst-shown", &[(CP, 400)], every, steps);
        assert_eq!(last, shown_last);
        println!("SIM temperature callback every {every} ms, CP reads: unit read {} times in 9 s", shown.len());
        assert!(shown.len() <= 90 + 10 + 4, "{shown:?}");
        let end = 2 * (18 + (steps as i32 - 1) % 9);
        assert!(phone.iter().any(|s| s.1 == end && s.0 <= 200 + 10 * COST), "{end} {phone:?}");
    }
    let (once, ..) = turn("one-hidden", &[], 100, 1);
    assert_eq!(once.len(), 1, "{once:?}");
}

/// 구독하는 폰이 둘이어도 차량은 한 번만 읽고, 구독만으로는 정기 조회를 하지 않는다.
#[test]
fn two_subscribers_share_one_set_of_car_reads() {
    let turn = |tag: &str, both: bool, readers: &[(usize, u64)]| {
        let mut car = Bench::new(tag, readers);
        let aa = car.phones[AA];
        car.s.peers.get_mut(&aa).unwrap().subscribed = both;
        let start = car.ms;
        car.callback(5, Event::DatcFan, &[6]);
        car.getter(0, 0x103, FAN, float(6));
        car.run(2000);
        let fans = [AA, CP].map(|phone| car.shown(phone, start, word::FAN));
        (car.calls.len(), fans)
    };
    let (one, fans) = turn("one-subscriber", false, &[(CP, 400)]);
    assert!(fans[AA].is_empty() && fans[CP] == [(5, 5)], "{fans:?}");
    let (two, fans) = turn("two-subscribers", true, &[(CP, 400)]);
    assert_eq!((two, &fans[AA]), (one, &fans[CP]));
    assert_eq!(fans[AA], [(5, 5)]);
    let (idle, fans) = turn("subscribed-only", true, &[]);
    assert!(idle <= 1, "{idle}");
    assert_eq!(fans[AA], [(5, 5)]);
}

/// 폰은 자기가 보낸 목표가 아니라 차량이 보고한 값만 받는다. 목표를 먼저 보여 주면 잠시 뒤 옛 값으로 되튄다.
#[test]
fn a_command_is_shown_when_the_car_reports_it_and_never_flashes_back() {
    let mut car = Bench::new("honest", &[(CP, 400)]);
    let start = car.ms;
    car.ask(CP, 11, 1);
    car.run(1500);
    assert_eq!(car.calls.iter().filter(|c| c.1.is_write()).count(), 1);
    let answer = car.seen.iter().find(|s| !s.2 && s.3[word::STATUS] == 1 && s.0 > start).unwrap();
    println!("SIM A/C command answer {} ms value {}", answer.0 - start, answer.3[word::AC]);
    assert_eq!(answer.3[word::AC], 1);
    for phone in [AA, CP] {
        let seen = car.shown(phone, start, word::AC);
        println!("SIM A/C command phone={phone} {seen:?}");
        let changes: Vec<_> = seen.iter().skip_while(|s| s.1 == 1).collect();
        assert_eq!(changes.len(), 1, "{seen:?}");
        // 차량이 바뀐 뒤 다음 확인 시각에 보인다. 가장 긴 확인 간격은 200 ms다.
        assert!((LAG..LAG + 200 + 5 * COST).contains(&changes[0].0), "{seen:?}");
    }
}

/// 차량이 빨리 답해도 다음 쓰기까지의 최소 간격은 줄지 않는다.
#[test]
fn a_fast_car_does_not_shorten_the_write_gap() {
    let mut car = Bench::new("write-gap", &[(CP, 400)]);
    let answer = |car: &Bench| car.seen.iter().rev().find(|s| !s.2).unwrap().3;
    car.ask(CP, 11, 1);
    car.getter(15, 0x103, AC, float(0));
    car.callback(20, Event::DatcClimate, &[1, 0, 0, 1, 0, 0]);
    car.run(40);
    assert_eq!(answer(&car)[word::AC], 1);
    car.ask(CP, 11, 0);
    car.run(5);
    assert_eq!(answer(&car)[word::STATUS..=word::WHY], [3, dcc4::WHY_BUSY]);
    car.run(60);
    car.ask(CP, 11, 0);
    car.run(20);
    assert_eq!(answer(&car)[word::STATUS], 1);
}

/// 알림으로 본 값을 바로 되돌리는 두 번째 누르기도 차량에 쓴다. 그때 게터는 아직 첫 번째 전의 값이다.
#[test]
fn a_second_quick_tap_is_written_while_the_getter_still_has_the_old_value() {
    // 명령, 표시 위치, DatcClimate 안의 순서. 처음 값은 AUTO와 SYNC만 0이다.
    let toggles = [("A/C", 11, word::AC, 2), ("AUTO", 12, word::AUTO, 1),
                   ("recirculation", 14, word::RECIRCULATION, 3), ("SYNC", 16, word::SYNC, 4)];
    for phone in [AA, CP] {
        for behind in [50, 80] {
            for (name, op, field, slot) in toggles {
                let what = format!("{name} phone={phone} getter {behind} ms behind");
                let mut car = Bench::new("second-tap", &[(CP, 400)]);
                car.lag = COST + 130 + behind;
                let mut flags = [1, 0, 1, 1, 0, 0];
                let old = flags[slot];
                let start = car.ms;
                car.tap(phone, op, old);
                car.run(60);
                let first = car.writes()[0] + COST;
                flags[slot] = 1 - old;
                car.callback(first + 130 - car.ms, Event::DatcClimate, &flags);
                car.run(first + 130 - car.ms);
                assert_eq!(car.seen.last().unwrap().3[field], 1 - old, "{what}");
                car.tap(phone, op, 1 - old);
                car.run(60);
                let writes = car.writes();
                println!("SIM second tap, {what}: writes at {:?}", writes.iter().map(|t| t - start).collect::<Vec<_>>());
                assert_eq!(writes.len(), 2, "{what}");
                assert!(writes[1] - first >= 80, "{what}");
                flags[slot] = old;
                car.callback(writes[1] + COST + 130 - car.ms, Event::DatcClimate, &flags);
                car.run(1500);
                assert_eq!(car.writes().len(), 2, "{what}");
                for viewer in [AA, CP] {
                    let mut seen = car.shown(viewer, start, field);
                    seen.retain(|s| s.0 >= first - start);
                    assert_eq!(seen.iter().map(|s| s.1).collect::<Vec<_>>(), [1 - old, old], "{what} {seen:?}");
                }
            }
        }
    }
}

/// 알림이 이미 확인한 명령을 확인용 게터의 옛 값이 되돌리지 않는다. 다음 명령도 막히지 않는다.
#[test]
fn a_confirmation_read_does_not_undo_what_the_callback_confirmed() {
    let fan = (3 << 8) | 5;
    for (name, op, expected, field, goal, kind, values, next) in [
        ("A/C", 11, 1, word::AC, 0, Event::DatcClimate, [1, 0, 0, 1, 0, 0].as_slice(), (22, fan)),
        ("fan", 22, fan, word::FAN, 5, Event::DatcFan, &[6], (11, 1)),
    ] {
        for heard in [5, 30, 58] {
            let mut car = Bench::new("confirmed", &[(CP, 400)]);
            let start = car.ms;
            car.tap(AA, op, expected);
            while car.writes().is_empty() {
                car.run(1);
            }
            let done = car.ms + COST;
            car.callback(COST + heard, kind, values);
            car.run(COST + 100);
            car.tap(AA, next.0, next.1);
            car.run(60);
            let answer = car.seen.iter().rev().find(|s| s.1 == AA && !s.2).unwrap().3[word::STATUS];
            car.run(1000);
            let mut seen = car.shown(AA, start, field);
            seen.retain(|s| s.0 >= done - start);
            println!("SIM {name} confirmed by a callback at +{heard} ms: next answer {answer}, shown {seen:?}");
            assert_eq!((answer, seen.iter().map(|s| s.1).collect::<Vec<_>>()), (1, vec![goal]), "{name} {heard}");
        }
    }
}
