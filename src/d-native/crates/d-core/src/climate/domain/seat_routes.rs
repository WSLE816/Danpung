// SPDX-License-Identifier: GPL-3.0-or-later
//! Pick the source once per snapshot. A valid rear USM option can coexist
//! with BCM front seats. Never take the option from one service and read the
//! state or confirm a write against a different service for the same seat.

use super::*;

impl ClimateStateCore {
    // Existing all-USM and all-B-CAN vehicles retain their established defaults.
    // Cold/unread USM is not a negative result. A car with no USM equipment
    // can still provide B-CAN evidence through a status alone (e.g. AX1).
    #[inline(never)]
    pub(super) fn seat_backend(&self) -> Backend {
        let s = &self.r.seats;
        let mut bcan = self.supports(M::GetVrSeatDrvOption) && valid_option(s.vr_option)
            || self.supports(M::GetVrStatus) && valid_option(s.vr_ast_option);
        for i in 0..4 {
            let usm = s.options[i];
            if self.supports(OPTIONS[i]) && (valid_option(usm) || usm == UNREAD) {
                return Backend::Usm;
            }
            bcan |= self.supports(BCM_OPTIONS[i]) && valid_option(s.bcm_options[i])
                || self.supports(BCM_STATES[i]) && valid_state(s.bcm_raw[i]);
        }
        if bcan {
            Backend::BcmVr
        } else {
            Backend::Usm
        }
    }

    fn front_needs_probe(&self, i: usize) -> bool {
        let usm = &self.r.seats;
        !self.supports(OPTIONS[i]) || matches!(usm.options[i], -1 | 0) && !valid_state(usm.raw[i])
    }

    /// A mixed vehicle needs a positive equipment response for this exact
    /// front seat. An inferred level, a cached option, or the peer's BCM
    /// response cannot open a new control. The live getter is still required.
    #[inline(never)]
    pub(super) fn seat_routes(&self) -> [Backend; 4] {
        let s = &self.r.seats;
        if valid_option(s.options[0])
            && valid_option(s.options[1])
            && self.supports(OPTIONS[0])
            && self.supports(OPTIONS[1])
        {
            return [Backend::Usm; 4];
        }
        let mut routes = [self.seat_backend(); 4];
        if routes[0] == Backend::Usm && self.has_usm_seat() {
            for (i, route) in routes.iter_mut().enumerate().take(2) {
                if !self.front_needs_probe(i) || !self.supports(BCM_STATES[i]) {
                    continue;
                }
                let (vr, option) = if i == 0 {
                    (M::GetVrSeatDrvOption, s.vr_option)
                } else {
                    (M::GetVrStatus, s.vr_ast_option)
                };
                if self.supports(BCM_OPTIONS[i]) && valid_option(s.bcm_options[i])
                    || self.supports(vr) && valid_option(option)
                {
                    *route = Backend::BcmVr;
                }
            }
        }
        routes
    }

    fn has_usm_seat(&self) -> bool {
        OPTIONS
            .iter()
            .zip(self.r.seats.options)
            .any(|(&method, opt)| valid_option(opt) && self.supports(method))
    }

    fn front_probe(i: usize, calls: &mut Vec<Call>) {
        calls.push(Call::new(BCM_OPTIONS[i], &[]));
        calls.push(if i == 0 {
            Call::new(M::GetVrSeatDrvOption, &[])
        } else {
            Call::new(M::GetVrStatus, &[0x52])
        });
        calls.push(Call::new(BCM_STATES[i], &[]));
    }

    pub(super) fn add_seat_probes(&self, calls: &mut Vec<Call>) {
        if !self.has_usm_seat() {
            calls.extend(BCM_PROBES.map(|m| Call::new(m, &[])));
            calls.push(Call::new(M::GetVrStatus, &[0x52]));
            return;
        }
        // Partial responses can arrive after the first boot probe.
        for i in 0..2 {
            if self.front_needs_probe(i) {
                Self::front_probe(i, calls);
            }
        }
    }

    /// Only a seat callback can refresh missing front equipment after the boot
    /// probes. Never poll seats in response to fan or temperature changes.
    pub(super) fn seat_event_reads(&self, indices: &[usize]) -> Vec<Call> {
        if indices.is_empty() {
            return Vec::new();
        }
        let routes = self.seat_routes();
        let states = Self::seat_states(routes);
        let mut calls = Vec::with_capacity(indices.len());
        for &i in indices {
            if i >= 2 && self.r.rear_lock != 0 {
                continue;
            }
            if i < 2
                && routes[i] == Backend::Usm
                && self.front_needs_probe(i)
                && self.has_usm_seat()
                && self.supports(BCM_STATES[i])
            {
                Self::front_probe(i, &mut calls);
            }
            if let Some(&method) = states.get(i) {
                calls.push(Call::new(method, &[]));
            }
        }
        calls.retain(|call| self.supports(call.method));
        calls
    }

