// SPDX-License-Identifier: GPL-3.0-or-later
//! One CP DCL1 exchange. Android owns the connection and performs one bounded
//! read, send or publication per step. No JNI object or socket is retained.
//! Incoming events and PINGs never restart the command deadline.
use super::{request, response, MAX_REQUEST, MAX_RESPONSE, REPLY_WORDS};
use crate::vehicle::client;
use core::mem::MaybeUninit;
use d_climate_wire::{dcl1, Dcl1, MAX_REQUEST_MS};
use d_kitkat_rt::jni::{ByteArray, IntArray};

// The first 14 words also carry the idle/park scheduler (vehicle op 130).
const PUMP: usize = 14;
const META: usize = 10;
const WORDS: usize = PUMP + META + REPLY_WORDS;
const START: i32 = 256;
const ISSUE: i32 = 257;
const WAIT: i32 = 258;
const NEXT: i32 = 259;

const SEND: i32 = 256;
const RECEIVE: i32 = 257;
const ANNOUNCE: i32 = 258;
const PUBLISH: i32 = 259;

// Resume point after an Android action.
const READ: i32 = 1;
const INPUT: i32 = 2;
const SUBSCRIBED: i32 = 3;
const RESUME: i32 = 4;
const DONE: i32 = 5;

const IDLE: i32 = -2;
const HELLO: i32 = -1;

fn pair(lo: i32, hi: i32) -> i64 {
    (i64::from(hi) << 32) | i64::from(lo as u32)
}

struct Link<'a> {
    pump: &'a mut [i32; PUMP],
    header: &'a mut [i32; META],
    words: &'a mut [i32; REPLY_WORDS],
    now: i64,
}

impl<'a> Link<'a> {
    fn open(state: &'a mut [i32], now: i64) -> Option<Self> {
        let (pump, rest) = state.split_first_chunk_mut()?;
        let (header, values) = rest.split_first_chunk_mut()?;
        let words = values.try_into().ok()?;
        (now >= 0).then_some(Self {
            pump,
            header,
            words,
            now,
        })
    }

    fn remaining(&self) -> Option<i32> {
        let deadline = pair(self.header[2], self.header[3]);
        let left = deadline.checked_sub(self.now)?;
        (left > 0).then_some(left.min(i64::from(MAX_REQUEST_MS)) as i32)
    }

    fn send(&mut self, msg: Dcl1, resume: i32, dst: &mut [u8]) -> Option<i32> {
        self.header[1] = self.remaining()?;
        self.header[0] = i32::try_from(msg.encode(dst).ok()?).ok()?;
        self.header[6] = resume;
        Some(SEND)
    }

    fn listen(&mut self, wait: i32) -> Option<i32> {
        if !(1..=MAX_REQUEST_MS).contains(&wait) {
            return None;
        }
        self.header[0] = 0;
        self.header[1] = wait;
        self.header[6] = INPUT;
        Some(RECEIVE)
    }

    fn resume(&mut self) -> Option<i32> {
        if self.header[7] == IDLE {
            Some(1)
        } else {
            self.listen(self.remaining()?)
        }
    }

    fn input(&mut self, bytes: &[u8], dst: &mut [u8]) -> Option<i32> {
        let operation = self.header[7];
        if bytes.is_empty() {
            return (operation == IDLE).then_some(0);
        }
        // An idle read may wake at the poll boundary. The event belongs
        // to the connection, independently of the idle timer.
        if operation != IDLE && self.now > pair(self.header[2], self.header[3]) {
            return None;
        }
        let (code, values) = response(bytes)?;
        let [seq, info, body @ ..] = &values;
        self.header[8] = *seq;
        self.header[9] = *info;
        self.words.copy_from_slice(body);
        if operation == HELLO {
            return if code == dcl1::HELLO_OK {
                self.send(Dcl1::Sub { mask: u32::MAX }, SUBSCRIBED, dst)
            } else {
                None
            };
        }
        let kind = i32::from(code);
        match client::pump(client::EVENT, kind, *seq, self.pump, self.now)? {
            0 if operation >= 0 => {
                if client::pump(client::MATCH_ID, kind, *seq, self.pump, self.now)? != 1 {
                    return None;
                }
                let answer = client::response(operation, *info, self.words)?;
                self.header[9] = answer & 255;
                if answer & 256 == 0 {
                    return Some(answer);
                }
                self.header[6] = DONE;
                Some(PUBLISH)
            }
            1 => {
                self.header[6] = RESUME;
                Some(ANNOUNCE)
            }
            2 => self.resume(),
            3 => {
                if operation == IDLE {
                    let limit = self.now.checked_add(i64::from(MAX_REQUEST_MS))?;
                    self.header[2] = limit as i32;
                    self.header[3] = (limit >> 32) as i32;
                }
                self.send(Dcl1::Pong { nonce: *seq as u32 }, RESUME, dst)
            }
            _ => None,
        }
    }

