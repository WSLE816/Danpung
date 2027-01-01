//! Extra GAL endpoints share no Java objects. The router, channel number
//! and all incoming buffers are borrowed only for the current call.
#![cfg_attr(not(any(target_os = "android", test)), allow(dead_code))]
#[cfg(target_os = "android")]
pub(crate) mod arm;
mod energy;
mod paths;
pub(crate) mod radio;
#[cfg(test)]
mod tests;

use core::cell::UnsafeCell;
use core::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use energy::Sample;
use paths::{Forecast, Route};

// A session can end while the OEM queue runs. The completion has no
// pointers and can only credit the pending sample on the same link.
struct Attempt {
    sample: Sample,
    now: i64,
    fields: u8,
    initial: bool,
    replaced: bool,
}
const REFUSED: u32 = 1;
const RETRY: u32 = 2;
const QUEUED: u32 = 3;
static SENDING: AtomicBool = AtomicBool::new(false);
static COMPLETED: AtomicU32 = AtomicU32::new(0);
// A router may re-enter discovery between its ACK and the actual batch.
// This is independent of both the receiver epoch and the consent serial.
static DISCOVERY: AtomicU32 = AtomicU32::new(0);

struct Link {
    radio: radio::Activity,
    consent: u32,
    published: u8,
    pending: Option<Attempt>,
    retry: i64,
    refused: i32,
    missed: i32,
    epoch: u32,
    discovery: u32,
    high: bool,
    sample: Sample,
    read: i64,
    // The clock alone cannot distinguish two receiver instances started
    // in the same millisecond. Consume each read only once.
    reader: Option<u32>,
    sent: i64,
    last: Sample,
    offered: u8,
    wanted: u8,
    // A single opt-in snapshot is independent of the phone's subscriptions.
    seed: u8,
    chances: u8,
    legacy: u8,
    seen: u8,
    sent_n: i32,
    forecast: Forecast,
    forecasts: i32,
    invalid: i32,
    route: Route,
    routes: i32,
    bad_route: i32,
    log: i64,
    dirty: bool,
}
impl Link {
    const fn new(epoch: u32, high: bool) -> Self {
        Self {
            epoch,
            discovery: 0,
            high,
            radio: radio::Activity::empty(),
            consent: 0,
            published: 0,
            pending: None,
            retry: -1,
            refused: 0,
            missed: 0,
            sample: Sample::NONE,
            read: -1,
            reader: None,
            sent: -1,
            last: Sample::NONE,
            offered: 0,
            wanted: 0,
            seed: 0,
            chances: 0,
            legacy: 0,
            seen: 0,
            sent_n: 0,
            forecast: Forecast::EMPTY,
            forecasts: 0,
            invalid: 0,
            route: Route {
                legs: 0,
                steps: 0,
                destinations: 0,
            },
            routes: 0,
            bad_route: 0,
            log: -1,
            dirty: false,
        }
    }

    fn authorize(&mut self, revision: u32) -> bool {
        if self.consent != revision {
            self.dirty |= self.consent != 0;
            self.clear_ev();
            self.consent = revision;
        }
        revision != 0
    }

    fn clear_ev(&mut self) {
        self.pending = None;
        self.published = 0;
        self.retry = -1;
        self.missed = 0;
        self.refused = 0;
        self.sample = Sample::NONE;
        self.last = Sample::NONE;
        self.read = -1;
        self.reader = None;
        self.sent = -1;
        self.offered = 0;
        self.wanted = 0;
        self.sent_n = 0;
        self.seed = 0;
        self.chances = 0;
        self.legacy = 0;
        self.seen = 0;
        self.forecast = Forecast::EMPTY;
        self.forecasts = 0;
        self.invalid = 0;
    }

    fn schedule(&mut self, now: i64, enabled: bool) -> i32 {
        let mut plan = 0;
        if !enabled {
            self.clear_ev();
        } else if self.read < 0 || now.saturating_sub(self.read) >= 2000 {
            self.read = now;
            self.reader = Some(self.epoch);
            plan = 1;
        }
        if self.dirty && (self.log < 0 || now.saturating_sub(self.log) >= 2000) {
            plan |= 2;
        }
        plan
    }

    fn withdraw_offer(&mut self) {
        // Keep the outcome of a batch already inside queueOutgoing, but
        // never restore a subscription from the previous advertisement.
        if let Some(a) = &mut self.pending {
            a.replaced = true;
        }
        self.wanted = 0;
        self.published = 0;
        self.legacy = 0;
        self.dirty |= self.offered != 0;
        self.offered = 0;
    }

