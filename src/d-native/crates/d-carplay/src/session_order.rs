// SPDX-License-Identifier: GPL-3.0-or-later
//! Two session slots. Their indices are part of the display completion token.

pub(crate) struct SessionOrder {
    prefer_second: bool,
}

impl SessionOrder {
    pub(crate) const fn new() -> Self {
        Self {
            prefer_second: false,
        }
    }

    /// Existing owners keep their slot and do not consume a turn. Prefer a
    /// vacancy over eviction. When both slots are free, continue rotating so
    /// reconnects use both independent serial ranges.
    pub(crate) fn select<'a, T>(
        &mut self,
        [first, second]: &'a mut [T; 2],
        key: usize,
        owner: impl Fn(&T) -> usize,
    ) -> &'a mut T {
        let (a, b) = (owner(first), owner(second));
        if a == key {
            return first;
        }
        if b == key {
            return second;
        }
        let use_second = match (a, b) {
            (0, 0) => self.prefer_second,
            (0, _) => false,
            (_, 0) => true,
            _ => self.prefer_second,
        };
        self.prefer_second = !use_second;
        if use_second {
            second
        } else {
            first
        }
    }
}

#[cfg(test)]
mod tests {
    use super::SessionOrder;

    #[test]
    fn reconnect_rotates_even_when_the_old_owner_released_its_slot() {
        let mut order = SessionOrder::new();
        for expected in [[7, 0], [0, 7], [7, 0], [0, 7]] {
            let mut slots = [0, 0];
            *order.select(&mut slots, 7, |v| *v) = 7;
            assert_eq!(slots, expected);
            assert_eq!(*order.select(&mut slots, 7, |v| *v), 7);
        }
    }

    #[test]
    fn reconnect_uses_the_vacancy_and_never_retires_the_other_receiver() {
        let mut order = SessionOrder::new();
        let mut slots = [0, 0];
        for (key, expected) in [(1, [1, 0]), (2, [1, 2]), (1, [1, 2])] {
            *order.select(&mut slots, key, |v| *v) = key;
            assert_eq!(slots, expected);
        }
        slots[1] = 0;
        *order.select(&mut slots, 3, |v| *v) = 3;
        assert_eq!(slots, [1, 3]);
        *order.select(&mut slots, 4, |v| *v) = 4;
        assert_eq!(slots, [4, 3]);
        slots[0] = 0;
        *order.select(&mut slots, 5, |v| *v) = 5;
        assert_eq!(slots, [5, 3]);
        *order.select(&mut slots, 6, |v| *v) = 6;
        assert_eq!(slots, [5, 6]);
    }
}