    pub fn seat_backend_label(&self) -> &'static str {
        let s = &self.r.seats;
        let routes = self.seat_routes();
        if routes.iter().any(|b| *b != routes[0]) {
            return "mixed";
        }
        match routes[0] {
            Backend::BcmVr => "bcm_vr",
            Backend::Usm
                if (0..4).any(|i| {
                    self.supports(OPTIONS[i])
                        && (valid_option(s.options[i]) || valid_state(s.raw[i]))
                }) =>
            {
                "usm"
            }
            Backend::Usm => "none",
        }
    }
    #[cfg(any(target_os = "linux", test))]
    pub(in crate::climate) fn seat_report(
        &self,
        now: std::time::Instant,
        aa_write: bool,
        cp_write: bool,
    ) -> String {
        let routes = self.seat_routes();
        let seats = &self.r.seats;
        let mut report = format!("seat.backend={}\n", self.seat_backend_label());
        for (i, name) in ["driver", "passenger", "rear_left", "rear_right"].iter().enumerate() {
            let backend = routes[i];
            let age = seats.observed[usize::from(backend == Backend::BcmVr)][i]
                .and_then(|t| now.checked_duration_since(t))
                .map_or(-1, |d| d.as_millis().min(i32::MAX as u128) as i32);
            // Keep observations separate from the controller's inferred B-CAN defaults.
            let (opt, source, raw) = match backend {
                Backend::Usm => (seats.options[i], "usm", seats.raw[i]),
                Backend::BcmVr => {
                    let bcm = seats.bcm_options[i];
                    let vr = match i {
                        0 => seats.vr_option,
                        1 => seats.vr_ast_option,
                        _ => seats::UNREAD,
                    };
                    if valid_option(bcm) {
                        (bcm, "bcm", seats.bcm_raw[i])
                    } else if valid_option(vr) {
                        (vr, "vr", seats.bcm_raw[i])
                    } else {
                        (seats::UNREAD, "unknown", seats.bcm_raw[i])
                    }
                }
            };
            let setter = self.seat_writer(backend, i);
            let observe = |write| {
                let seat = seats::diagnostic(opt, raw, age, setter, write);
                if i < 2 { seat } else { seat.rear(self.r.rear_lock) }
            };
            let visible = if i >= 2 && self.r.rear_lock != 0 { -1 } else { raw };
            observe(aa_write).append(&mut report, name, &observe(cp_write), source, visible);
        }
        // Raw reads only. Never use the temporary command-confirmation
        // display or synthesize a capability by trying a setter.
        super::buttons::facts(&mut report, self, aa_write, cp_write);
        report
    }

    pub(super) fn seat_view(&self, routes: [Backend; 4]) -> ([i32; 4], [i32; 4]) {
        self.r.seats.view(routes)
    }

    pub(super) fn seat_states(routes: [Backend; 4]) -> [M; 4] {
        [0, 1, 2, 3].map(|i| match routes[i] {
            Backend::Usm => STATES[i],
            Backend::BcmVr => BCM_STATES[i],
        })
    }
    /// 이 좌석에 쓸 수 있는 OEM 세터가 있는가.
    fn seat_writer(&self, backend: Backend, i: usize) -> bool {
        match backend {
            Backend::Usm => SETTERS.get(i).is_some_and(|m| self.supports(*m)),
            Backend::BcmVr => {
                VR_SETTERS.get(i).is_some_and(|m| self.supports(*m))
                    || self.supports(M::RequestHeatingSeatProfileCmd)
                    || self.supports(M::RequestSeatHeaterVentInfo)
            }
        }
    }

    pub(super) fn seat_writers(&self, routes: [Backend; 4]) -> [bool; 4] {
        [0, 1, 2, 3].map(|i| self.seat_writer(routes[i], i))
    }

    /// For the write receipt, always read the target seat's own raw value.
    pub fn seat_raw(&self, i: usize) -> i32 {
        let s = &self.r.seats;
        match self.seat_routes().get(i) {
            Some(Backend::Usm) => s.raw[i],
            Some(Backend::BcmVr) => s.bcm_raw[i],
            None => -1,
        }
    }
}
