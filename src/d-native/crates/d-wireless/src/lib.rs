// SPDX-License-Identifier: GPL-3.0-or-later
#![no_std]
#![cfg_attr(
    not(test),
    deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks)
)]
#![allow(non_snake_case)]

#[cfg(not(target_os = "android"))]
extern crate std;

use climate_binder::exchange;
use core::ffi::c_void;
use core::mem::MaybeUninit;
use d_kitkat_rt::jni::{IntArray, JavaVm, JniEnv};

mod aa_project;
mod ap_lease;
mod ap_reply;
mod bootstrap;
mod climate_binder;
mod hub;
mod receipt;
mod handover;
mod layout;
mod map_actions;
mod map_relay;
mod wire;
mod provider;
mod start_session;
mod appearance;
use wire::{encode_fields, packet};
#[cfg(test)]
mod migration_tests;
mod media;
mod switch;
mod spp;
mod tbt_display;
mod tbt_distance;
mod tbt_receipt;
mod tbt_late;
mod tbt_clear;
mod tbt_stamp;
mod route_ticket;
mod cp_observe;
mod cp_screen;
mod cp_session;
mod cp_peer;
mod cp_bootstrap;
mod cp_stop;
mod pattern;
mod pp_register;
mod pending;
mod pp_state;
mod cp_call;
mod cp_key;
mod cp_starts;
mod cp_guard;
mod owner_steps;
mod owner_link;
mod owner_log;
mod tbt_packet;
mod tbt_binder;
mod tbt_fields;
mod theme;
mod theme_session;
mod tbt_progress;
mod tbt_projection;
mod tbt_session;
mod tbt_turn;
mod wireless_aa;
mod wireless_ap;
mod iap_handoff;
mod wireless_cp;

