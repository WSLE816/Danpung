// SPDX-License-Identifier: GPL-3.0-or-later
use crate::Error;
use d_common::contract_generated::climate_wire;

pub const HEADER_BYTES: usize = climate_wire::HEADER_BYTES;
pub const MAX_PAYLOAD: usize = climate_wire::MAX_PAYLOAD_BYTES;
pub const VERSION: u8 = climate_wire::VERSION as u8;
pub const DCL1_ADDRESS: &[u8] = b"\0kr.danpung.d.climate.v2";
pub const DCB1_ADDRESS: &[u8] = b"\0kr.danpung.d.climate.bridge.v2";

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Protocol {
    Dcl1,
    Dcb1,
}

impl Protocol {
    fn magic(self) -> [u8; 4] {
        match self {
            Self::Dcl1 => *b"DCL1",
            Self::Dcb1 => *b"DCB1",
        }
    }

    /// 선두 NUL을 포함한 Linux sun_path의 사용 길이를 반환한다. bind/connect의 addrlen은
    /// sockaddr_un에서 sun_path까지의 오프셋에 이 길이를 더한 값이다.
    pub fn address(self, boot_id: Option<&str>, out: &mut [u8]) -> Result<usize, Error> {
        let capacity = out.len().min(108);
        let mut w = Writer(out.get_mut(..capacity).ok_or(Error::ShortBuffer)?);
        w.put(match self {
            Self::Dcl1 => DCL1_ADDRESS,
            Self::Dcb1 => DCB1_ADDRESS,
        })?;
        if let Some(id) = boot_id {
            if id.is_empty() || !id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') {
                return Err(Error::InvalidField);
            }
            w.put(b".")?;
            w.put(id.as_bytes())?;
        }
        Ok(capacity.saturating_sub(w.0.len()))
    }

    /// 스트림에서 헤더 8바이트를 받은 즉시 본문 상한을 확인한다.
    pub fn decode_header(self, bytes: &[u8]) -> Result<Header, Error> {
        let mut r = Reader(bytes);
        if r.take::<4>()? != self.magic() {
            return Err(Error::Magic);
        }
        if r.byte()? != VERSION {
            return Err(Error::Version);
        }
        let header = Header {
            op: r.byte()?,
            len: r.u16()?,
        };
        header.validate()?;
        Ok(header)
    }

    pub(crate) fn decode(self, bytes: &[u8]) -> Result<(u8, Reader<'_>), Error> {
        let header = self.decode_header(bytes)?;
        let payload = bytes.get(HEADER_BYTES..).ok_or(Error::ShortBuffer)?;
        if payload.len() != usize::from(header.len) {
            return Err(Error::Length);
        }
        Ok((header.op, Reader(payload)))
    }

    pub(crate) fn encode(
        self,
        out: &mut [u8],
        emit: impl FnOnce(&mut Writer<'_>) -> Result<u8, Error>,
    ) -> Result<usize, Error> {
        let (header, payload) = out
            .split_at_mut_checked(HEADER_BYTES)
            .ok_or(Error::ShortBuffer)?;
        let capacity = payload.len();
        let mut w = Writer(payload);
        let op = emit(&mut w)?;
        let len = u16::try_from(capacity.saturating_sub(w.0.len())).map_err(|_| Error::Length)?;
        Header { op, len }.encode(self, header)?;
        Ok(HEADER_BYTES.saturating_add(usize::from(len)))
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Header {
    pub op: u8,
    pub len: u16,
}

impl Header {
    fn validate(self) -> Result<(), Error> {
        if usize::from(self.len) > MAX_PAYLOAD {
            Err(Error::Length)
        } else {
            Ok(())
        }
    }

    pub fn encode(self, protocol: Protocol, out: &mut [u8]) -> Result<(), Error> {
        self.validate()?;
        let mut w = Writer(out);
        w.put(&protocol.magic())?;
        w.put(&[VERSION, self.op])?;
        w.put(&self.len.to_le_bytes())
    }
}

pub(crate) struct Writer<'a>(&'a mut [u8]);

impl Writer<'_> {
    pub(crate) fn put(&mut self, bytes: &[u8]) -> Result<(), Error> {
        let (dest, rest) = core::mem::take(&mut self.0)
            .split_at_mut_checked(bytes.len())
            .ok_or(Error::ShortBuffer)?;
        dest.copy_from_slice(bytes);
        self.0 = rest;
        Ok(())
    }

    pub(crate) fn words(&mut self, words: &[i32]) -> Result<(), Error> {
        for word in words {
            self.put(&word.to_le_bytes())?;
        }
        Ok(())
    }
}

pub(crate) struct Reader<'a>(&'a [u8]);

impl Reader<'_> {
    fn take<const N: usize>(&mut self) -> Result<[u8; N], Error> {
        let (chunk, rest) = self.0.split_first_chunk::<N>().ok_or(Error::ShortBuffer)?;
        self.0 = rest;
        Ok(*chunk)
    }
    pub(crate) fn byte(&mut self) -> Result<u8, Error> {
        Ok(u8::from_le_bytes(self.take()?))
    }
    pub(crate) fn u16(&mut self) -> Result<u16, Error> {
        Ok(u16::from_le_bytes(self.take()?))
    }
    pub(crate) fn u32(&mut self) -> Result<u32, Error> {
        Ok(u32::from_le_bytes(self.take()?))
    }
    pub(crate) fn i32(&mut self) -> Result<i32, Error> {
        Ok(i32::from_le_bytes(self.take()?))
    }
    pub(crate) fn u64(&mut self) -> Result<u64, Error> {
        Ok(u64::from_le_bytes(self.take()?))
    }
    pub(crate) fn words<const N: usize>(&mut self) -> Result<[i32; N], Error> {
        let mut words = [0; N];
        for word in &mut words {
            *word = self.i32()?;
        }
        Ok(words)
    }
    pub(crate) fn finish(self) -> Result<(), Error> {
        if self.0.is_empty() {
            Ok(())
        } else {
            Err(Error::Length)
        }
    }
}
