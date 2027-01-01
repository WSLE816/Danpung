// SPDX-License-Identifier: GPL-3.0-or-later
//! Host-side encoder. The JAR receives a closed table of allowed OEM calls.
//! Call numbers and integer order match the existing NavigationCluster API.
use super::catalog::CASES;
use std::fmt::Write;

const NAMES: [&str; 6] = ["lane", "tbt", "clunew", "remain", "sub", "trap"];
const DIST: [i32; 9] = [457, 400, 300, 200, 150, 100, 50, 30, 20];
const BARS: [i32; 17] = [
    10, 20, 30, 40, 50, 60, 70, 80, 90, 0, 10, 0, 10, 100, 90, 100, 90,
];
const PAIR: [[u8; 3]; 10] = [
    [5, 14, 10],
    [14, 14, 10],
    [11, 14, 10],
    [5, 5, 7],
    [6, 16, 18],
    [11, 16, 18],
    [6, 1, 3],
    [9, 9, 12],
    [14, 9, 12],
    [5, 9, 13],
];

struct Call {
    opcode: u8,
    body: Vec<u8>,
}
impl Call {
    fn args(opcode: u8, values: &[i32]) -> Self {
        Self {
            opcode,
            body: values.iter().flat_map(|v| v.to_be_bytes()).collect(),
        }
    }
    fn tbt(kind: i32, side: i32, meters: i32, bar: i32, direction: i32, error: i32) -> Self {
        Self::args(
            2,
            &[
                kind,
                side,
                0,
                0,
                0,
                bar,
                error,
                (direction as f32).to_bits() as i32,
                (meters as f32).to_bits() as i32,
            ],
        )
    }
    fn turn(m: i32, bar: i32) -> Self {
        Self::tbt(13, 0, m, bar, 90, 0)
    }
    fn lanes(data: &[[u8; 3]]) -> Self {
        assert!(data.len() <= 16);
        let mut frame = vec![0; 81];
        frame[0] = 0xf1;
        frame[1] = data.len() as u8;
        for (i, [color, first, second]) in data.iter().copied().enumerate() {
            frame[3 + i] = color;
            frame[19 + 3 * i] = first;
            frame[20 + 3 * i] = second;
        }
        Self {
            opcode: 1,
            body: frame,
        }
    }
    fn trap(bar: i32) -> Self {
        Self::args(
            7,
            &[
                0, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, bar, 0, 0, 0, 1, 9, 0, 0, 0, 1, 0,
            ],
        )
    }
    fn mask(&self) -> u8 {
        match self.opcode {
            1 => 1,
            2 => 2,
            3 | 4 => 4,
            5 => 8,
            6 => 16,
            7 => 32,
            _ => unreachable!(),
        }
    }
    fn encode(&self, row: &mut Vec<u8>) {
        row.push(self.opcode);
        row.extend_from_slice(&self.body);
    }
}

fn gauge(m: i32) -> i32 {
    (m * 100 + 228) / 457
}
fn steps(id: &str) -> Vec<Vec<Call>> {
    use Call as C;
    let base = || C::turn(30, 30);
    let far = || C::tbt(67, 0, 300, gauge(300), 90, 0);
    match id {
        "a" => (0..=10).map(|n| vec![C::turn(30, n * 10)]).collect(),
        "b" => DIST.map(|d| vec![C::turn(d, 30)]).into(),
        "c" => DIST.map(|d| vec![C::turn(d, gauge(d))]).into(),
        "d" => DIST
            .map(|d| vec![C::turn(d, 30), C::args(5, &[d, 0, 0, 0])])
            .into(),
        "e" => {
            let mut v = vec![vec![base()]];
            for values in [
                [1, 67, 0, 0, 0],
                [1, 70, 0, 0, 0],
                [1, 67, 70, 1, 1],
                [2, 67, 70, 1, 1],
                [1, 13, 0, 0, 0],
                [0; 5],
            ] {
                v.push(vec![base(), C::args(3, &values)]);
            }
            v
        }
        "f" => {
            let mut v = vec![vec![base()]];
            for values in [
                [0, 0, 300, 0, 0, 0, 0, 0, 0],
                [1, 5, 1, 0, 0, 0, 0, 0, 0],
                [0, 0, 300, 0, 0, 800, 0, 0, 0],
                [0; 9],
            ] {
                v.push(vec![base(), C::args(6, &values)]);
            }
            v
        }
        "g" => [0, 65535, 0, 65535]
            .map(|s| vec![C::tbt(13, s, 30, 30, 90, 0)])
            .into(),
        "h" => BARS.map(|b| vec![C::turn(30, b)]).into(),
        "i" => [8usize, 9, 10, 12, 16]
            .map(|count| {
                let mut v = vec![[1, 1, 0]; count];
                v[count - 1][0] = 2;
                vec![far(), C::lanes(&v)]
            })
            .into(),
        "j" => [[1, 1, 0], [1, 0, 0], [0, 1, 0], [3, 0, 0]]
            .map(|s| vec![far(), C::lanes(&[[1, 1, 0], s, [1, 1, 0], [1, 1, 0]])])
            .into(),
        "k" => {
            let mut v: Vec<_> = PAIR
                .iter()
                .map(|p| vec![far(), C::lanes(&[*p, [1, 1, 0]])])
                .collect();
            v.push(vec![far(), C::lanes(&[[1, 1, 0], [2, 1, 0], [3, 1, 0]])]);
            v
        }
        "l" => {
            let mut v = vec![vec![base()]];
            for b in [90, 70, 50, 30, 10, 0, 100] {
                v.push(vec![base(), C::trap(b)]);
            }
            v
        }
        _ => unreachable!(),
    }
}

fn clear() -> [Call; 7] {
    [
        Call::lanes(&[]),
        Call::args(4, &[0; 5]),
        Call::args(5, &[65535, 15, 15, 0]),
        Call::args(6, &[0; 9]),
        Call::trap(0),
        Call::tbt(2, 65535, -1, 254, 0, -2),
        Call::tbt(1, 0, 0, 0, 0, 0),
    ]
}

fn row(text: &mut String, bytes: &[u8]) {
    for value in bytes {
        write!(text, "{value:02x}").unwrap();
    }
    text.push('\n');
}

pub fn encode() -> String {
    let mut text = String::new();
    row(&mut text, b"DPT1");
    row(&mut text, &[CASES.len() as u8]);
    for (id, count, types) in CASES {
        let entries = steps(id);
        assert_eq!(entries.len(), usize::from(count));
        let mask = entries.iter().flatten().fold(1, |v, c| v | c.mask());
        let actual: Vec<_> = NAMES
            .into_iter()
            .enumerate()
            .filter(|(n, _)| mask & (1 << n) != 0)
            .map(|(_, t)| t)
            .collect();
        assert_eq!(types, actual.join(","));
        row(&mut text, &[id.as_bytes()[0], count, mask]);
        for calls in entries {
            let mut data = vec![calls.len() as u8];
            for call in calls {
                call.encode(&mut data);
            }
            row(&mut text, &data);
        }
    }
    let clears = clear();
    row(&mut text, &[clears.len() as u8]);
    for call in clears {
        let mut data = vec![call.mask()];
        call.encode(&mut data);
        row(&mut text, &data);
    }
    text
}

#[test]
fn closed_table_matches_every_step_and_clear_mask() {
    assert_eq!(encode(), include_str!("catalog.hex").replace("\r\n", "\n"));
    assert_eq!(CASES.iter().map(|c| u32::from(c.1)).sum::<u32>(), 99);
}