// No heap, blocking, Java callbacks, or shared mutable state in the policy engine.
extern "system" fn decide(
    _: JniEnv,
    _: *mut c_void,
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    d: i32,
    x: i64,
    y: i64,
) -> i32 {
    match op {
        0 => 0x445704,
        920 => tbt_clear::journal::query(a,b,c,d,x,y),
        917 if (c,d,x,y)==(0,0,0,0) => switch::proof::probes(a,b),
        916 if (b,c,d,x,y)==(0,0,0,0,0) => pp_state::rail(a),
        702 => pattern::timer(a),
        700 if x == 0 && y == 0 => pattern::gate(a, b, c, d),
        701 if a == 0 && b == 0 && c == 0 && d == 0 => pattern::delay(x, y),
        710 if c==0 && d==0 && x==0 && y==0 => tbt_binder::capability(a,b),
        60 => hub::publish(a, b, c, x),
        61 if c == 0 && b == 0 => hub::permits(a, None),
        61 if c == 1 => hub::permits(a, Some(b)),
        62 => hub::epoch(),
        63 => hub::power_cycle(),
        64 if b == 0 && c == 0 && d == 0 && x == 0 && y == 0 => {
            i32::from(hub::interrupted(a, hub::power_cycle()))
        }
        717 if d==0 => route_ticket::admission(a,b,c,x,y),
        800..=808 if x == 0 && y == 0 => tbt_projection::decide(op,a,b,c,d),
        793 => tbt_stamp::prepare(a,b,c,d,x,y),
        794 => tbt_stamp::hold(a,b,c,d,x,y),
        711..=716 | 768..=773 | 790..=792 => tbt_receipt::decide(op,a,b,c,d,x,y),
        70..=74 | 894 | 924 => tbt_turn::decide(op, a, b, c, d, x, y),
        75..=79 | 90..=93 => tbt_progress::decide(op, a, b, c, d, x, y),
        602 if d == 0 => tbt_clear::policy(op,a,b,c,x,y),
        580..=588 => tbt_late::decide(op, a, b, c, d, x, y),
        80..=89 => tbt_distance::decide(op, a, b, c, d, x, y),
        94 if d == 0 && y == 0 => tbt_display::facts(a, b, c, x),
        690..=699 | 795..=796 => switch::request::decide(op,a,b,c,d,x,y),
        683..=688 | 751..=757 => owner_link::decide(op,a,b,c,d,x,y),
        682 => tbt_session::capacity(a,b),
        680 if (20..=22).contains(&a) => cp_observe::request(a,b,c),
        680 => cp_observe::getter(a,b),
        681 => i32::from(d_kitkat_rt::log_level::enabled(a,b,c,d,x == 1)),
        594 if d==0 && y==0 => spp::arm(a,b,c,x),
        589 if y == 0 => tbt_packet::live(a, b, c, d, x),
        593 if y==0 => tbt_fields::paired(a,b,c,d,x),
        97 => i32::from(media::enabled(a, b == 1)),
        98..=100 if d==0 && x==0 && y==0 => media::event(op,a,b,c),
        1..=9 | 40..=59 | 102..=109 => switch::decide(op, a, b, c, d, x, y),
        10..=19 => wireless_aa::decide(op, a, b, c, d, x, y),
        20..=29 => wireless_cp::decide(op, a, b, c, d, x, y),
        883..=886 if d==0 && x==0 && y==0 => layout::session::diagnostics(op,a,b,c),
        743..=747 | 758..=762 | 875..=881 => theme_session::worker(op,a,b,c,d,x,y),
        735..=741 => cp_key::decide(op,a,b,c,d,x,y),
        891..=892 if d == 0 && x == 0 && y == 0 => cp_guard::publication(op, a, b, c),
        730..=733 | 748..=749 | 765 => cp_guard::step(op,a,b,c,x,y),
        720..=727 | 867..=869 => ap_reply::plan(op,a,b,c,x,y),
        866 if x==0 && y==0 => iap_handoff::action(a,b,c,d),
        766 if x==0 && y==0 => wireless_ap::send(a,b,c,d),
        // DiPO asks whether AA is active. This is not the GPM link
        // permission check, which also needs service and peer observations.
        767 if b==0 && c==0 && d==0 => i32::from(a>=6),
        871 | 864 if c==0 && d==0 => ap_reply::plan(op,a,b,c,x,y),
        30..=39 | 101 | 857..=861 | 863 | 898..=899 => wireless_ap::decide(op, a, b, c, d, x, y),
        110..=119 | 530..=539 | 763..=764 | 810..=814 => cp_screen::decide(op,a,b,c,d,x,y),
        130..=136 => owner_steps::decide(op,a,b,c,d,x,y),
        914 if c == 0 && d == 0 => cp_bootstrap::start(a,b,x,y),
        911 if c == 0 && d == 0 && x == 0 && y == 0 => cp_session::start(a,b),
        572..=578 => wireless_aa::task(op,a,b,c,d,x,y),
        560..=571 => cp_session::access(op, a, b, c, d, x, y),
        820..=829 => cp_session::signals::decide(op,a,b,c,d,x,y),
        120 | 123..=125 | 778..=780 => cp_session::decide(op,a,b,c,d,x,y),
        126 if y == 0 => cp_call::plan(a,b,c,d,x),
        650..=658 | 895 => cp_bootstrap::decide(op,a,b,c,d,x,y),
        662..=665 => owner_log::scalar(op, a, b, x),
        640..=645 | 845..=856 | 896 => pending::decide(op,a,b,c,d,x,y),
        646..=649 | 835..=844 => pp_state::decide(op,a,b,c,d,x,y),
        630..=637 | 830..=834 => pp_register::decide(op,a,b,c,d,x,y),
        470..=499 => cp_peer::decide(op,a,b,c,d,x,y),
        510..=529 | 797 => handover::decide(op,a,b,c,d,x,y),
        550..=559 => ap_lease::decide(op,a,b,c,d,x,y),
        400..=429 => provider::decide(op, a, b, c, d, x, y),
        450..=461 | 464 | 786..=789 => appearance::decide(op,a,b,c,d,x),
        610..=613 if d==0 && x==0 && y==0 => layout::theme_gate::policy(op,a,b,c),
        903..=906 if x == 0 && y == 0 => wireless_ap::report(op,a,b,c,d),
        908 if c == 0 && d == 0 && y == 0 => start_session::offer(a,b,x),
        910 if d == 0 => cp_session::subscribe(a,b,c,x,y),
        909 if d == 0 => owner_steps::fresh(a,b,c,x,y),
        900 if d == 0 && x == 0 && y == 0 => start_session::radio(a,b,c),
        449 => start_session::identity_offset(a,b,c,d,x,y),
        440 => start_session::credentials(a,b),
        441..=448 => start_session::attach(op,a,b,c,d,x),
        300..=349 => map_actions::decide(op, a, b, c, d, x, y),
        _ => -1,
    }
}

// Keep the phone, handoff, layout and link state machines out of the
// KitKat JNI dispatcher to bound register spills in this Thumb-2 path.
// Numeric reports return only the committed prefix of the JVM scratch
// array. The observation's sequence word and the line are one transaction.
fn write_record(
    view: &IntArray<'_>,
    op: i32,
    topic: i32,
    n: i32,
    data: &mut [i32],
    sequence: i64,
) -> Option<i64> {
    if usize::try_from(n).ok()? > data.len() { return None; }
    let (prefix, length) = match (op, n) {
        (55, 0..=14 | 248) => (1, cp_observe::update(55, topic, n, 0, data, sequence)?),
        (60, 0..=20) => (n, owner_log::render(topic, n, data)?),
        _ => return None,
    };
    let end = usize::try_from(i64::from(prefix).checked_add(length)?).ok()?;
    view.write(0, data.get(..end)?).ok()?;
    Some(length)
}

