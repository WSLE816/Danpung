// SPDX-License-Identifier: GPL-3.0-or-later
use crate::{dcb1, dcc4, dcl1, Error, ListenerEventKind, MethodId, OemService, Protocol};

pub const MAX_DEADLINE_MS: u16 = 650;
pub const MAX_ARGS: usize = 8;
type Words = [i32; dcc4::REPLY_WORDS];
type Args = [i32; MAX_ARGS];

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub enum CallerRole {
    Aa = 1,
    Cp = 2,
}

impl TryFrom<u8> for CallerRole {
    type Error = Error;
    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            1 => Ok(Self::Aa),
            2 => Ok(Self::Cp),
            _ => Err(Error::InvalidField),
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Dcl1 {
    Hello {
        role: CallerRole,
        abi_ver: u32,
        build_hash: u64,
    },
    HelloOk {
        epoch: u32,
        caps_mask: u64,
        words: Words,
    },
    Req {
        req_id: u32,
        dcc4_op: u8,
        expected: i32,
        deadline_ms: u16,
    },
    Rep {
        req_id: u32,
        why: i32,
        words: Words,
    },
    Sub {
        mask: u32,
    },
    Evt {
        seq: u32,
        caps_mask: u64,
        words: Words,
    },
    Ping {
        nonce: u32,
    },
    Pong {
        nonce: u32,
    },
    Bye,
}

impl Dcl1 {
    fn validate(&self) -> Result<(), Error> {
        if let Self::Req {
            dcc4_op,
            deadline_ms,
            ..
        } = self
        {
            if *dcc4_op > dcc4::ops::SET_STEER_HEAT || *deadline_ms > MAX_DEADLINE_MS {
                return Err(Error::InvalidField);
            }
        }
        Ok(())
    }

    /// 전체 프레임을 쓰고 길이를 돌려준다. 오류가 난 버퍼는 송신하지 않는다.
    pub fn encode(&self, out: &mut [u8]) -> Result<usize, Error> {
        self.validate()?;
        Protocol::Dcl1.encode(out, |w| {
            Ok(match self {
                Self::Hello {
                    role,
                    abi_ver,
                    build_hash,
                } => {
                    w.put(&[*role as u8])?;
                    w.put(&abi_ver.to_le_bytes())?;
                    w.put(&build_hash.to_le_bytes())?;
                    dcl1::HELLO
                }
                Self::HelloOk {
                    epoch,
                    caps_mask,
                    words,
                } => {
                    w.put(&epoch.to_le_bytes())?;
                    w.put(&caps_mask.to_le_bytes())?;
                    w.words(words)?;
                    dcl1::HELLO_OK
                }
                Self::Req {
                    req_id,
                    dcc4_op,
                    expected,
                    deadline_ms,
                } => {
                    w.put(&req_id.to_le_bytes())?;
                    w.put(&[*dcc4_op])?;
                    w.put(&expected.to_le_bytes())?;
                    w.put(&deadline_ms.to_le_bytes())?;
                    dcl1::REQ
                }
                Self::Rep { req_id, why, words } => {
                    w.put(&req_id.to_le_bytes())?;
                    w.put(&why.to_le_bytes())?;
                    w.words(words)?;
                    dcl1::REP
                }
                Self::Sub { mask } => {
                    w.put(&mask.to_le_bytes())?;
                    dcl1::SUB
                }
                Self::Evt {
                    seq,
                    caps_mask,
                    words,
                } => {
                    w.put(&seq.to_le_bytes())?;
                    w.put(&caps_mask.to_le_bytes())?;
                    w.words(words)?;
                    dcl1::EVT
                }
                Self::Ping { nonce } => {
                    w.put(&nonce.to_le_bytes())?;
                    dcl1::PING
                }
                Self::Pong { nonce } => {
                    w.put(&nonce.to_le_bytes())?;
                    dcl1::PONG
                }
                Self::Bye => dcl1::BYE,
            })
        })
    }

