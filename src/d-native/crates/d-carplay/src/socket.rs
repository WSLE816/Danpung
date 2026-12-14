// SPDX-License-Identifier: GPL-3.0-or-later
//! 각 Java 워커만 자신의 연결을 소유한다. 마감은 프레임의 첫 바이트부터 끝까지 공유한다.
use d_climate_wire::{Protocol, HEADER_BYTES};
pub(super) use d_projection_ipc::local::close_fd;
use d_projection_ipc::local::{connect_climate, fill, write_all, Deadline, Fd};

const IO_ERROR: i32 = -1;

pub(super) fn open(proto: Protocol) -> i32 {
    Deadline::after(350)
        .and_then(|limit| connect_climate(proto, limit))
        .map_or(IO_ERROR, Fd::into_raw)
}

pub(super) fn send_frame(fd: i32, frame: &[u8], ms: i32) -> i32 {
    Deadline::after(ms)
        .and_then(|limit| write_all(fd, frame, limit))
        .map_or(IO_ERROR, |_| frame.len() as i32)
}

pub(super) fn recv_frame(proto: Protocol, fd: i32, dst: &mut [u8], ms: i32) -> i32 {
    if fd < 0 {
        return IO_ERROR;
    }
    let Some(limit) = Deadline::after(ms) else {
        return IO_ERROR;
    };
    let Some((head, rest)) = dst.split_at_mut_checked(HEADER_BYTES) else {
        return IO_ERROR;
    };
    match fill(fd, head, limit) {
        Ok(false) => return 0,
        Err(_) => return IO_ERROR,
        Ok(true) => (),
    }
    let Ok(header) = proto.decode_header(head) else {
        return IO_ERROR;
    };
    let Some(body) = rest.get_mut(..usize::from(header.len)) else {
        return IO_ERROR;
    };
    if fill(fd, body, limit) != Ok(true) {
        return IO_ERROR;
    }
    HEADER_BYTES.saturating_add(body.len()) as i32
}