// Array inputs are a single OEM getter or an invocation-local state vector.
// Keep the VM's array unpinned and do not retain any Android references.
unsafe extern "system" fn evaluate(
    env: JniEnv,
    _: *mut c_void,
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    words: *mut c_void,
    x: i64,
    y: i64,
) -> i64 {
    let mut buffer = [MaybeUninit::uninit(); 256];
    let array = if words.is_null() {
        None
    } else {
        // SAFETY: the registered argument is a live int[] for this call.
        let Ok(array) = (unsafe { IntArray::open(&env, words) }) else {
            return -1;
        };
        Some(array)
    };
    let data = match &array {
        Some(view) => match view.read_all(&mut buffer) {
            Ok(data) => data,
            Err(_) => return -1,
        },
        None => &mut [][..],
    };
    match op {
        55 | 60 => array.as_ref()
            .and_then(|view| write_record(view, op, a, b, data, x))
            .unwrap_or(-1),
        893 if data.is_empty() && c == 0 && y == 0 => tbt_session::ticket(a,b,x),
        1..=5 => tbt_display::evaluate(op, a, b, data, x),
        10..=12 | 16 => tbt_packet::step(op, a, b, c, data, x, y),
        13 => tbt_packet::finish(a, b, x),
        718 => i64::from(d_common::passive_projection_display(data).unwrap_or(0)),
        711 => tbt_receipt::admit(a,b,c,data,x),
        712 => tbt_receipt::accept(a,b,c,data),
        590 => tbt_fields::selector(a,b,c,data,x,y),
        40..=44 | 870 => theme::read(op, a, b, data, x),
        31 => i64::from(ap_lease::endpoint(data, a, b, c, x, y)),
        32 => i64::from(ap_lease::lifetime(x, y)),
        47 => layout::switched(a, b, data, x, y).unwrap_or(-1),
        48 => layout::health(a, b, c, data).unwrap_or(-1),
        775 => layout::session::matches(a,b,data),
        882 if c==0 && x==0 && y==0 => layout::session::archive(a,b,data),
        742 => layout::retry(a,b,c,data,x,y),
        49 => layout::setup(a, b, c, data).unwrap_or(-1),
        51 => tbt_stamp::incompatible(a, b, c, x),
        352 => aa_project::update(op, a, b, c, data, x, y).unwrap_or(-1),
        357 => tbt_stamp::previous(a,b,c,data).unwrap_or(-1),
        917 => switch::proof::callback(a,b,c,data,x,y).unwrap_or(-1),
        356 => switch::request::inspect(a, b, c, data, x, y).unwrap_or(-1),
        // Keep exactly one dispatch table for write-back calls. A bad
        // shape or unknown operation never falls through to a media event.
        _ => {
            let Some(view) = array else { return -1 };
            let result = match op {
                928 if c == 0 => ap_lease::observe(data,x,(i64::from(b) << 32) | i64::from(a as u32),y),
                923 => switch::request::timer(a,b,c,data,x,y),
                922 if x==0 && y==0 => cp_peer::retired(a,b,c,data),
                921 => pattern::reply(a,b,c,data,x,y),
                920 => media::report(a,b,c,data,x,y),
                919 => tbt_clear::journal::event(a,b,c,data,x,y),
                918 if (c,x,y)==(0,0,0) => handover::defer(a,b,data),
                915 if c == 0 && y == 0 => owner_steps::profile(a,b,data,x),
                913 if b == 0 && c == 0 && y == 0 => owner_log::quiet(a,x,data),
                912 => route_ticket::envelope(a,b,c,data,x,y),
                781..=785 => cp_session::hud(op,a,b,c,data,x,y),
                906 if c == 0 && x == 0 && y == 0 => start_session::source(a,b,data),
                907 if b == 0 && c == 0 => ap_lease::header(a,data,x,y),
                902 => wireless_ap::poll(a, (i64::from(c) << 32) | i64::from(b as u32), data, x, y),
                901 if y == 0 => cp_guard::standard(a,b,c,data,x,hub::power_cycle()),
                890 if y == 0 => cp_guard::lifecycle(a, b, c, data, x),
                865 => iap_handoff::marker(a,data),
                862 => wireless_ap::builtin(a,b,c,data,x,y),
                816 if y==0 => cp_session::watch(a,b,c,data,x),
                815 => cp_session::termination::step(a,b,c,data,x,y),
                774 => layout::session::step(a,b,c,data,x,y),
                776 => layout::report(op,a,b,c,data),
                777 => layout::session::observe(a,b,c,data,x,y),
                359 => cp_observe::batch(a,b,c,data,x,y),
                358 => tbt_stamp::changed(a,b,c,data,x,y),
                355 => switch::tap::probe(a,b,c,data,x,y),
                400..=409 => provider::update(op, a, b, c, data, x, y),
                540..=543 => receipt::update(op,a,b,c,data,x,y),
                500 => cp_starts::tick(a,b,c,data,x),
                501 => cp_starts::attach(a,b,c,data,x,y),
                502 => layout::report(op,a,b,c,data),
                646 => pp_state::update(a,b,c,data,x,y),
                462 => appearance::video(a, data),
                463 if y==0 => appearance::receipt(a,b,c,data,x),
                661 => cp_stop::sample(a,b,c,data,x,y),
                660 => cp_stop::step(a,b,c,data,x,y),
                595 => spp::reserve(a,b,c,data,x,y),
                591 if a==0 && b==0 && c==0 && x==0 && y==0 => tbt_fields::readers(data),
                592 => tbt_fields::consume(a,b,c,data,x,y),
                14 | 15 => tbt_progress::update(op, a, b, c, data, x, y),
                28 | 29 => media::journal(op, a, b, c, data),
                30 => ap_lease::discovery(data, x),
                45 => layout::record(data, a, b, c, x, y == 1),
                46 => layout::gate(data, a),
                50 => tbt_stamp::update(a, b, c, data, x, y),
                52 => route_ticket::update(a, b, c, data, x, y),
                53 => switch::table(a, b, c, data, x, y),
                54 => switch::attach(a, b, c, data, x, y),
                56..=59 => cp_observe::update(op, a, b, c, data, x),
                68..=69 => switch::request::update(op,a,b,c,data,x,y),
                67 => wireless_cp::playback(a,b,c,data,x,y),
                66 => owner_link::advance(a,b,c,data,x,y),
                750 => cp_guard::record(a, data),
                734 => cp_key::edge(a,b,c,data,x,y),
                719 => map_relay::record(a,b,c,data,x,y),
                65 => tbt_session::update(a,b,c,data,x,y),
                61..=64 => owner_steps::update(op,a,b,c,data,x,y),
                75..=79 => layout::report(op, a, b, c, data),
                81 if y==0 => theme_session::update(a,b,c,data,x),
                82..=84 if y==0 => layout::theme_gate::record(op,a,b,c,data,x),
                80 => bootstrap::update(a, b, c, data, x, y),
                350 | 351 | 353 | 354 | 579 | 872..=874 | 925..=927 => aa_project::update(op, a, b, c, data, x, y),
                300..=349 => map_actions::evaluate(op, a, b, c, data, x, y),
                20..=27 => media::ingress(op, a, b, c, data, x, y),
                _ => return -1,
            };
            let Some(answer) = result else { return -1 };
            if view.write(0, data).is_ok() {
                answer
            } else {
                -1
            }
        }
    }
}