    // Discovery always withdraws the previous offer first. Repeating it
    // in the same session never grants another initial snapshot.
    fn offer(&mut self, buf: &mut [u8], len: usize, now: i64) -> usize {
        self.dirty = true;
        if self.high {
            let mask = self.sample.mask(now);
            if let Some(result) = energy::advertise(buf, len, mask) {
                self.offered = mask;
                return result;
            }
        }
        len
    }

    // A second distinct, well-formed OEM request is useful on phones
    // that do not cause the original services to publish a batch at startup.
    // Neither request is consumed or acknowledged here.
    fn legacy_ready(&mut self, kind: u8) -> bool {
        if self.offered == 0 || self.wanted != 0 || self.seed != 0 {
            return false;
        }
        self.seen |= 1;
        if self.legacy == 0 {
            self.legacy = kind;
            self.dirty = true;
        }
        self.legacy != kind
    }

    // Answer only our sensors. A real OEM batch gives a safe send point
    // for changed readings. Never hold a lock over an OEM call.
    fn send<'a>(&mut self, now: i64, req: Option<u8>, buf: &'a mut [u8]) -> Option<&'a [u8]> {
        let valid = self.offered & self.sample.mask(now);
        let flags = match req {
            Some(kind) if matches!(kind, energy::FUEL | energy::VEM) && valid & kind != 0 => kind,
            Some(_) => return None,
            None if self.wanted == 0 => {
                // Only on the live sensor channel, with an advertised and
                // current reading and explicit developer consent. Retry at most
                // one locally rejected enqueue. No ACK and no heartbeat.
                if !self.high
                    || self.consent == 0
                    || self.seed != 0
                    || self.sent_n != 0
                    || self.refused != 0
                    || self.chances >= 2
                    || valid == 0
                    || (self.retry >= 0 && now.saturating_sub(self.retry) < 2000)
                {
                    return None;
                }
                valid
            }
            None => {
                let fields = self.wanted & valid;
                if fields == 0 || (self.retry >= 0 && now.saturating_sub(self.retry) < 2000) {
                    return None;
                }
                let elapsed = now.saturating_sub(self.sent);
                if self.retry < 0
                    && self.sent >= 0
                    && (elapsed < 2000
                        || (elapsed < 30000
                            && self.sample.unchanged(self.last)
                            && fields & !self.published == 0))
                {
                    return None;
                }
                fields
            }
        };
        let bytes = self.sample.batch(now, flags, buf)?;
        let initial = req.is_none() && self.wanted == 0;
        if initial {
            self.chances = self.chances.saturating_add(1);
        }
        self.pending = Some(Attempt {
            sample: self.sample,
            now,
            fields: flags,
            initial,
            replaced: false,
        });
        Some(bytes)
    }

    fn complete(&mut self, result: u32) {
        let Some(a) = self.pending.take() else { return };
        self.dirty = true;
        if result == REFUSED {
            self.refused = self.refused.saturating_add(1);
            return;
        }
        // An admitted ACK establishes a subscription even if the first
        // batch fails. Back off for two seconds, not the 30 s heartbeat.
        if !a.replaced && !a.initial {
            self.wanted |= a.fields;
        }
        if result != QUEUED {
            self.missed = self.missed.saturating_add(1);
            self.retry = a.now;
            self.published &= !a.fields;
            return;
        }
        if !a.sample.unchanged(self.last) {
            self.published = 0;
        }
        if a.initial {
            self.seed = a.fields;
        }
        if !a.replaced {
            self.published |= a.fields;
        }
        self.last = a.sample;
        self.sent = a.now;
        self.retry = -1;
        self.sent_n = self.sent_n.saturating_add(1);
    }

    fn journal(&mut self, out: &mut [i32], extra: &mut [i32], now: i64) -> Option<i32> {
        if !self.dirty {
            return Some(0);
        }
        let f = self.forecast;
        let [soc, range, cap, wh, arrival] = self.sample.summary(now, f.next[1]);
        let row = [
            self.epoch as i32 & 0x7fffffff,
            self.offered as i32,
            self.wanted as i32,
            self.sent_n,
            soc,
            range,
            cap,
            wh,
            self.forecasts,
            self.invalid,
            f.quality,
            f.next[0],
            f.next[1],
            f.next[2],
            arrival,
            f.empty[0],
            f.empty[2],
            f.charge[0],
            f.charge[1],
            f.charge[2],
            f.stops,
            f.chargers,
            self.routes,
            self.bad_route,
            self.route.legs,
            self.route.steps,
            self.route.destinations,
        ];
        *out.first_chunk_mut::<27>()? = row;
        *out.get_mut(27..)?.first_chunk_mut::<8>()? = [
            self.refused,
            self.missed,
            self.radio.advertised,
            self.radio.open,
            self.radio.requests,
            self.radio.calls,
            self.radio.confirmed,
            self.radio.rejected,
        ];
        if let Some(extra) = extra.first_chunk_mut::<3>() {
            *extra = [
                i32::from(self.seed),
                i32::from(self.seen),
                self.last.sent_level(),
            ];
        }
        self.log = now;
        self.dirty = false;
        Some(1)
    }
}

