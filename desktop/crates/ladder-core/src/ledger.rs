//! 期初＋成交簿＋入金出金 → 持倉。規則正本是 `tools\gen_ledger_vectors.py` 的 `position()`，
//! 語意跟 Android 的 `Ledger.kt` 一樣：移動平均成本含買進手續費（台股券商 App 的「平均成本」），賣出照平均成本沖。

use chrono::NaiveDate;

use crate::model::{Account, Bar, CashMove, Opening, RefMode, Rules, Side, Trade, TradeKind};

/// 持倉現況。價位、金額都是真實價（元）。
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Position {
    pub shares: f64,
    pub avg_cost: f64,
    pub cost_basis: f64,
    pub cash: f64,
    pub realized_pnl: f64,
    pub fees_paid: f64,
    pub net_deposits: f64,
    pub ref_price: f64,
    pub ref_date: Option<NaiveDate>,
}

impl Position {
    /// 投入本金：期初（股票成本＋預備金）加淨入金。買賣只在股票與預備金之間搬，手續費與損益記在已實現裡，所以它不變。
    pub fn invested(&self) -> f64 {
        self.cost_basis + self.cash - self.realized_pnl
    }

    /// 總損益＝未實現＋已實現＝總資產−投入本金。
    pub fn total_pnl(&self, price: f64) -> f64 {
        self.shares * price - self.cost_basis + self.realized_pnl
    }

    pub fn account(&self) -> Account {
        Account { shares: self.shares, cash: self.cash, ref_price: self.ref_price, ref_date: self.ref_date }
    }

    pub fn unrealized_pnl(&self, price: f64) -> f64 {
        self.shares * price - self.cost_basis
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum LedgerError {
    /// 賣超過當時的持股。
    Oversold { date: NaiveDate, selling: f64, have: f64 },
}

impl std::fmt::Display for LedgerError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            LedgerError::Oversold { date, selling, have } => write!(f, "{date} 賣 {selling} 股，但只有 {have} 股"),
        }
    }
}

impl std::error::Error for LedgerError {}

/// 照訊號做的成交才重設參考價；自己決定的（`Manual`）、入金買進不動。
fn sets_ref(kind: TradeKind) -> bool {
    matches!(kind, TradeKind::Add | TradeKind::Cut | TradeKind::Derisk | TradeKind::Restore)
}

/// 沒填實付手續費時的估計：費率 × 折扣、無條件捨去到元，有下限。
pub fn est_fee(gross: f64, rules: &Rules) -> f64 {
    rules.min_fee.max((gross * rules.fee_buy * rules.fee_discount).floor())
}

/// 沒填實付證交稅時的估計：賣出費率扣掉手續費率就是稅率。
pub fn est_tax(gross: f64, rules: &Rules) -> f64 {
    (gross * (rules.fee_sell - rules.fee_buy)).floor()
}

fn close_on_or_before(bars: &[Bar], d: NaiveDate) -> Option<f64> {
    bars.iter().rev().find(|b| b.date <= d).map(|b| b.raw_close)
}

fn close_before(bars: &[Bar], d: NaiveDate) -> Option<f64> {
    bars.iter().rev().find(|b| b.date < d).map(|b| b.raw_close)
}

/// 加碼／減碼這種有訊號的成交，訊號日是成交日前一個交易日（畫面預填用）。回傳 (訊號日, 真實收盤)。
pub fn signal_for(bars: &[Bar], fill_date: NaiveDate) -> Option<(NaiveDate, f64)> {
    bars.iter().rev().find(|b| b.date < fill_date).map(|b| (b.date, b.raw_close))
}

/// 同一天先入金出金、再成交；同類照輸入順序。
pub fn position(opening: &Opening, trades: &[Trade], moves: &[CashMove], rules: &Rules, bars: &[Bar]) -> Result<Position, LedgerError> {
    let mut shares = opening.shares;
    let mut cost = opening.shares * opening.avg_cost;
    let mut cash = opening.cash;
    let mut realized = 0.0;
    let mut fees = 0.0;
    let mut deposits = 0.0;
    let mut ref_price = opening.ref_price;
    let mut ref_date = opening.date;
    if ref_price <= 0.0 {
        ref_price = opening.date.and_then(|d| close_on_or_before(bars, d)).unwrap_or(opening.avg_cost);
    }

    enum Ev<'a> {
        Move(&'a CashMove),
        Trade(&'a Trade),
    }
    let mut events: Vec<(NaiveDate, u8, usize, Ev)> = moves.iter().enumerate().map(|(i, m)| (m.date, 0, i, Ev::Move(m))).collect();
    events.extend(trades.iter().enumerate().map(|(i, t)| (t.date, 1, i, Ev::Trade(t))));
    events.sort_by_key(|e| (e.0, e.1, e.2));

    for (_, _, _, ev) in events {
        let t = match ev {
            Ev::Move(m) => {
                cash += m.amount;
                deposits += m.amount;
                continue;
            }
            Ev::Trade(t) => t,
        };
        let gross = t.shares * t.price;
        let fee = t.fee.unwrap_or_else(|| est_fee(gross, rules));
        match t.side {
            Side::Buy => {
                cash -= gross + fee;
                cost += gross + fee;
                shares += t.shares;
                fees += fee;
            }
            Side::Sell => {
                if t.shares > shares + 1e-9 {
                    return Err(LedgerError::Oversold { date: t.date, selling: t.shares, have: shares });
                }
                let tax = t.tax.unwrap_or_else(|| est_tax(gross, rules));
                let out = cost / shares * t.shares;
                cash += gross - fee - tax;
                realized += gross - fee - tax - out;
                cost -= out;
                shares -= t.shares;
                fees += fee + tax;
                if shares <= 1e-9 {
                    shares = 0.0;
                    cost = 0.0;
                }
            }
        }
        if sets_ref(t.kind) || ref_price <= 0.0 {
            ref_price = if rules.ref_mode == RefMode::MyFillPrice || !sets_ref(t.kind) {
                t.price
            } else if t.signal_close > 0.0 {
                t.signal_close
            } else {
                close_before(bars, t.date).unwrap_or(t.price)
            };
            ref_date = Some(t.signal_date.unwrap_or(t.date));
        }
    }
    Ok(Position {
        shares,
        avg_cost: if shares > 0.0 { cost / shares } else { 0.0 },
        cost_basis: cost,
        cash,
        realized_pnl: realized,
        fees_paid: fees,
        net_deposits: deposits,
        ref_price,
        ref_date,
    })
}
