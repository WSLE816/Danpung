// SPDX-License-Identifier: GPL-3.0-or-later
//! Regression cases for the PP and DiPO bridge event contracts.
use crate::{cp_observe, route_ticket, switch, tbt_stamp, wireless_ap};

#[test]
fn replay_does_not_renew_distance_or_reopen_expired_turn() {
    let mut history = [0; 25];
    history[22] = 120;
    history[23] = -1;
    assert_eq!(
        tbt_stamp::update(1, 2, 32 | 64, &mut history, 1_000, 120),
        Some(17)
    );
    assert_eq!(history[3], 120);
    history[22] = -1;
    let flags = 1 | 16 | 32 | 256 | 2048;
    let replay = tbt_stamp::update(3, 2, flags, &mut history, 11_000, -1);
    assert_eq!(replay.map(|v| v & 15), Some(2));
    assert_eq!(history[2], 1_000);
    let expired = tbt_stamp::update(3, 2, flags, &mut history, 11_001, -1);
    assert_eq!(expired.map(|v| v & 15), Some(0));
    assert_eq!(history[3], -1);
    assert_eq!(tbt_stamp::update(1, 2, 0, &mut [0; 24], 0, 0), None);
}

#[test]
fn a_tunnel_check_requires_a_live_followup_and_written_output() {
    let mut ticket = [0; 18];
    let mut apply = |event, flags, now| route_ticket::update(event, 1, flags, &mut ticket, now, 0);
    assert_eq!(apply(1, 0, 1), Some(9 | 256 | (50_000 << 16)));
    assert_eq!(apply(2, 1, 2), Some(8 | 256 | (50_000 << 16)));
    assert_eq!(apply(4, 1, 50_002), Some(64 | 4 | 16));
    assert_eq!(apply(4, 5, 60_002), Some(64 | 32 | 512));
}

#[test]
fn probe_then_stop_deadlines_and_stale_callbacks() {
    let mut ticket = [0; 18];
    let mut apply =
        |event, arg, flags, now| route_ticket::update(event, arg, flags, &mut ticket, now, 0);
    assert_eq!(apply(1, 2, 0, 1), Some(9 | 256 | (50_000 << 16)));
    assert_eq!(apply(2, 1, 1, 2), Some(8 | 256 | (50_000 << 16)));
    assert_eq!(apply(4, 0, 1, 50_001), Some(256 | (1 << 16)));
    assert_eq!(apply(4, 0, 1, 50_002), Some(64 | 4 | 16));
    assert_eq!(apply(5, 0, 5, 0), Some(1));
    assert_eq!(apply(6, 0, 5, 50_002), Some(256 | (10_000 << 16)));
    // Explicit END cannot be postponed by a speed update or stale packet.
    assert_eq!(apply(1, 0, 7, 50_003), Some(1 | 2 | 4 | 256));
    assert_eq!(apply(7, 0, 7, 0), Some(0));
    assert_eq!(apply(1, 1, 7, 50_004), Some(0));
    assert_eq!(apply(1, 2, 1, 50_005), Some(9 | 256 | (50_000 << 16)));
    assert_eq!(apply(5, 0, 5, 0), Some(0));
    assert_eq!(apply(3, 0, 3, 50_006), Some(2 | 256 | (250 << 16)));
    assert_eq!(apply(4, 0, 1, 50_256), Some(64 | 4 | 16 | 1024));
    assert_eq!(apply(6, 0, 5, 50_256), Some(256 | (4750 << 16)));
    assert_eq!(apply(4, 0, 5, 55_006), Some(64 | 32));
    assert_eq!(apply(4, 0, 5, 56_006), Some(64 | 32));
    assert_eq!(apply(4, 0, 5, 57_006), Some(0));
}

#[test]
fn attachment_history_and_cooldown_are_per_holder() {
    let mut state = [0, -1, -1, 0, -1, -1, 0, 0];
    assert_eq!(switch::table(1, 1, 3, &mut state, -1, 0), Some(5));
    assert_eq!(state[0], 1);
    assert_eq!(switch::table(1, 1, 3, &mut state, 3, 1), Some(12));
    assert_eq!(state[0], 1);
    assert_eq!(switch::table(3, 1, 1, &mut state, 100, 0), Some(1));
    assert_eq!(switch::table(2, 1, 1, &mut state, 8099, 0), Some(0));
    assert_eq!(switch::table(2, 2, 1, &mut state, 8099, 0), Some(1));
    assert_eq!(switch::table(2, 1, 1, &mut state, 8100, 0), Some(1));
    assert_eq!(switch::table(4, 1, 2, &mut state, 100, -1), Some(0));
    assert_eq!(switch::table(4, 1, 1, &mut state, 100, -1), Some(1));
    let mut trace = [-1; 14];
    assert_eq!(switch::attach(3, 6, 0, &mut trace, 20, 33), Some(1));
    assert_eq!(switch::attach(3, 6, 0, &mut trace, 20, 55), Some(0));
    assert_eq!(trace[6], 13);
    assert_eq!(switch::attach(4, 1, 3, &mut trace, 20, 130_021), Some(7));
}

#[test]
fn retry_expires_once_and_never_crosses_cancellation_or_power() {
    assert_eq!(wireless_ap::decide(37, 0, 0, 1, 1, 5, 5), 0x164);
    assert_eq!(wireless_ap::decide(37, 2, 1, 1, 1, 5, 2005), 0x101);
    assert_eq!(wireless_ap::decide(37, 2, 1, 1, 1, 5, 2006), 0x202);
    assert_eq!(wireless_ap::decide(37, 2, 1, 1, 0, 5, 2006), 0);
    assert_eq!(wireless_ap::decide(37, 3, 2, 1, 1, 5, 2007), 0);
    assert_eq!(wireless_ap::decide(38, 0, 1, 0, 0, 15, 0), 1);
    assert_eq!(wireless_ap::decide(38, 0, 1, 0, 0, 13, 0), 6);
}

#[test]
fn diagnostics_distinguish_fresh_item_two_from_cached_route() {
    let mut s = [0; 24];
    s[12..17].fill(-1);
    s[18] = (1 << 17) | 2;
    s[19] = (2 << 17) | 1;
    assert_eq!(cp_observe::update(56, 7, 2, 1, &mut s, 100), Some(3));
    s[10..12].fill(0);
    s[12..17].fill(-1);
    s[17] = 0;
    s[18] = (2 << 17) | 1;
    assert_eq!(cp_observe::update(56, 7, 1, 1, &mut s, 101), Some(0));
    assert_eq!(cp_observe::update(56, 7, 1, 1, &mut s, 60_100), Some(1));
    assert_eq!(cp_observe::update(56, 7, 1, 1, &mut [0; 17], 1), None);
    let mut ids = [0; 50];
    assert_eq!(cp_observe::update(58, 1, 42, 7, &mut ids, 0), Some(1));
    assert_eq!(cp_observe::update(58, 1, 42, 7, &mut ids, 0), Some(0));
    assert_eq!(cp_observe::update(58, 1, 42, 8, &mut ids, 0), Some(1));
}