    // Slots 0,1 are the request arguments on entry, and byte count, timeout
    // for Android IO. 2..6 carry absolute times. 6,7 hold the continuation
    // and request kind. 8,9 hold the snapshot sequence and caps or result.
    fn step(&mut self, event: i32, bytes: &[u8], dst: &mut [u8]) -> Option<i32> {
        if event == NEXT && self.now < pair(self.header[4], self.header[5]) {
            return None;
        }
        let resume = self.header[6];
        self.header[6] = 0;
        self.header[4] = self.now as i32;
        self.header[5] = (self.now >> 32) as i32;
        let a = self.header[0];
        let b = self.header[1];
        match event {
            START => {
                self.header[7] = HELLO;
                let msg = request(i32::from(dcl1::HELLO), &[], pair(a, b) as u64)?;
                self.send(msg, READ, dst)
            }
            ISSUE if a >= 0 => {
                self.header[7] = a;
                let limit = self.remaining()?;
                let id = client::pump(client::NEXT_ID, 0, 0, self.pump, self.now)?;
                let msg = request(i32::from(dcl1::REQ), &[id, a, b, limit], 0)?;
                self.send(msg, READ, dst)
            }
            WAIT => {
                self.header[7] = IDLE;
                self.listen(a)
            }
            NEXT => match resume {
                READ => self.listen(self.remaining()?),
                INPUT => self.input(bytes, dst),
                SUBSCRIBED if self.now <= pair(self.header[2], self.header[3]) => {
                    self.header[6] = DONE;
                    Some(ANNOUNCE)
                }
                RESUME => self.resume(),
                DONE => Some(if self.header[7] == HELLO {
                    1
                } else {
                    self.header[9]
                }),
                _ => None,
            },
            _ => None,
        }
    }
}

