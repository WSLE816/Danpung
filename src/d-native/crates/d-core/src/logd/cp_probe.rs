// SPDX-License-Identifier: GPL-3.0-or-later
//! 수동 기록 중 이미 검증된 숫자 행을 묶는다. 원문이나 위치를 저장하지 않는다.
//! 실제 수신 상태와 계기판 색상은 별개다. 이 값은 주 안내 송신에 쓰지 않는다.

#[derive(Default)]
pub(super) struct Probe {
    session: u16,
    live: bool,
    guard: bool,
    setup: Option<(i8, u8, u8)>,
    screen: (u16, u16, u8),
    route: Route,
}

#[derive(Default)]
struct Route {
    phase: u8, // 0 대기, 1 안내, 2 종료
    item2: bool,
    sets: u16,
    good: u32,
    pref: u32,
    last: String,
}

fn number(row: &str, key: &str) -> Option<u16> {
    row.split_ascii_whitespace()
        .find_map(|field| field.strip_prefix(key))?
        .parse()
        .ok()
}

impl Probe {
    // Only the live path of BasicFilter calls this. Do not consume ring replays.
    pub(super) fn observe(&mut self, line: &[u8]) -> bool {
        if !line.starts_with(b"cp") {
            return false;
        }
        let Ok(row) = std::str::from_utf8(line) else {
            return false;
        };
        let get = |k| number(row, k);
        if row.starts_with("cpsess v=2 ") {
            let Some(id @ 1..=9999) = get("n=") else {
                return false;
            };
            match get("ev=") {
                Some(1) => {
                    *self = Self::default();
                    if get("tr=") == Some(1) {
                        self.session = id;
                        self.live = true;
                        self.guard = get("why=") == Some(16);
                    }
                }
                Some(3) if id == self.session => self.live = false,
                _ => return false,
            }
            return true;
        }
        if !self.live {
            return false;
        }
        if row.starts_with("cplayout v=2 ") {
            if get("n=") != Some(self.session) || !matches!(get("ev="), Some(1 | 2)) {
                return false;
            }
            if get("info=") == Some(1) {
                self.screen = (
                    get("wmm=").unwrap_or(0),
                    get("hmm=").unwrap_or(0),
                    match get("edge=") {
                        Some(1) => 1,
                        Some(2) => 2,
                        _ => 0,
                    },
                );
            }
            if get("setup=") == Some(1) {
                if let (Some(offer @ 0..=15), Some(enabled @ 0..=15)) = (get("offer="), get("en="))
                {
                    let mode = match (enabled, get("sg="), get("sp=")) {
                        _ if enabled & !offer != 0 => return false,
                        (0 | 4, Some(0), Some(0)) => 0,
                        (1 | 5, Some(1), Some(0)) => 1,
                        (3 | 7 | 11 | 15, Some(1), Some(1)) => 2,
                        _ => -1,
                    };
                    self.setup = Some((mode, offer as u8, enabled as u8));
                }
            }
            return true;
        }
        if !row.starts_with("cpdiag v=1 ") {
            return false;
        }
        let r = &mut self.route;
        match get("stage=") {
            Some(7)
                if get("fresh=").is_some_and(|v| v & 1 != 0)
                    && get("failed=").is_some_and(|v| v & 1 == 0) =>
            {
                match get("state=") {
                    Some(1) if r.phase != 1 => {
                        if r.phase == 2 {
                            *r = Route::default();
                        }
                        r.phase = 1;
                    }
                    Some(0) if r.phase == 1 || r.sets > 0 => r.phase = 2,
                    _ => return false,
                }
            }
            Some(18) if get("active=") == Some(1) && get("item2=") == Some(1) => {
                if r.phase == 2 {
                    *r = Route::default();
                }
                r.phase = 1;
                r.item2 = true;
            }
            Some(16) if r.phase != 2 && r.sets < 9999 && get("ok=") == Some(1) => {
                let (Some(n @ 1..=8), Some(off), Some(good), Some(pref)) =
                    (get("lanes="), get("off="), get("good="), get("pref="))
                else {
                    return false;
                };
                if off | good | pref != (1 << n) - 1 || off & good | off & pref | good & pref != 0 {
                    return false;
                }
                r.last.clear();
                for i in 0..n {
                    let bit = 1 << i;
                    r.last.push(if good & bit != 0 {
                        '1'
                    } else if pref & bit != 0 {
                        '2'
                    } else {
                        '0'
                    });
                }
                r.sets += 1;
                r.good += good.count_ones();
                r.pref += pref.count_ones();
            }
            _ => return false,
        }
        true
    }