// The reader never waits on the media, Java or sensor thread. Starting a
// different session invalidates even a previously sampled but unsent batch.
struct Slot(UnsafeCell<Link>);
// SAFETY: the only access to the contents is the exclusive BUSY claim below.
unsafe impl Sync for Slot {}
static LINK: Slot = Slot(UnsafeCell::new(Link::new(0, false)));
static BUSY: AtomicBool = AtomicBool::new(false);
static EPOCH: AtomicU32 = AtomicU32::new(0);
static HIGH: AtomicBool = AtomicBool::new(false);

fn with<T>(f: impl FnOnce(&mut Link) -> T) -> Option<T> {
    if BUSY
        .compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed)
        .is_err()
    {
        return None;
    }
    let token = EPOCH.load(Ordering::Acquire);
    // SAFETY: no other reader can hold a reference until BUSY is released.
    let l = unsafe { &mut *LINK.0.get() };
    if l.epoch != token {
        let mut next = Link::new(token, HIGH.load(Ordering::Acquire));
        // HSCAN may have returned during the gap from receiver creation
        // to VERSION_REQUEST. Keep only that link's unadvertised sample.
        if !l.high && next.high && l.epoch.wrapping_add(1) == token {
            next.consent = l.consent;
            next.sample = l.sample;
            next.read = l.read;
            next.reader = l.reader;
        }
        *l = next;
    }
    // Invalidate an old offer even if discovery could not acquire BUSY
    // and had to send only the OEM descriptor.
    let discovery = DISCOVERY.load(Ordering::Acquire);
    if l.discovery != discovery {
        l.withdraw_offer();
        l.discovery = discovery;
    }
    // The serial sender publishes a result only after the router returns.
    // Drain it on the next state access, even if the Java reader held BUSY
    // during the callback. Reset or loss of consent drops the pending record.
    let outcome = COMPLETED.swap(0, Ordering::Acquire);
    if outcome != 0 {
        l.complete(outcome);
    }
    let result = f(l);
    BUSY.store(false, Ordering::Release);
    (token == EPOCH.load(Ordering::Acquire)).then_some(result)
}

#[inline(never)]
fn discover(revision: u32, buf: &mut [u8], len: usize, now: i64) -> usize {
    let id = DISCOVERY.fetch_add(1, Ordering::AcqRel).wrapping_add(1);
    with(|l| {
        if l.discovery != id || !l.authorize(revision) {
            return len;
        }
        l.offer(buf, len, now)
    })
    .unwrap_or(len)
}

fn enqueue(
    request: bool,
    data: &mut [u8],
    mut live: impl FnMut() -> bool,
    mut queue: impl FnMut(&mut [u8]) -> i32,
) -> (u32, u32) {
    if !live() || (request && queue(&mut [0x80, 2, 8, 0]) != 0) {
        return (0, REFUSED);
    }
    let accepted = live() && queue(data) == 0;
    (u32::from(request), if accepted { QUEUED } else { RETRY })
}

fn transmit(
    now: i64,
    wanted: Option<u8>,
    mut active: impl FnMut(u32) -> bool,
    queue: impl FnMut(&mut [u8]) -> i32,
) -> u32 {
    // Never wait and never take a second claim on a reentrant TX callback.
    if SENDING.swap(true, Ordering::Acquire) {
        return 0;
    }
    let mut storage = [0u8; 64];
    let batch = with(|l| {
        let size = l.send(now, wanted, &mut storage)?.len();
        Some((l.epoch, l.consent, l.discovery, size))
    });
    let mut consumed = 0;
    if let Some(Some((epoch, consent, offer, size))) = batch {
        let start = storage.len().saturating_sub(size);
        if let Some(bytes) = storage.get_mut(start..) {
            let (handled, result) = enqueue(
                wanted.is_some(),
                bytes,
                || {
                    consent != 0
                        && active(consent)
                        && EPOCH.load(Ordering::Acquire) == epoch
                        && DISCOVERY.load(Ordering::Acquire) == offer
                },
                queue,
            );
            COMPLETED.store(result, Ordering::Release);
            consumed = handled;
        }
    }
    SENDING.store(false, Ordering::Release);
    consumed
}