// BtSettings is a separate process. It has no wireless service state or
// packet access. Its one numeric entry shares the installed DWireless DSO.
unsafe extern "system" fn delete_decision(
    _: JniEnv, _: *mut c_void, op:i32, a:i32, b:i32, c:i32, d:i32, x:i64, y:i64,
)->i32 {
    d_common::pp_delete::decide(op,a,b,c,d,x,y)
}

d_kitkat_rt::jni_registry! {
    "kr/danpung/usbexisting/WirelessPolicy", methods, METHOD_COUNT => [
        (decide, "nativeDecide", "(IIIIIJJ)I"),
        (evaluate, "nativeEvaluate", "(IIII[IJJ)J"),
        (encode_fields, "nativeFields", "(IIII[C)[B"),
        (packet, "nativePacket", "(IIII[B)[B"),
    ],
    "com/android/settings2/bluetooth/DanpungProjectionDelete", delete_methods, DELETE_COUNT => [
        (delete_decision, "nativeDelete", "(IIIIIJJ)I"),
    ],
    "kr/danpung/dclimate/DClimateProtocol", climate_methods, CLIMATE_COUNT => [
        (exchange, "nativeExchange", "(II[I[BJJ)J"),
    ],
}

/// # Safety
/// Called by the VM with a valid JavaVM on the library loading thread.
#[no_mangle]
pub unsafe extern "system" fn JNI_OnLoad(vm: JavaVm, _: *mut c_void) -> i32 {
    // SAFETY: the loader calls this entry on its own thread. The generated
    // registry uses this library's static names and exact signatures.
    unsafe { d_kitkat_rt::jni::on_load(vm, register_bridges) }
}