pub(super) fn drive(
    event: i32,
    fields: &IntArray<'_>,
    packet: &ByteArray<'_>,
    now: i64,
) -> Option<i32> {
    let mut scratch = [MaybeUninit::uninit(); WORDS];
    let state = fields.read_all(&mut scratch).ok()?;
    let mut step = Link::open(state, now)?;
    let mut src = [MaybeUninit::uninit(); MAX_RESPONSE];
    let bytes: &[u8] = if event == NEXT && step.header[6] == INPUT {
        let count = usize::try_from(step.header[0]).ok()?;
        packet.read(0, src.get_mut(..count)?).ok()?
    } else {
        &[]
    };
    let mut dst = [0u8; MAX_REQUEST];
    let result = step.step(event, bytes, &mut dst)?;
    if result == SEND {
        packet
            .write(0, dst.get(..usize::try_from(step.header[0]).ok()?)?)
            .ok()?;
    }
    fields.write(0, state).ok()?;
    Some(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    use d_climate_wire::BUILD_HASH;

    #[derive(Clone, Copy)]
    struct Peer {
        clock: i64,
        state: [i32; WORDS],
        frame: [u8; MAX_REQUEST],
    }

    impl Peer {
        fn new(at: i64) -> Self {
            Self {
                clock: at,
                state: [0; WORDS],
                frame: [0; MAX_REQUEST],
            }
        }
        fn begin(&mut self, mode: i32, args: i64, budget: i64) -> Option<i32> {
            let until = self.clock + budget;
            self.state[14..18].copy_from_slice(&[
                args as i32,
                (args >> 32) as i32,
                until as i32,
                (until >> 32) as i32,
            ]);
            Link::open(&mut self.state, self.clock)?.step(mode, &[], &mut self.frame)
        }
        fn resume(&mut self, ms: i64, incoming: Option<Dcl1>) -> Option<i32> {
            self.clock += ms;
            let mut packet = [0; MAX_RESPONSE];
            let n = incoming.map_or(0, |msg| msg.encode(&mut packet).unwrap());
            Link::open(&mut self.state, self.clock)?.step(NEXT, &packet[..n], &mut self.frame)
        }
        fn sent(&self) -> Dcl1 {
            Dcl1::decode(&self.frame[..self.state[14] as usize]).unwrap()
        }
        fn reading(&mut self) {
            assert_eq!(self.begin(ISSUE, pair(0, -1), 600), Some(SEND));
            assert_eq!(
                self.sent(),
                Dcl1::Req {
                    req_id: 1,
                    dcc4_op: 0,
                    expected: -1,
                    deadline_ms: 600
                }
            );
            assert_eq!(self.resume(10, None), Some(RECEIVE));
            assert_eq!(self.state[15], 590);
        }
    }

    #[test]
    fn subscribe_must_follow_authenticated_hello_and_precede_publication() {
        let mut p = Peer::new(0xffff_fff0);
        let msg = Dcl1::HelloOk {
            epoch: 7,
            caps_mask: 7,
            words: [5; REPLY_WORDS],
        };
        assert_eq!(p.begin(START, BUILD_HASH as i64 ^ 1, 500), None);
        assert_eq!(p.begin(START, BUILD_HASH as i64, 500), Some(SEND));
        assert!(matches!(
            p.sent(),
            Dcl1::Hello {
                build_hash: BUILD_HASH,
                ..
            }
        ));
        assert_eq!(p.resume(32, None), Some(RECEIVE));
        assert_eq!(p.state[15], 468);
        let mut other = p;
        assert_eq!(other.resume(1, Some(Dcl1::Ping { nonce: 7 })), None);
        assert_eq!(p.resume(1, Some(msg)), Some(SEND));
        assert_eq!(p.sent(), Dcl1::Sub { mask: u32::MAX });
        let mut old = p;
        assert_eq!(old.resume(468, None), None);
        assert_eq!(p.resume(1, None), Some(ANNOUNCE));
        assert_eq!(p.state[23], 7);
        assert_eq!(&p.state[24..], &[5; REPLY_WORDS]);
        assert_eq!(p.resume(1, None), Some(1));
        assert_eq!(p.resume(0, None), None);
    }

    #[test]
    fn events_ping_and_stale_replies_cannot_extend_a_request_or_replace_its_id() {
        let mut p = Peer::new(0x1_ffff_fff0);
        p.reading();
        let event = Dcl1::Evt {
            seq: u32::MAX,
            caps_mask: 7,
            words: [3; REPLY_WORDS],
        };
        assert_eq!(p.resume(5, Some(event)), Some(ANNOUNCE));
        assert_eq!(p.state[22], -1);
        assert_eq!(p.resume(5, None), Some(RECEIVE));
        assert_eq!(p.resume(5, Some(event)), Some(RECEIVE));
        let wrapped = Dcl1::Evt {
            seq: 0,
            caps_mask: 1,
            words: [0; REPLY_WORDS],
        };
        assert_eq!(p.resume(5, Some(wrapped)), Some(ANNOUNCE));
        assert_eq!(p.resume(5, None), Some(RECEIVE));
        assert_eq!(p.resume(5, Some(Dcl1::Ping { nonce: 42 })), Some(SEND));
        assert_eq!(p.sent(), Dcl1::Pong { nonce: 42 });
        assert_eq!(p.resume(10, None), Some(RECEIVE));
        assert_eq!(p.state[15], 550);
        let reply = |id| {
            Some(Dcl1::Rep {
                req_id: id,
                why: 0,
                words: [0; REPLY_WORDS],
            })
        };
        assert_eq!(Peer { ..p }.resume(1, reply(2)), None);
        assert_eq!(Peer { ..p }.resume(-1, reply(1)), None);
        assert_eq!(Peer { ..p }.resume(551, reply(1)), None);
        assert_eq!(Peer { ..p }.resume(551, Some(event)), None);
        assert_eq!(p.resume(550, reply(1)), Some(PUBLISH));
        assert_eq!(p.resume(11, None), Some(0));
        assert_eq!(p.begin(ISSUE, pair(0, -1), 29), Some(SEND));
        assert!(matches!(
            p.sent(),
            Dcl1::Req {
                req_id: 2,
                deadline_ms: 29,
                ..
            }
        ));
    }

    #[test]
    fn idle_read_accepts_no_reply_and_bounds_each_control_write() {
        let mut p = Peer::new(17);
        assert_eq!(p.begin(WAIT, 0, 0), None);
        assert_eq!(p.begin(WAIT, 601, 0), None);
        assert_eq!(p.begin(WAIT, 100, 0), Some(RECEIVE));
        assert_eq!(Peer { ..p }.resume(100, None), Some(0));
        assert_eq!(
            Peer { ..p }.resume(
                20,
                Some(Dcl1::Rep {
                    req_id: 1,
                    why: 0,
                    words: [0; REPLY_WORDS]
                })
            ),
            None
        );
        assert_eq!(p.resume(100, Some(Dcl1::Ping { nonce: 12 })), Some(SEND));
        assert_eq!(p.state[15], 600);
        assert_eq!(p.resume(1, None), Some(1));
    }
}
