"""不用 pyarrow、只用 HTTP Range 從 FinLab 的 feather 取一欄（Kotlin FeatherColumnReader 的對照組）。dates 一律換成 ns。
用法：python arrow_range.py <本機 feather 或 https url> <欄名>
"""
import struct
import sys
import urllib.request

import lz4.frame


class Src:
    def __init__(self, path):
        self.path = path
        self.remote = path.startswith("http")
        self.fetched = 0
        if self.remote:
            req = urllib.request.Request(path, method="HEAD")
            req.add_header("User-Agent", "Mozilla/5.0")
            with urllib.request.urlopen(req, timeout=30) as r:
                self.size = int(r.headers["Content-Length"])
        else:
            import os
            self.size = os.path.getsize(path)

    def read(self, off, n):
        self.fetched += n
        if self.remote:
            req = urllib.request.Request(self.path)
            req.add_header("User-Agent", "Mozilla/5.0")
            req.add_header("Range", f"bytes={off}-{off + n - 1}")
            with urllib.request.urlopen(req, timeout=60) as r:
                assert r.status == 206, r.status
                return r.read()
        with open(self.path, "rb") as f:
            f.seek(off)
            return f.read(n)


class FB:
    """最小 flatbuffers 讀取器：table 的欄位用 vtable 索引查。"""

    def __init__(self, buf, base=0):
        self.b = buf
        self.base = base

    def u8(self, p): return self.b[p]
    def i32(self, p): return struct.unpack_from("<i", self.b, p)[0]
    def u32(self, p): return struct.unpack_from("<I", self.b, p)[0]
    def i64(self, p): return struct.unpack_from("<q", self.b, p)[0]
    def u16(self, p): return struct.unpack_from("<H", self.b, p)[0]

    def root(self):
        return self.base + self.u32(self.base)

    def field(self, tab, idx):
        """回傳欄位在 buffer 裡的位置，沒設就 None。"""
        vt = tab - self.i32(tab)
        vsize = self.u16(vt)
        o = 4 + idx * 2
        if o >= vsize:
            return None
        off = self.u16(vt + o)
        return tab + off if off else None

    def table(self, tab, idx):
        p = self.field(tab, idx)
        return None if p is None else p + self.u32(p)

    def vector(self, tab, idx):
        p = self.field(tab, idx)
        if p is None:
            return None, 0
        v = p + self.u32(p)
        return v + 4, self.u32(v)

    def string(self, tab, idx):
        p = self.field(tab, idx)
        if p is None:
            return None
        s = p + self.u32(p)
        n = self.u32(s)
        return self.b[s + 4:s + 4 + n].decode()


def read_column(src, want):
    tail = src.read(src.size - 10, 10)
    assert tail[-6:] == b"ARROW1", tail
    flen = struct.unpack("<i", tail[:4])[0]
    footer = src.read(src.size - 10 - flen, flen)
    fb = FB(footer)
    root = fb.root()
    schema = fb.table(root, 1)
    fields, nf = fb.vector(schema, 1)
    names = []
    for i in range(nf):
        t = fields + 4 * i
        names.append(fb.string(t + fb.u32(t), 0))
    col = names.index(want)
    blocks, nb = fb.vector(root, 3)
    assert nb == 1, nb
    boff, mlen, blen = fb.i64(blocks), fb.i32(blocks + 8), fb.i64(blocks + 16)
    meta = src.read(boff, mlen)
    assert meta[:4] == b"\xff\xff\xff\xff"
    msg = FB(meta, 8)
    mroot = msg.root()
    rb = msg.table(mroot, 2)
    nodes, nn = msg.vector(rb, 1)
    bufs, nbuf = msg.vector(rb, 2)
    comp = msg.table(rb, 3)
    codec = msg.u8(msg.field(comp, 0)) if comp is not None and msg.field(comp, 0) is not None else (0 if comp is not None else None)
    assert nn == nf and nbuf == 2 * nf, (nn, nbuf, nf)
    body = boff + mlen

    def buf(i):
        o, n = msg.i64(bufs + 16 * i), msg.i64(bufs + 16 * i + 8)
        raw = src.read(body + o, n)
        if codec is None:
            return raw
        ulen = struct.unpack_from("<q", raw)[0]
        if ulen == -1:
            return raw[8:]
        if codec == 1:
            import pyarrow
            out = pyarrow.decompress(raw[8:], decompressed_size=ulen, codec="zstd", asbytes=True)
            assert len(out) == ulen
            return out
        assert codec == 0, f"codec {codec}"
        out = lz4.frame.decompress(raw[8:])
        assert len(out) == ulen
        return out

    def floats(i):
        rows = msg.i64(nodes + 16 * i)
        nulls = msg.i64(nodes + 16 * i + 8)
        data = buf(2 * i + 1)
        vals = list(struct.unpack_from(f"<{rows}d", data)) if want_type[i] == "d" else list(struct.unpack_from(f"<{rows}q", data))
        if nulls:
            valid = buf(2 * i)
            vals = [v if valid[k >> 3] >> (k & 7) & 1 else None for k, v in enumerate(vals)]
        return vals

    # 欄型別：第 0 欄 date 是 timestamp(int64)，其餘 double。用 Field.type_type 確認（Timestamp=10, FloatingPoint=3）。
    want_type = {}
    unit = None
    for i in (0, col):
        t = fields + 4 * i
        ftab = t + fb.u32(t)
        tt = fb.u8(fb.field(ftab, 2))
        want_type[i] = "q" if tt == 10 else "d"
        if tt == 10:
            ts = fb.table(ftab, 3)
            up = fb.field(ts, 0)
            unit = fb.u16(up) if up is not None else 0
    assert want_type[0] == "q" and want_type[col] == "d", want_type
    scale = {0: 1, 1: 10**3, 2: 10**6, 3: 10**9}[unit]
    dates = [x * (10**9 // scale) for x in floats(0)]
    vals = floats(col)
    return names, dates, vals, src.fetched, flen, mlen


if __name__ == "__main__":
    path, want = sys.argv[1], sys.argv[2]
    src = Src(path)
    names, dates, vals, fetched, flen, mlen = read_column(src, want)
    import datetime as dt
    d = [dt.datetime.utcfromtimestamp(x / 1e9).date() for x in dates]
    print(f"欄數 {len(names)}，列數 {len(vals)}，footer {flen} B，batch meta {mlen} B，實際抓 {fetched} B（檔案 {src.size} B）")
    print("最後 3 筆", list(zip(d[-3:], vals[-3:])))
    print("第一筆", d[0], vals[0], " 非空筆數", sum(v is not None for v in vals))