    pub(super) fn snapshot(&self) -> Option<String> {
        if self.session == 0 {
            return None;
        }
        let (mode, offer, enabled) = self
            .setup
            .map_or((-1, -1, -1), |(m, o, e)| (m, o as i8, e as i8));
        let (w, h, edge) = self.screen;
        let r = &self.route;
        let last = if r.last.is_empty() { "-" } else { &r.last };
        Some(format!(
            "v1;{};{};{mode};{offer};{enabled};{w};{h};{edge};{};{};{};{};{};{};{last}",
            self.session,
            self.live as u8,
            self.guard as u8,
            r.phase,
            r.item2 as u8,
            r.sets,
            r.good,
            r.pref
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn distinguishes_negotiation_route_and_real_lane_ranks() {
        let mut p = Probe::default();
        assert!(p.snapshot().is_none());
        let first = b"cpsess v=2 ev=1 n=1 tr=1 why=16";
        let full =
            b"cplayout v=2 ev=2 n=2 info=1 wmm=292 hmm=110 edge=1 setup=1 offer=15 en=15 sg=1 sp=1";
        let active = b"cpdiag v=1 stage=7 fresh=31 failed=0 state=1";
        let ranked = b"cpdiag v=1 stage=16 lanes=2 off=0 good=1 pref=2 ok=1";
        let tied = b"cpdiag v=1 stage=16 lanes=2 off=0 good=0 pref=3 ok=1";
        assert!(!p.observe(ranked));
        assert!(p.observe(first));
        assert!(!p.observe(full));
        assert!(p.observe(b"cplayout v=2 ev=1 n=1 info=0 setup=1 offer=7 en=4 sg=0 sp=0"));
        assert_eq!(
            p.snapshot().as_deref(),
            Some("v1;1;1;0;7;4;0;0;0;1;0;0;0;0;0;-")
        );
        assert!(p.observe(b"cpsess v=2 ev=3 n=1 tr=1"));
        assert!(!p.observe(tied));
        assert!(p.observe(b"cpsess v=2 ev=1 n=2 tr=1 why=0"));
        assert!(p.observe(full));
        assert!(p.observe(active));
        assert!(p.observe(b"cpdiag v=1 stage=18 active=1 item2=1"));
        assert_eq!(
            p.snapshot().as_deref(),
            Some("v1;2;1;2;15;15;292;110;1;0;1;1;0;0;0;-")
        );
        assert!(!p.observe(b"cpdiag v=1 stage=16 lanes=2 off=0 good=1 pref=3 ok=1"));
        assert!(!p.observe(b"cpdiag v=1 stage=16 lanes=2 off=0 good=1 pref=0 ok=1"));
        assert!(p.observe(tied));
        assert_eq!(
            p.snapshot().as_deref(),
            Some("v1;2;1;2;15;15;292;110;1;0;1;1;1;0;2;22")
        );
        assert!(p.observe(b"cpdiag v=1 stage=7 fresh=1 failed=0 state=0"));
        assert!(!p.observe(ranked));
        assert!(p.observe(active));
        assert!(p.observe(ranked));
        assert_eq!(
            p.snapshot().as_deref(),
            Some("v1;2;1;2;15;15;292;110;1;0;1;0;1;1;1;12")
        );
        assert!(p.observe(b"cpsess v=2 ev=3 n=2 tr=1"));
        assert_eq!(
            p.snapshot().as_deref(),
            Some("v1;2;0;2;15;15;292;110;1;0;1;0;1;1;1;12")
        );
        assert!(p.observe(first));
        assert_eq!(
            p.snapshot().as_deref(),
            Some("v1;1;1;-1;-1;-1;0;0;0;1;0;0;0;0;0;-")
        );
    }
}
