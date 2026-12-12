// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO와 호환되는 장착 기능 캐시. 차량·사양·펌웨어 범위가 일치하는 값만 읽는다.

pub(super) const ALL: u32 = (1 << 22) - 1;
pub(super) const EQUIPMENT: u32 = (1 << 4) | (1 << 6) | (1 << 10) | (1 << 12) | (127 << 15);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DetectedCache {
    pub(super) detected: u32,
    pub(super) steps: u32,
    pub(super) known: u32,
    pub(super) seats: [i32; 4],
    pub(super) steer: i32,
}

impl Default for DetectedCache {
    fn default() -> Self {
        Self {
            detected: 0,
            steps: 0,
            known: 0,
            seats: [-1; 4],
            steer: 0,
        }
    }
}

fn uint(text: &str, max: u32) -> Option<u32> {
    let value = text.parse::<u32>().ok()?;
    (value <= max && value.to_string() == text).then_some(value)
}

impl DetectedCache {
    pub fn parse(text: &str, scope: &str) -> Option<Self> {
        if text.len() > 512 || !text.is_ascii() || text.contains(['\r', '\0']) || scope.len() > 164
        {
            return None;
        }
        let tokens: Vec<_> = scope.split('|').collect();
        if tokens.len() != 3
            || tokens.iter().any(|s| {
                s.is_empty()
                    || !s
                        .bytes()
                        .all(|c| c.is_ascii_alphanumeric() || b"_-.".contains(&c))
            })
        {
            return None;
        }
        let fields: Vec<_> = text
            .strip_suffix('\n')
            .unwrap_or(text)
            .split('\n')
            .map(|line| line.split_once('='))
            .collect::<Option<_>>()?;
        if fields.len() != 7 {
            return None;
        }
        let get = |key| {
            fields
                .iter()
                .find(|(name, _)| *name == key)
                .map(|(_, v)| *v)
        };
        let version = get("v")?;
        if !matches!(version, "1" | "2") || get("scope")? != scope {
            return None;
        }
        let mut detected = uint(get("detected")?, ALL)? & EQUIPMENT;
        if version == "1" {
            detected &= !((1 << 4) | (1 << 10));
        }
        let mut opts = get("seat_opts")?.split(',');
        let mut seats = [-1; 4];
        for opt in &mut seats {
            let token = opts.next()?;
            *opt = match token {
                "-1" => -1,
                _ => uint(token, 6).filter(|v| *v > 0)? as i32,
            };
        }
        if opts.next().is_some() {
            return None;
        }
        Some(Self {
            detected,
            steps: uint(get("steps")?, 127)?,
            known: uint(get("steps_known")?, 127)?,
            seats,
            steer: uint(get("steer_opt")?, 2)? as i32,
        })
    }

    pub fn serialize(&self, scope: &str) -> String {
        let [a, b, c, d] = self.seats;
        format!("v=2\nscope={scope}\ndetected={}\nsteps={}\nsteps_known={}\nseat_opts={a},{b},{c},{d}\nsteer_opt={}\n", self.detected, self.steps, self.known, self.steer)
    }

    pub(super) fn step(&mut self, index: usize, high: bool) {
        self.known |= 1 << index;
        if high {
            self.steps |= 1 << index;
        } else {
            self.steps &= !(1 << index);
        }
    }
}
