//! NavigationStatusEndpoint extensions. Only counts and physical quantities
//! cross this boundary. Never retain a route ID, address, line or authorization.
use crate::protobuf::{Reader, Wire};

#[derive(Clone, Copy, Debug, PartialEq)]
pub(super) struct Forecast {
    pub next: [i32; 3],
    pub empty: [i32; 3],
    pub charge: [i32; 3],
    pub quality: i32,
    pub stops: i32,
    pub chargers: i32,
}
impl Forecast {
    pub const EMPTY: Self = Self {
        next: [-1; 3],
        empty: [-1; 3],
        charge: [-1; 3],
        quality: -1,
        stops: 0,
        chargers: 0,
    };
}

fn value(v: Wire<'_>, max: i32) -> Option<i32> {
    let Wire::Var(x) = v else { return None };
    (x <= max as u64).then_some(x as i32)
}

// Arrival time is field 4. Field 3 is absent in the phone's distance message.
fn triple(mut r: Reader<'_, '_>, charging: bool) -> Option<[i32; 3]> {
    let mut t = [-1; 3];
    while !r.buf.is_empty() {
        let (id, v) = r.next(if charging { 0x0e } else { 0x16 })?;
        match (charging, id) {
            (true, 1) | (false, 2) => {
                let k = usize::from(!charging);
                *t.get_mut(k)? = value(v, 200_000)?;
            }
            (false, 1) => t[0] = value(v, 50_000_000)?,
            (true, 2) => t[1] = value(v, 2_000_000)?,
            (true, 3) | (false, 4) => t[2] = value(v, 31_536_000)?,
            _ => {}
        }
    }
    Some(t)
}

pub(super) fn forecast(data: &[u8]) -> Option<Forecast> {
    if data.len() > 65536 {
        return None;
    }
    let mut budget = 2048;
    let mut top = Reader::new(data, &mut budget);
    let mut payload = None;
    while !top.buf.is_empty() {
        let (id, v) = top.next(2)?;
        if id == 1 {
            payload = Some(v.bytes()?)
        }
    }
    let mut r = Reader::new(payload?, &mut budget);
    let mut f = Forecast::EMPTY;
    while !r.buf.is_empty() {
        let (id, v) = r.next(0x1e)?;
        match id {
            1 => f.next = triple(r.message(v)?, false)?,
            2 => f.empty = triple(r.message(v)?, false)?,
            3 => f.quality = value(v, 2)?,
            4 => f.charge = triple(r.message(v)?, true)?,
            5 => {
                f.stops = f.stops.checked_add(1)?;
                if f.stops > 128 {
                    return None;
                }
                let mut stop = r.message(v)?;
                while !stop.buf.is_empty() {
                    let (k, item) = stop.next(6)?;
                    match k {
                        1 | 2 => {
                            let part = triple(stop.message(item)?, k == 2)?;
                            if k == 2 && part != [-1; 3] {
                                f.chargers = f.chargers.checked_add(1)?
                            }
                        }
                        _ => {}
                    }
                }
            }
            6 => {
                v.bytes()?;
            }
            _ => {}
        }
    }
    (f != Forecast::EMPTY).then_some(f)
}

#[derive(Default, Debug, PartialEq)]
pub(super) struct Route {
    pub legs: i32,
    pub steps: i32,
    pub destinations: i32,
}

fn leaf(mut child: Reader<'_, '_>, dest: bool) -> Option<()> {
    while !child.buf.is_empty() {
        let (k, v) = child.next(if dest { 14 } else { 30 })?;
        match (dest, k) {
            (true, 2) => {
                value(v, 1)?;
            }
            (false, 1) => {
                value(v, i32::MAX)?;
            }
            (true, 1 | 3) | (false, 2..=4) => {
                v.bytes()?;
            }
            _ => {}
        }
    }
    Some(())
}

// GAL 7 preview: zlu.3 -> zlt.4[] -> zlv.4[] and zlv.6.
// These are NOT the ordered maneuvers of the foreground 0x8006 stream.
pub(super) fn route(data: &[u8]) -> Option<Route> {
    if data.len() > 262144 {
        return None;
    }
    let mut budget = 32768;
    let mut outer = Reader::new(data, &mut budget);
    let mut result = Route::default();
    while !outer.buf.is_empty() {
        let (id, v) = outer.next(14)?;
        match id {
            1 => {
                v.bytes()?;
            }
            2 => {
                value(v, i32::MAX)?;
            }
            3 => {
                let mut route = outer.message(v)?;
                while !route.buf.is_empty() {
                    let (k, item) = route.next(0x2e)?;
                    match k {
                        1 | 5 => {
                            item.bytes()?;
                        }
                        2 | 3 => {
                            value(item, i32::MAX)?;
                        }
                        4 => {
                            result.legs = result.legs.checked_add(1)?;
                            if result.legs > 256 {
                                return None;
                            }
                            let mut leg = route.message(item)?;
                            while !leg.buf.is_empty() {
                                let (n, sub) = leg.next(0x6e)?;
                                match n {
                                    1 | 2 => {
                                        value(sub, i32::MAX)?;
                                    }
                                    3 | 5 => {
                                        sub.bytes()?;
                                    }
                                    4 => {
                                        result.steps = result.steps.checked_add(1)?;
                                        if result.steps > 4096 {
                                            return None;
                                        }
                                        leaf(leg.message(sub)?, false)?;
                                    }
                                    6 => {
                                        leaf(leg.message(sub)?, true)?;
                                        result.destinations = result.destinations.checked_add(1)?;
                                    }
                                    _ => {}
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
            _ => {}
        }
    }
    (result.legs > 0).then_some(result)
}
