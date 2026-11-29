"""從 Python 正本（年線抄底/guard_lab.reference）產生 Kotlin 引擎的測試向量 docs/vectors/ladder_*.json。
office venv：python -I -X utf8 tools/gen_vectors.py
每份向量（contrib_* 另有每月入金：fills 多 DEPOSIT／CONTRIB_BUY，equity 與 weight 是入金後的收盤狀態，詳見 contrib_lab.reference_contrib）：params、bars（date/open/close，ADJ 價）、fills（訊號日、動作、訊號收盤、隔天要買賣的金額）、
每 50 天一筆的 equity／weight 抽樣、期末 equity／weight。Kotlin 測試要逐筆一致（金額差 < 0.01、比例差 < 1e-9）。
"""
import json
import os
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
LAB = os.path.join(HERE, "..", "..", "TadeingView 指標研究", "其他指標研究", "年線抄底")
sys.path.insert(0, LAB)
import contrib_lab as CL  # noqa: E402
import guard_lab as GL  # noqa: E402
import money_lab as M  # noqa: E402
import opt_gpu as G  # noqa: E402

E0 = 50_000.0
FB, FS = 0.001425, 0.002425
CASES = {
    "default": dict(fam=1, x=0.10, y=0.20, b=0.50, u=0.20, w0=0.5, gd=1, sz="pos"),
    "noguard_eq": dict(fam=1, x=0.10, y=0.20, b=0.20, u=0.10, w0=0.5, gd=0, sz="eq"),
    "derisk_cap": dict(fam=1, x=0.05, y=0.20, b=0.20, u=0.10, w0=1.0, gd=2, floor=0.3, sz="cap"),
    "fast_wk": dict(fam=1, x=0.10, y=0.20, b=0.50, u=0.20, w0=0.5, gd=4, floor=0.0, sz="pos"),
    "wk_stop": dict(fam=1, x=0.10, y=0.20, b=0.50, u=0.20, w0=0.5, gd=6, sz="pos"),
}
CONTRIB_CASES = {
    "contrib_keep": dict(amount=10_000.0, dom=1, e0=E0, policy="KEEP_WEIGHT"),
    "contrib_allcash": dict(amount=10_000.0, dom=1, e0=E0, policy="ALL_CASH"),
}
FILL_ACTION = {"入金": "DEPOSIT", "入金買進": "CONTRIB_BUY"}


def main():
    M.E0 = E0
    df = G.load()
    mk = M.market(df)
    dates = mk["dates"]
    s = int(np.searchsorted(dates.values, np.datetime64("2008-01-01")))
    e = len(dates)
    out_dir = os.path.join(HERE, "..", "docs", "vectors")
    os.makedirs(out_dir, exist_ok=True)
    bars = [{"date": str(d.date()), "open": float(o), "close": float(c)} for d, o, c in zip(dates, mk["o"], mk["c"])]
    with open(os.path.join(out_dir, "bars_0050_adj.json"), "w", encoding="utf-8") as fh:
        json.dump({"note": "0050 ADJ（FinLab etl:adj_close 比例還原的開收盤），引擎對比例不變，單位不是今天的價", "bars": bars}, fh, ensure_ascii=False)
    for name, p in CASES.items():
        fv, eqs, ws, tr = GL.reference(mk, s, e, p, FB, FS)
        vec = {
            "params": {**p, "e0": E0, "fee_buy": FB, "fee_sell": FS, "rate_year": 0.01, "start": str(dates[s].date())},
            "derived_note": "bear=close<SMA200 且 SMA200<20 天前；crash=close/20 日高 −1 ≤ −15%；wk=上一週（W-FRI）為止 52 週收盤均線",
            "fills": [{"date": str(d), "action": a, "signal_close": c, "amount": int(amt), "bar": int(t) - s} for d, a, c, amt, t in tr],
            "samples": [{"bar": i, "equity": round(float(eqs[i]), 4), "weight": round(float(ws[i]), 10)} for i in range(0, len(eqs), 50)],
            "final": {"equity": round(float(fv), 4), "weight": round(float(ws[-1]), 10), "bars": len(eqs)},
        }
        with open(os.path.join(out_dir, f"ladder_{name}.json"), "w", encoding="utf-8") as fh:
            json.dump(vec, fh, ensure_ascii=False, indent=1)
        print(f"{name}: 成交 {len(tr)} 次，期末 {fv:,.0f}，持股 {ws[-1]:.1%}")
    for name, ct in CONTRIB_CASES.items():
        p = CASES["default"]
        fv, eqs, ws, tr, _ = CL.reference_contrib(mk, s, e, p, FB, FS, ct)
        vec = {
            "params": {**p, "e0": E0, "fee_buy": FB, "fee_sell": FS, "rate_year": 0.01, "start": str(dates[s].date()),
                       "contribution": {"amount": ct["amount"], "day_of_month": ct["dom"], "policy": ct["policy"]}},
            "derived_note": "同 ladder_default；入金日＝每月 day_of_month 號起第一個交易日（該月沒有就用最後一個交易日），只在起點之後、最後一根之前；"
                            "收盤判斷完加減碼訊號後 cash+=amount（DEPOSIT）；KEEP_WEIGHT 的 CONTRIB_BUY＝amount×入金前持股比例（總資產 0 時用 w0），隔天開盤在加減碼成交之後買；ALL_CASH 沒有 CONTRIB_BUY",
            "fills": [{"date": str(d), "action": FILL_ACTION.get(a, a), "signal_close": c, "amount": int(amt), "bar": int(t) - s} for d, a, c, amt, t in tr],
            "samples": [{"bar": i, "equity": round(float(eqs[i]), 4), "weight": round(float(ws[i]), 10)} for i in range(0, len(eqs), 50)],
            "final": {"equity": round(float(fv), 4), "weight": round(float(ws[-1]), 10), "bars": len(eqs)},
        }
        with open(os.path.join(out_dir, f"ladder_{name}.json"), "w", encoding="utf-8") as fh:
            json.dump(vec, fh, ensure_ascii=False, indent=1)
        print(f"{name}: 成交 {len(tr)} 筆（入金 {sum(1 for x in tr if x[1] == '入金')}、入金買進 {sum(1 for x in tr if x[1] == '入金買進')}），期末 {fv:,.0f}，持股 {ws[-1]:.1%}")


if __name__ == "__main__":
    main()
