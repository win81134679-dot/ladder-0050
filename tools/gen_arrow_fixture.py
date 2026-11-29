"""產生 Kotlin Arrow 讀取器的測試夾具 docs/vectors/arrow_small.feather 與 arrow_small.json。
跟 FinLab 真檔同一種結構：Arrow IPC file、1 個 record batch、ZSTD 壓縮、第一欄 date（timestamp[ns]）、其餘 double、有 NaN／null。
zhixin venv：python -I -X utf8 tools/gen_arrow_fixture.py
另外 --real <feather> <欄> 會用 tools/arrow_range.py 讀本機整檔，印出跟 pyarrow 的比對（驗證讀取器本身）。
"""
import json
import os
import sys

import numpy as np
import pandas as pd
import pyarrow as pa
import pyarrow.feather as ft

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "..", "docs", "vectors")


def main():
    rng = np.random.default_rng(7)
    dates = pd.bdate_range("2024-01-02", periods=300)
    df = pd.DataFrame(index=dates)
    df.index.name = "date"
    for name in ("0050", "0056", "2330", "9999"):
        v = np.round(50 + rng.standard_normal(len(dates)).cumsum(), 4)
        if name == "9999":
            v[:120] = np.nan
        if name == "0050":
            v[7] = np.nan
        df[name] = v
    path = os.path.join(OUT, "arrow_small.feather")
    out = df.reset_index()
    out["date"] = out["date"].astype("datetime64[ns]")
    ft.write_feather(out, path, compression="zstd")
    t = ft.read_table(path)
    exp = {
        "columns": t.column_names,
        "rows": t.num_rows,
        "dates": [str(d.date()) for d in df.index],
        "0050": [None if np.isnan(x) else x for x in df["0050"].tolist()],
        "9999": [None if np.isnan(x) else x for x in df["9999"].tolist()],
        "file_size": os.path.getsize(path),
        "date_unit": str(t.schema.field("date").type),
    }
    with open(os.path.join(OUT, "arrow_small.json"), "w", encoding="utf-8") as fh:
        json.dump(exp, fh, ensure_ascii=False)
    print("寫出", path, os.path.getsize(path), "bytes；欄", t.column_names, "列", t.num_rows)
    sys.path.insert(0, HERE)
    import arrow_range as A
    for col in ("0050", "9999"):
        names, ds, vals, fetched, flen, mlen = A.read_column(A.Src(path), col)
        got = [None if v is None else round(v, 4) for v in vals]
        want = [None if v is None else round(v, 4) for v in exp[col]]
        assert got == want, col
        assert [str(pd.Timestamp(x).date()) for x in ds] == exp["dates"]
    print("arrow_range.py 讀夾具跟 pyarrow 一致")


if __name__ == "__main__":
    main()
