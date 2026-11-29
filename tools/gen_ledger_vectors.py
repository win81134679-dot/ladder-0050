"""Ledger（期初＋成交簿＋入金出金 → 持倉）的 Python 對照實作與向量 docs/vectors/ledger_cases.json。
Kotlin（engine/Ledger.kt）與 Rust 都要逐案一致。任何 python：python -I -X utf8 tools/gen_ledger_vectors.py

規則：
- 事件依日期排；同一天先入金出金、再成交，成交照輸入順序。
- 買：費用＝trade.fee，沒填就 floor(金額 × feeBuy × feeDiscount)，至少 minFee；預備金 −(金額＋費)，成本 +(金額＋費)。
- 賣：費用同上；稅＝trade.tax，沒填就 floor(金額 × (feeSell − feeBuy))；預備金 +(金額 − 費 − 稅)；
  沖銷成本＝平均成本 × 股數；已實現＝金額 − 費 − 稅 − 沖銷成本。賣超過持股是錯誤。
- 參考價起點：opening.refPrice，沒填用 opening.date 當天（或之前最近一天）的真實收盤，再沒有就用 avgCost。
  ADD／CUT／DERISK／RESTORE 的成交重設參考價：SIGNAL_CLOSE 模式用 signalClose，沒填用成交日前一個交易日的收盤，再沒有用成交價；
  MY_FILL_PRICE 模式用成交價。MANUAL、CONTRIB_BUY 不動參考價，除非還沒有參考價（那就由第一筆成交的成交價設定）。
- 預備金不計息（真實帳戶以使用者記的為準）。
"""
import json
import math
import os

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "docs", "vectors", "ledger_cases.json")
REF_KINDS = {"ADD", "CUT", "DERISK", "RESTORE"}


def close_on_or_before(bars, date):
    best = None
    for b in bars:
        if b["date"] <= date:
            best = b["rawClose"]
    return best


def close_before(bars, date):
    best = None
    for b in bars:
        if b["date"] < date:
            best = b["rawClose"]
    return best


def est_fee(gross, rules):
    return max(rules["minFee"], math.floor(gross * rules["feeBuy"] * rules["feeDiscount"]))


def position(opening, trades, moves, rules, bars):
    sh = opening["shares"]
    cost = opening["shares"] * opening["avgCost"]
    cash = opening["cash"]
    realized = fees = deposits = 0.0
    ref = opening.get("refPrice") or 0.0
    ref_date = opening.get("date", "")
    if ref <= 0:
        ref = (close_on_or_before(bars, opening["date"]) if opening.get("date") else None) or opening["avgCost"] or 0.0
    events = [(m["date"], 0, i, "move", m) for i, m in enumerate(moves)] + [(t["date"], 1, i, "trade", t) for i, t in enumerate(trades)]
    for date, _, _, kind, x in sorted(events, key=lambda e: (e[0], e[1], e[2])):
        if kind == "move":
            cash += x["amount"]
            deposits += x["amount"]
            continue
        gross = x["shares"] * x["price"]
        fee = x["fee"] if x.get("fee") is not None else est_fee(gross, rules)
        if x["side"] == "BUY":
            cash -= gross + fee
            cost += gross + fee
            sh += x["shares"]
            fees += fee
        else:
            if x["shares"] > sh + 1e-9:
                raise ValueError(f"{date} 賣 {x['shares']} 股，但只有 {sh} 股")
            tax = x["tax"] if x.get("tax") is not None else math.floor(gross * (rules["feeSell"] - rules["feeBuy"]))
            avg = cost / sh
            out = avg * x["shares"]
            cash += gross - fee - tax
            realized += gross - fee - tax - out
            cost -= out
            sh -= x["shares"]
            fees += fee + tax
            if sh <= 1e-9:
                sh, cost = 0.0, 0.0
        if x.get("kind", "MANUAL") in REF_KINDS or ref <= 0:
            if rules["refMode"] == "MY_FILL_PRICE" or x.get("kind", "MANUAL") not in REF_KINDS:
                ref = x["price"]
            else:
                ref = x.get("signalClose") or close_before(bars, date) or x["price"]
            ref_date = x.get("signalDate") or date
    return {"shares": sh, "avgCost": cost / sh if sh > 0 else 0.0, "costBasis": cost, "cash": cash, "realizedPnl": realized,
            "feesPaid": fees, "netDeposits": deposits, "refPrice": ref, "refDate": ref_date}


