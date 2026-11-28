//! Extended analytics over numeric, insertion-ordered records. Dates are local epoch days.
use std::collections::{BTreeMap, HashMap, HashSet};

pub const NONE: i64 = i64::MIN;
pub const HEADER: usize = 17;
pub const CUSTOMER: usize = 18;
pub const DAY: usize = 10;

#[derive(Clone, Copy, Debug)]
pub struct Row {
    pub id: i64,
    pub owner: usize,
    pub kind: i64,
    pub amount: i64,
    pub reversed: i64,
    pub day: i64,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Error {
    Invalid,
    Overflow,
}

fn add(value: &mut i64, amount: i64) -> Result<(), Error> {
    *value = value.checked_add(amount).ok_or(Error::Overflow)?;
    Ok(())
}

#[derive(Default)]
struct Movement([i64; 8]);

impl Movement {
    fn add(&mut self, kind: usize, amount: i64) -> Result<(), Error> {
        add(&mut self.0[kind], amount)?;
        add(&mut self.0[kind + 4], 1)
    }

    fn net(&self) -> Result<i64, Error> {
        self.0[0]
            .checked_sub(self.0[1])
            .and_then(|v| v.checked_sub(self.0[2]))
            .and_then(|v| v.checked_add(self.0[3]))
            .ok_or(Error::Overflow)
    }
}

struct Effective([i64; 5]);

impl Default for Effective {
    fn default() -> Self {
        Self([0, 0, 0, 0, NONE])
    }
}

impl Effective {
    fn add(&mut self, row: &Row) -> Result<(), Error> {
        if row.kind == 1 {
            add(&mut self.0[0], row.amount)?;
            add(&mut self.0[2], 1)?;
            self.0[4] = self.0[4].max(row.amount);
        } else {
            add(&mut self.0[1], row.amount)?;
            add(&mut self.0[3], 1)?;
        }
        Ok(())
    }
}

struct Customer {
    opening: i64,
    flow: Movement,
    effective: Effective,
    first: i64,
    last: i64,
    last_payment: i64,
}

impl Default for Customer {
    fn default() -> Self {
        Self {
            opening: 0,
            flow: Movement::default(),
            effective: Effective::default(),
            first: NONE,
            last: NONE,
            last_payment: NONE,
        }
    }
}

fn append_days(
    output: &mut Vec<i64>,
    days: BTreeMap<i64, Movement>,
    mut running: i64,
) -> Result<(), Error> {
    for (date, movement) in days {
        add(&mut running, movement.net()?)?;
        output.push(date);
        output.extend(movement.0);
        output.push(running);
    }
    Ok(())
}

/// Flat, sparse output: header, one fixed record per owner, global days, focused days.
/// Empty directory-only owners are supplied by the platform adapter.
pub fn calculate(
    rows: &[Row],
    owners: usize,
    from: i64,
    to: i64,
    focus: Option<usize>,
) -> Result<Vec<i64>, Error> {
    if from > to || owners > rows.len() || focus.is_some_and(|id| id >= owners) {
        return Err(Error::Invalid);
    }
    let mut customers: Vec<Customer> = (0..owners).map(|_| Customer::default()).collect();
    let mut earlier = HashMap::<i64, &Row>::with_capacity(rows.len());
    let mut canceled = HashSet::new();
    let mut canceled_as_of_end = HashSet::new();
    let mut flow = Movement::default();
    let mut effective = Effective::default();
    let mut daily = BTreeMap::<i64, Movement>::new();
    let mut focused = BTreeMap::<i64, Movement>::new();
    let mut opening = 0_i64;

    for row in rows {
        if row.id <= 0
            || row.owner >= owners
            || row.day == NONE
            || !(1..=crate::MAX_AMOUNT).contains(&row.amount)
            || earlier.contains_key(&row.id)
        {
            return Err(Error::Invalid);
        }
        let kind = match row.kind {
            1 => 0,
            2 => 1,
            3 => {
                let original = earlier.get(&row.reversed).ok_or(Error::Invalid)?;
                if original.owner != row.owner
                    || original.amount != row.amount
                    || !canceled.insert(row.reversed)
                {
                    return Err(Error::Invalid);
                }
                if row.day <= to {
                    canceled_as_of_end.insert(row.reversed);
                }
                match original.kind {
                    1 => 2,
                    2 => 3,
                    _ => return Err(Error::Invalid),
                }
            }
            _ => return Err(Error::Invalid),
        };
        let customer = &mut customers[row.owner];
        if row.day < from {
            let delta = if kind == 0 || kind == 3 {
                row.amount
            } else {
                -row.amount
            };
            add(&mut opening, delta)?;
            add(&mut customer.opening, delta)?;
        } else if row.day <= to {
            flow.add(kind, row.amount)?;
            customer.flow.add(kind, row.amount)?;
            daily.entry(row.day).or_default().add(kind, row.amount)?;
            if focus == Some(row.owner) {
                focused.entry(row.day).or_default().add(kind, row.amount)?;
            }
        }
        earlier.insert(row.id, row);
    }

    for row in rows {
        if row.kind == 3 || row.day > to || canceled_as_of_end.contains(&row.id) {
            continue;
        }
        let customer = &mut customers[row.owner];
        if row.kind == 1 {
            customer.first = if customer.first == NONE {
                row.day
            } else {
                customer.first.min(row.day)
            };
            customer.last = customer.last.max(row.day);
        } else {
            customer.last_payment = customer.last_payment.max(row.day);
        }
        if row.day >= from {
            customer.effective.add(row)?;
            effective.add(row)?;
        }
    }

    let closing = opening.checked_add(flow.net()?).ok_or(Error::Overflow)?;
    let capacity = HEADER + owners * CUSTOMER + (daily.len() + focused.len()) * DAY;
    let mut output = Vec::with_capacity(capacity);
    output.extend([opening, closing]);
    output.extend(flow.0);
    output.extend(effective.0);
    output.extend([daily.len() as i64, focused.len() as i64]);
    let focus_opening = focus.map_or(0, |id| customers[id].opening);
    for customer in customers {
        let closing = customer
            .opening
            .checked_add(customer.flow.net()?)
            .ok_or(Error::Overflow)?;
        output.extend([customer.opening, closing]);
        output.extend(customer.flow.0);
        output.extend(customer.effective.0);
        output.extend([customer.first, customer.last, customer.last_payment]);
    }
    append_days(&mut output, daily, opening)?;
    append_days(&mut output, focused, focus_opening)?;
    Ok(output)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cancellation_cutoff_and_sparse_days() {
        let rows = [
            Row {
                id: 1,
                owner: 0,
                kind: 1,
                amount: 35000,
                reversed: 0,
                day: 1,
            },
            Row {
                id: 2,
                owner: 0,
                kind: 2,
                amount: 10000,
                reversed: 0,
                day: 2,
            },
            Row {
                id: 3,
                owner: 0,
                kind: 3,
                amount: 10000,
                reversed: 2,
                day: 4,
            },
        ];
        let result = calculate(&rows, 1, 1, 3, Some(0)).unwrap();
        assert_eq!(
            &result[..HEADER],
            &[
                0, 25000, 35000, 10000, 0, 0, 1, 1, 0, 0, 35000, 10000, 1, 1, 35000, 2, 2
            ]
        );
        assert_eq!(
            &result[HEADER..HEADER + CUSTOMER],
            &[
                0, 25000, 35000, 10000, 0, 0, 1, 1, 0, 0, 35000, 10000, 1, 1, 35000, 1, 1, 2
            ]
        );
        assert_eq!(calculate(&rows, 1, 1, 4, None).unwrap()[1], 35000);
        let empty = calculate(&[], 0, -100000, 100000, None).unwrap();
        assert_eq!(empty.len(), HEADER);
        assert_eq!(empty[14], NONE);
        let invalid = [rows[0], rows[0]];
        assert_eq!(calculate(&invalid, 1, 1, 4, None), Err(Error::Invalid));
    }
}