pub(crate) fn reset(high: bool) {
    HIGH.store(high, Ordering::Release);
    EPOCH.fetch_add(1, Ordering::AcqRel);
}

pub(crate) fn navigation(kind: u32, buf: &[u8], revision: u32) {
    let token = EPOCH.load(Ordering::Acquire);
    if !HIGH.load(Ordering::Acquire) {
        return;
    }
    match kind {
        0x8008 if revision != 0 => {
            let forecast = paths::forecast(buf);
            with(|l| {
                if l.epoch != token || l.consent != revision {
                    return;
                }
                l.dirty = true;
                if let Some(f) = forecast {
                    l.forecasts = l.forecasts.saturating_add(1);
                    l.forecast = f;
                } else {
                    l.invalid = l.invalid.saturating_add(1);
                    l.forecast = Forecast::EMPTY;
                }
            });
        }
        0x8009 => {
            let route = paths::route(buf);
            with(|l| {
                if l.epoch != token {
                    return;
                }
                l.dirty = true;
                if let Some(r) = route {
                    l.routes = l.routes.saturating_add(1);
                    l.route = r;
                } else {
                    l.bad_route = l.bad_route.saturating_add(1);
                    l.route = Route::default();
                }
            });
        }
        _ => {}
    }
}

pub(crate) fn bridge(op: i32, row: &mut [i32], at: i64, now: i64) -> Option<i32> {
    if !matches!(row.len(), 35 | 38) {
        return None;
    }
    let (row, extra) = row.split_at_mut_checked(35)?;
    let row: &mut [i32; 35] = row.try_into().ok()?;
    if now < 0 {
        return None;
    }
    #[cfg(target_os = "android")]
    let revision = arm::consent();
    #[cfg(not(target_os = "android"))]
    let revision = match op {
        219 if matches!(row, [1, 1, 1, 0, ..]) => 1,
        220 => row[28] as u32,
        _ => 0,
    };
    match op {
        219 => with(|l| {
            let active = l.authorize(revision);
            // These are private scratch slots until op 221 replaces them
            // with counters. Neither token is a measurement.
            row[27] = l.epoch as i32;
            row[28] = revision as i32;
            l.schedule(now, active)
        }),
        220 if (0..=1000).contains(&now.saturating_sub(at)) => with(|l| {
            if revision == 0
                || l.consent != revision
                || row[28] as u32 != revision
                || l.read != at
                || l.reader != Some(row[27] as u32)
            {
                return 0;
            }
            l.reader = None;
            let sample = Sample::read(row[0], row[1], row[2], at).unwrap_or(Sample::NONE);
            // A changed reading deserves a rate-limited diagnostic even if
            // the phone has not subscribed. It never grants another send.
            l.dirty |=
                !sample.unchanged(l.sample) || sample.mask(at) != l.sample.mask(at) || l.log < 0;
            l.sample = sample;
            1
        }),
        221 => with(|l| {
            #[cfg(target_os = "android")]
            l.authorize(revision);
            l.journal(row, extra, now)
        })?,
        223 => {
            reset(false);
            Some(1)
        }
        _ => None,
    }
}

fn locate(message: &[u8], radio: bool) -> Option<usize> {
    use crate::protobuf::{Reader, Wire};
    let mut found = None;
    let mut seen = [false; 256];
    let mut budget = 512;
    let mut top = Reader::new(message.strip_prefix(&[0, 6])?, &mut budget);
    while !top.buf.is_empty() {
        let start = message.len().checked_sub(top.buf.len())?;
        let (id, v) = top.next(0)?;
        if id != 1 {
            continue;
        }
        let mut service = top.message(v)?;
        let mut number = None;
        let mut sensor = false;
        while !service.buf.is_empty() {
            match service.next(6)? {
                (1, Wire::Var(n @ 1..=255)) => number = Some(n as usize),
                (1, _) => return None,
                (2, Wire::Blob(_)) => sensor = true,
                (7, _) if radio => return None,
                (2, _) => return None,
                _ => {}
            }
        }
        let key = seen.get_mut(number?)?;
        if *key {
            return None;
        }
        *key = true;
        let (matches, expected) = if radio {
            (number == Some(23), radio::RADIO_NAME)
        } else {
            (sensor, energy::SENSOR)
        };
        if matches {
            let end = message.len().checked_sub(top.buf.len())?;
            if found.is_some() || message.get(start..end)? != expected {
                return None;
            }
            found = Some(start);
        }
    }
    found
}

pub(super) fn declare_radio(message: &mut [u8]) -> Option<()> {
    let start = locate(message, true)?;
    *message.get_mut(start..)?.first_chunk_mut::<16>()? = *radio::RADIO;
    Some(())
}