RULES = {"feeBuy": 0.001425, "feeSell": 0.002425, "feeDiscount": 1.0, "minFee": 1.0, "refMode": "SIGNAL_CLOSE"}
BARS = [{"date": d, "rawClose": c} for d, c in [
    ("2026-11-02", 90.0), ("2026-11-03", 89.5), ("2026-11-19", 85.1), ("2026-11-20", 84.45), ("2026-11-21", 84.9),
    ("2026-11-24", 88.0), ("2026-11-25", 91.2), ("2026-11-26", 92.0), ("2026-11-27", 92.4)]]


def case(name, opening, trades, moves=(), rules=None, expect_error=None):
    r = {**RULES, **(rules or {})}
    c = {"name": name, "rules": r, "opening": opening, "trades": list(trades), "cashMoves": list(moves)}
    if expect_error:
        try:
            position(opening, c["trades"], c["cashMoves"], r, BARS)
        except ValueError as e:
            c["error"] = str(e)
        else:
            raise AssertionError(name)
    else:
        c["expect"] = position(opening, c["trades"], c["cashMoves"], r, BARS)
    return c


def T(i, date, side, shares, price, kind="MANUAL", fee=None, tax=None, sd="", sc=0.0):
    return {"id": i, "date": date, "side": side, "shares": shares, "price": price, "fee": fee, "tax": tax, "kind": kind,
            "signalDate": sd, "signalClose": sc, "note": ""}


def main():
    op = {"date": "2026-11-02", "shares": 400.0, "avgCost": 88.12, "cash": 40000.0, "refPrice": 0.0}
    cases = [
        case("期初而已，參考價用期初日收盤", op, []),
        case("加碼一筆，實付手續費、訊號收盤重設參考價", op, [T("t1", "2026-11-21", "BUY", 321, 84.30, "ADD", fee=11.0, sd="2026-11-20", sc=84.45)]),
        case("加碼沒填訊號收盤：用成交日前一個交易日收盤", op, [T("t1", "2026-11-21", "BUY", 321, 84.30, "ADD")]),
        case("參考價用我的成交價", op, [T("t1", "2026-11-21", "BUY", 321, 84.30, "ADD", sd="2026-11-20", sc=84.45)], rules={"refMode": "MY_FILL_PRICE"}),
        case("手動買不動參考價、估手續費有 2.8 折與下限", op, [T("t1", "2026-11-24", "BUY", 3, 88.0), T("t2", "2026-11-25", "BUY", 100, 91.2)],
             rules={"feeDiscount": 0.28, "minFee": 1.0}),
        case("減碼賣出：平均成本沖銷、估稅、已實現", op, [T("t1", "2026-11-21", "BUY", 321, 84.30, "ADD", fee=11.0, sc=84.45, sd="2026-11-20"),
                                                     T("t2", "2026-11-27", "SELL", 144, 92.40, "CUT", sc=92.0, sd="2026-11-26")]),
        case("入金出金同一天先入帳再成交", op, [T("t1", "2026-11-25", "BUY", 100, 91.2, "CONTRIB_BUY")],
             moves=[{"date": "2026-11-25", "amount": 10000.0, "note": "11 月"}, {"date": "2026-11-26", "amount": -2000.0, "note": "出金"}]),
        case("全部賣光後成本歸零", op, [T("t1", "2026-11-27", "SELL", 400, 92.4, "CUT", fee=52.0, tax=36.0, sc=92.4, sd="2026-11-27")]),
        case("賣超過持股是錯誤", op, [T("t1", "2026-11-27", "SELL", 401, 92.4)], expect_error=True),
        case("沒有期初、從零開始", {"date": "", "shares": 0.0, "avgCost": 0.0, "cash": 0.0, "refPrice": 0.0},
             [T("t1", "2026-11-03", "BUY", 50, 89.5, "MANUAL")], moves=[{"date": "2026-11-03", "amount": 5000.0, "note": ""}]),
    ]
    with open(OUT, "w", encoding="utf-8") as fh:
        json.dump({"bars": BARS, "cases": cases}, fh, ensure_ascii=False, indent=1)
    for c in cases:
        e = c.get("expect")
        print(c["name"], "→", c.get("error") or f"{e['shares']:.0f} 股、均價 {e['avgCost']:.4f}、預備金 {e['cash']:.2f}、已實現 {e['realizedPnl']:.2f}、參考價 {e['refPrice']}")


if __name__ == "__main__":
    main()
