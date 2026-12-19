// SPDX-License-Identifier: GPL-3.0-or-later
//! PCM 표본을 보관해 부분 읽기를 지원한다. 실시간 경로에서는 메모리 할당과 기호 조회를 하지 않는다.
use super::{live, Codec, Converter, AAC_SAMPLES, MAX_FRAMES, PARAM};
use core::{ffi::c_void, ptr};

#[repr(C)]
struct Buffer {
    channels: u32,
    bytes: u32,
    data: *mut u8,
}

#[repr(C)]
pub struct List {
    count: u32,
    first: Buffer,
}

#[repr(C)]
pub struct Packet {
    start: i64,
    frames: u32,
    bytes: u32,
}

type Input =
    unsafe extern "C" fn(*mut c_void, *mut u32, *mut List, *mut *mut Packet, *mut c_void) -> i32;

extern "C" {
    fn memcpy(dst: *mut c_void, src: *const c_void, bytes: usize) -> *mut c_void;
    fn memset(dst: *mut c_void, value: i32, bytes: usize) -> *mut c_void;
}

struct Reader {
    handle: *mut c_void,
    callback: Input,
    user: *mut c_void,
}

struct Block {
    data: *mut u8,
    bytes: u32,
    count: u32,
}

impl Reader {
    /// 압축 입력 한 패킷 또는 PCM 일부를 가져온다. Err(0)은 정상 입력 종료다.
    fn read(&self, mut count: u32, compressed: bool) -> Result<Block, i32> {
        let mut list = List {
            count: 1,
            first: Buffer {
                channels: 0,
                bytes: 0,
                data: ptr::null_mut(),
            },
        };
        let mut desc: *mut Packet = ptr::null_mut();
        // SAFETY: 콜백을 호출하는 동안 변환기 내부를 빌리지 않는다.
        let rc =
            unsafe { (self.callback)(self.handle, &mut count, &mut list, &mut desc, self.user) };
        let Buffer {
            mut bytes,
            mut data,
            ..
        } = list.first;
        if rc != 0 || count == 0 || data.is_null() || bytes == 0 {
            return Err(rc);
        }
        if list.count == 0 || bytes > i32::MAX as u32 {
            return Err(PARAM);
        }
        if compressed {
            // SAFETY: 설명자가 있다면 입력 버퍼의 부분 구간인지 확인한 후에만 사용한다.
            if let Some(packet) = unsafe { desc.as_ref() }.filter(|p| p.bytes != 0) {
                let max_start = bytes.checked_sub(packet.bytes).ok_or(PARAM)?;
                if !(0..=i64::from(max_start)).contains(&packet.start) {
                    return Err(PARAM);
                }
                data = data.wrapping_add(packet.start as usize);
                bytes = packet.bytes;
            }
        }
        Ok(Block { data, bytes, count })
    }
}

impl Converter {
    fn error(&mut self, code: i32) {
        self.errors = self.errors.saturating_add(1);
        if self.errors <= 5 || self.errors & 255 == 0 {
            unsafe {
                super::__android_log_print(
                    5,
                    c"EV6AAC".as_ptr(),
                    c"codec error %d on packet %u".as_ptr(),
                    code,
                    self.packets,
                );
            }
        }
    }

    fn decode(&mut self, mut input: Block) {
        self.position = 0;
        self.packets = self.packets.wrapping_add(1);
        // SAFETY: 디코더별 최악의 PCM 크기는 Codec::capacity에서 확보한다.
        // 외부 코드가 보고한 표본 수를 그대로 복사 길이로 사용하지 않는다.
        let result = unsafe {
            match self.api {
                Codec::Decode(api) => (api.decode)(
                    self.state,
                    input.data,
                    input.bytes as i32,
                    self.pcm,
                    MAX_FRAMES as i32,
                    0,
                ),
                Codec::Aac(api) => {
                    let mut valid = input.bytes;
                    let mut rc = (api.fill)(self.state, &mut input.data, &input.bytes, &mut valid);
                    if rc == 0 {
                        rc = (api.decode)(self.state, self.pcm, AAC_SAMPLES as i32, 0);
                    }
                    if rc == 0 {
                        (api.info)(self.state)
                            .as_ref()
                            .filter(|p| p.channels == self.channels as i32)
                            .map_or(0, |p| p.frames)
                    } else {
                        // FDK 오류는 양수일 수도 있어 표본 수와 별도로 처리한다.
                        return self.silence(rc);
                    }
                }
                Codec::Encode(_) => return,
            }
        };
        if (1..=MAX_FRAMES as i32).contains(&result) {
            self.buffered = result as u32;
        } else {
            self.silence(result);
        }
    }

    fn silence(&mut self, code: i32) {
        self.error(code);
        self.buffered = self.packet_frames;
        let bytes = self.packet_frames * self.channels * 2;
        // SAFETY: 1..=MAX_FRAMES와 1..=2채널은 생성 시 검증했다.
        unsafe { memset(self.pcm.cast(), 0, bytes as usize) };
    }
}

struct Output {
    dst: *mut u8,
    capacity: u32,
    wanted: u32,
    count: u32,
    used: u32,
}