    /// 헤더와 본문이 정확히 한 프레임을 구성해야 한다.
    pub fn decode(bytes: &[u8]) -> Result<Self, Error> {
        let (op, mut r) = Protocol::Dcl1.decode(bytes)?;
        let message = match op {
            dcl1::HELLO => Self::Hello {
                role: CallerRole::try_from(r.byte()?)?,
                abi_ver: r.u32()?,
                build_hash: r.u64()?,
            },
            dcl1::HELLO_OK => Self::HelloOk {
                epoch: r.u32()?,
                caps_mask: r.u64()?,
                words: r.words()?,
            },
            dcl1::REQ => Self::Req {
                req_id: r.u32()?,
                dcc4_op: r.byte()?,
                expected: r.i32()?,
                deadline_ms: r.u16()?,
            },
            dcl1::REP => Self::Rep {
                req_id: r.u32()?,
                why: r.i32()?,
                words: r.words()?,
            },
            dcl1::SUB => Self::Sub { mask: r.u32()? },
            dcl1::EVT => Self::Evt {
                seq: r.u32()?,
                caps_mask: r.u64()?,
                words: r.words()?,
            },
            dcl1::PING => Self::Ping { nonce: r.u32()? },
            dcl1::PONG => Self::Pong { nonce: r.u32()? },
            dcl1::BYE => Self::Bye,
            _ => return Err(Error::Opcode),
        };
        r.finish()?;
        message.validate()?;
        Ok(message)
    }
}

/// 세 배열은 언제나 여덟 워드를 전송한다. 소비자는 argc/valc개만 사용한다.
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Dcb1 {
    /// abi_ok_mask 비트 i는 `MethodId::ALL[i]`가 현재 펌웨어에 결속되었다는 뜻이다(u64, 최대 64개).
    Hello {
        abi_ok_mask: u64,
        service_caps: u64,
    },
    Call {
        call_id: u32,
        caller_role: CallerRole,
        svc: OemService,
        method: MethodId,
        is_write: bool,
        argc: u8,
        args: Args,
    },
    /// 단일 OEM 반환값은 vals[0]에 싣는다. F는 IEEE 754 원시 비트,
    /// Z는 0/1이며 V의 성공 응답은 valc=0이다. 0x0107만 V040 선택 사양인
    /// 확장 온도·EV LO/HI(-1/0/1)를 vals[1..3]에 추가할 수 있다.
    Ret {
        call_id: u32,
        status: i32,
        valc: u8,
        vals: Args,
    },
    Lsn {
        svc: OemService,
        kind: ListenerEventKind,
        valc: u8,
        vals: Args,
    },
}

impl Dcb1 {
    fn validate(&self) -> Result<(), Error> {
        let count = match self {
            Self::Hello { .. } => return Ok(()),
            Self::Call {
                svc,
                method,
                is_write,
                argc,
                ..
            } => {
                if *svc != method.service()
                    || *is_write != method.is_write()
                    || *argc != method.argc()
                {
                    return Err(Error::InvalidField);
                }
                argc
            }
            Self::Ret { valc, .. } => valc,
            Self::Lsn {
                svc, kind, valc, ..
            } => {
                if *svc != kind.service() || *valc != kind.valc() {
                    return Err(Error::InvalidField);
                }
                valc
            }
        };
        if usize::from(*count) > MAX_ARGS {
            Err(Error::InvalidField)
        } else {
            Ok(())
        }
    }

    pub fn encode(&self, out: &mut [u8]) -> Result<usize, Error> {
        self.validate()?;
        Protocol::Dcb1.encode(out, |w| {
            Ok(match self {
                Self::Hello {
                    abi_ok_mask,
                    service_caps,
                } => {
                    w.put(&abi_ok_mask.to_le_bytes())?;
                    w.put(&service_caps.to_le_bytes())?;
                    dcb1::HELLO
                }
                Self::Call {
                    call_id,
                    caller_role,
                    svc,
                    method,
                    is_write,
                    argc,
                    args,
                } => {
                    w.put(&call_id.to_le_bytes())?;
                    w.put(&[*caller_role as u8, *svc as u8])?;
                    w.put(&(*method as u16).to_le_bytes())?;
                    w.put(&[u8::from(*is_write), *argc])?;
                    w.words(args)?;
                    dcb1::CALL
                }
                Self::Ret {
                    call_id,
                    status,
                    valc,
                    vals,
                } => {
                    w.put(&call_id.to_le_bytes())?;
                    w.put(&status.to_le_bytes())?;
                    w.put(&[*valc])?;
                    w.words(vals)?;
                    dcb1::RET
                }
                Self::Lsn {
                    svc,
                    kind,
                    valc,
                    vals,
                } => {
                    w.put(&[*svc as u8])?;
                    w.put(&(*kind as u16).to_le_bytes())?;
                    w.put(&[*valc])?;
                    w.words(vals)?;
                    dcb1::LSN
                }
            })
        })
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, Error> {
        let (op, mut r) = Protocol::Dcb1.decode(bytes)?;
        let message = match op {
            dcb1::HELLO => Self::Hello {
                abi_ok_mask: r.u64()?,
                service_caps: r.u64()?,
            },
            dcb1::CALL => Self::Call {
                call_id: r.u32()?,
                caller_role: CallerRole::try_from(r.byte()?)?,
                svc: OemService::try_from(r.byte()?).map_err(|_| Error::InvalidField)?,
                method: MethodId::try_from(r.u16()?).map_err(|_| Error::InvalidField)?,
                is_write: match r.byte()? {
                    0 => false,
                    1 => true,
                    _ => return Err(Error::InvalidField),
                },
                argc: r.byte()?,
                args: r.words()?,
            },
            dcb1::RET => Self::Ret {
                call_id: r.u32()?,
                status: r.i32()?,
                valc: r.byte()?,
                vals: r.words()?,
            },
            dcb1::LSN => Self::Lsn {
                svc: OemService::try_from(r.byte()?).map_err(|_| Error::InvalidField)?,
                kind: ListenerEventKind::try_from(r.u16()?).map_err(|_| Error::InvalidField)?,
                valc: r.byte()?,
                vals: r.words()?,
            },
            _ => return Err(Error::Opcode),
        };
        r.finish()?;
        message.validate()?;
        Ok(message)
    }
}