impl Output {
    fn decode(&mut self, slot: *mut Converter, reader: &Reader) -> Result<(), i32> {
        // SAFETY: Fill의 유효 핸들이며 콜백 경계에서 Rust 참조를 유지하지 않는다.
        let stride = unsafe { (*slot).channels * 2 };
        let capacity = self.capacity >> if stride == 4 { 2 } else { 1 };
        self.wanted = self.wanted.min(capacity);
        while self.count < self.wanted {
            if unsafe { (*slot).buffered == 0 } {
                let block = reader.read(1, true)?;
                unsafe { (*slot).decode(block) };
            }
            let c = unsafe { &mut *slot };
            let take = c.buffered.min(self.wanted - self.count);
            if take == 0 {
                return Err(PARAM);
            }
            let bytes = take * stride;
            // SAFETY: take는 보류된 입력과 남은 출력 공간 모두 이하다.
            unsafe {
                memcpy(
                    self.dst.add(self.used as usize).cast(),
                    c.pcm
                        .cast::<u8>()
                        .add((c.position * stride) as usize)
                        .cast(),
                    bytes as usize,
                );
            }
            self.used += bytes;
            self.count += take;
            c.position += take;
            c.buffered -= take;
        }
        Ok(())
    }

    fn encode(
        &mut self,
        slot: *mut Converter,
        reader: &Reader,
        desc: *mut Packet,
    ) -> Result<(), i32> {
        let stride = unsafe { (*slot).channels * 2 };
        let mut failures = 0;
        while self.count < self.wanted {
            let remaining = unsafe { (*slot).packet_frames - (*slot).buffered };
            if remaining != 0 {
                let block = reader.read(remaining, false)?;
                let frames = block.bytes >> if stride == 4 { 2 } else { 1 };
                let take = frames.min(block.count).min(remaining);
                if take == 0 {
                    return Err(PARAM);
                }
                let c = unsafe { &mut *slot };
                // SAFETY: 잘린 표본은 버리고 요청·입력·내부 버퍼에 모두 들어가는 양만 복사한다.
                unsafe {
                    memcpy(
                        c.pcm
                            .cast::<u8>()
                            .add((c.buffered * stride) as usize)
                            .cast(),
                        block.data.cast(),
                        (take * stride) as usize,
                    );
                }
                c.buffered += take;
                continue;
            }
            let room = self.capacity - self.used;
            if room < 64 {
                break;
            }
            let c = unsafe { &mut *slot };
            let Codec::Encode(api) = c.api else {
                return Err(PARAM);
            };
            let written = unsafe {
                (api.encode)(
                    c.state,
                    c.pcm,
                    c.packet_frames as i32,
                    self.dst.add(self.used as usize),
                    room as i32,
                )
            };
            c.buffered = 0;
            c.packets = c.packets.wrapping_add(1);
            if written <= 0 {
                c.error(written);
                failures += 1;
                // 연속 오류에도 끝없이 마이크 입력을 끌어오지 않는다.
                if failures >= 3 {
                    return Err(PARAM);
                }
                continue;
            }
            let bytes = written as u32;
            if bytes > room {
                return Err(PARAM);
            }
            failures = 0;
            if !desc.is_null() {
                // SAFETY: 호출자가 최대 wanted개의 설명자를 제공한다.
                unsafe {
                    desc.add(self.count as usize).write(Packet {
                        start: self.used.into(),
                        frames: 0,
                        bytes,
                    })
                };
            }
            self.used += bytes;
            self.count += 1;
        }
        Ok(())
    }
}

/// # Safety
/// 유효한 핸들의 호출을 직렬화한다. 버퍼와 설명자는 요청한 크기만큼 유효하고 서로
/// 겹치지 않아야 한다. 입력 콜백이 돌려준 버퍼는 다음 콜백까지 읽을 수 있어야 한다.
#[no_mangle]
pub unsafe extern "C" fn ev6_AudioConverterFillComplexBuffer(
    handle: *mut c_void,
    callback: Option<Input>,
    user: *mut c_void,
    packets: *mut u32,
    output: *mut List,
    desc: *mut Packet,
) -> i32 {
    let (Some(slot), Some(callback)) = (unsafe { live(handle) }, callback) else {
        return PARAM;
    };
    if packets.is_null() || output.is_null() {
        return PARAM;
    }
    let mut out = unsafe {
        let buffer = &(*output).first;
        if (*output).count == 0 || buffer.data.is_null() || buffer.bytes > i32::MAX as u32 {
            return PARAM;
        }
        (*slot).filling = true;
        Output {
            dst: buffer.data,
            capacity: buffer.bytes,
            wanted: *packets,
            count: 0,
            used: 0,
        }
    };
    let reader = Reader {
        handle,
        callback,
        user,
    };
    let rc = if matches!(unsafe { (*slot).api }, Codec::Encode(_)) {
        out.encode(slot, &reader, desc)
    } else {
        out.decode(slot, &reader)
    };
    unsafe {
        (*slot).filling = false;
        *packets = out.count;
        (*output).first.bytes = out.used;
    }
    rc.err().unwrap_or(0)
}
