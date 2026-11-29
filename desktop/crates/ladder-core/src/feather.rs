//! 從 Arrow IPC 檔（FinLab 的 `.feather`）只讀兩欄：第一欄日期與指定的一欄。
//!
//! FinLab 的檔是：1 個 record batch、ZSTD 壓縮、第一欄 `date`（timestamp）、其餘 float64。整檔 18～34 MB，
//! 這裡只讀 footer、batch 的 metadata 與兩欄的 buffer（約 0.6 MB），所以讀法要能「跳著讀」：[`ByteSource`]。
//! flatbuffers 只實作用得到的那一小塊（vtable 查欄位），對照組是 `tools\arrow_range.py`。

use std::io::Read;

use chrono::{DateTime, NaiveDate};

use crate::net::{self, NetError};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FeatherError {
    Io(String),
    Network(NetError),
    /// 伺服器沒照 Range 回 206（回了整檔或別的狀態碼）。
    NoRange(u32),
    /// 不是 Arrow IPC 檔、結構看不懂。
    Format(String),
    NoColumn(String),
    Unsupported(String),
}

impl std::fmt::Display for FeatherError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            FeatherError::Io(e) => write!(f, "讀檔失敗：{e}"),
            FeatherError::Network(e) => write!(f, "網路：{e}"),
            FeatherError::NoRange(s) => write!(f, "伺服器不支援分段讀取（HTTP {s}，要 206）"),
            FeatherError::Format(e) => write!(f, "檔案格式不對：{e}"),
            FeatherError::NoColumn(c) => write!(f, "檔案裡沒有「{c}」這一欄"),
            FeatherError::Unsupported(e) => write!(f, "不支援：{e}"),
        }
    }
}

impl std::error::Error for FeatherError {}

impl From<NetError> for FeatherError {
    fn from(e: NetError) -> Self {
        FeatherError::Network(e)
    }
}

/// 可以從任意位置讀一段的位元組來源。
pub trait ByteSource {
    fn size(&self) -> u64;
    fn read_at(&mut self, offset: u64, len: usize) -> Result<Vec<u8>, FeatherError>;
    /// 到目前為止實際讀了（下載了）多少位元組。
    fn fetched(&self) -> u64;
}

pub struct FileSource {
    file: std::fs::File,
    size: u64,
    fetched: u64,
}

impl FileSource {
    pub fn open(path: &std::path::Path) -> Result<FileSource, FeatherError> {
        let file = std::fs::File::open(path).map_err(|e| FeatherError::Io(e.to_string()))?;
        let size = file.metadata().map_err(|e| FeatherError::Io(e.to_string()))?.len();
        Ok(FileSource { file, size, fetched: 0 })
    }
}

impl ByteSource for FileSource {
    fn size(&self) -> u64 {
        self.size
    }

    fn read_at(&mut self, offset: u64, len: usize) -> Result<Vec<u8>, FeatherError> {
        use std::io::{Seek, SeekFrom};
        self.file.seek(SeekFrom::Start(offset)).map_err(|e| FeatherError::Io(e.to_string()))?;
        let mut buf = vec![0u8; len];
        self.file.read_exact(&mut buf).map_err(|e| FeatherError::Io(e.to_string()))?;
        self.fetched += len as u64;
        Ok(buf)
    }

    fn fetched(&self) -> u64 {
        self.fetched
    }
}

/// HTTP Range 讀遠端檔。開檔時用一個「最後 N bytes」的請求同時拿到檔案大小與 footer，省一次來回。
pub struct RangeSource {
    url: String,
    size: u64,
    fetched: u64,
    tail_offset: u64,
    tail: Vec<u8>,
}

const TAIL_GUESS: u64 = 256 * 1024;
const MAX_PART: u64 = 64 * 1024 * 1024;

impl RangeSource {
    pub fn open(url: &str) -> Result<RangeSource, FeatherError> {
        let (resp, range) = range_get(url, &format!("bytes=-{TAIL_GUESS}"))?;
        let (start, total) = range;
        let fetched = resp.len() as u64;
        Ok(RangeSource { url: url.to_string(), size: total, fetched, tail_offset: start, tail: resp })
    }
}

/// 回傳內容與 (起點, 檔案總長)。
fn range_get(url: &str, range: &str) -> Result<(Vec<u8>, (u64, u64)), FeatherError> {
    let resp = net::send(&net::Request::get(url).header("Range", range).max_bytes(MAX_PART))?;
    if resp.status != 206 {
        return Err(FeatherError::NoRange(resp.status));
    }
    let cr = resp.header("Content-Range").ok_or_else(|| FeatherError::Format("206 卻沒有 Content-Range".into()))?;
    let parsed = parse_content_range(cr).ok_or_else(|| FeatherError::Format(format!("Content-Range 看不懂：{cr}")))?;
    Ok((resp.body, parsed))
}

/// `bytes 100-199/1000` → (100, 1000)。
fn parse_content_range(v: &str) -> Option<(u64, u64)> {
    let rest = v.trim().strip_prefix("bytes ")?;
    let (span, total) = rest.split_once('/')?;
    let (a, _) = span.split_once('-')?;
    Some((a.trim().parse().ok()?, total.trim().parse().ok()?))
}

impl ByteSource for RangeSource {
    fn size(&self) -> u64 {
        self.size
    }

    fn read_at(&mut self, offset: u64, len: usize) -> Result<Vec<u8>, FeatherError> {
        if len == 0 {
            return Ok(Vec::new());
        }
        if offset >= self.tail_offset && offset + len as u64 <= self.tail_offset + self.tail.len() as u64 {
            let a = (offset - self.tail_offset) as usize;
            return Ok(self.tail[a..a + len].to_vec());
        }
        let (body, _) = range_get(&self.url, &format!("bytes={offset}-{}", offset + len as u64 - 1))?;
        self.fetched += body.len() as u64;
        if body.len() != len {
            return Err(FeatherError::Format(format!("要 {len} bytes 卻收到 {}", body.len())));
        }
        Ok(body)
    }

    fn fetched(&self) -> u64 {
        self.fetched
    }
}

/// 讀出來的兩欄。`values[i]` 是 null 或 NaN 時為 `None`。
#[derive(Debug, Clone, PartialEq)]
pub struct Column {
    pub names: Vec<String>,
    pub dates: Vec<NaiveDate>,
    pub values: Vec<Option<f64>>,
}

/// 最小的 flatbuffers 讀取：table 的欄位用 vtable 索引查。
struct Fb<'a> {
    b: &'a [u8],
}

impl<'a> Fb<'a> {
    fn get<const N: usize>(&self, p: usize) -> Result<[u8; N], FeatherError> {
        self.b.get(p..p + N).and_then(|s| s.try_into().ok()).ok_or_else(|| FeatherError::Format(format!("位置 {p} 超出範圍")))
    }
    fn u8(&self, p: usize) -> Result<u8, FeatherError> {
        Ok(self.get::<1>(p)?[0])
    }
    fn u16(&self, p: usize) -> Result<u16, FeatherError> {
        Ok(u16::from_le_bytes(self.get(p)?))
    }
    fn i32(&self, p: usize) -> Result<i32, FeatherError> {
        Ok(i32::from_le_bytes(self.get(p)?))
    }
    fn u32(&self, p: usize) -> Result<usize, FeatherError> {
        Ok(u32::from_le_bytes(self.get(p)?) as usize)
    }
    fn i64(&self, p: usize) -> Result<i64, FeatherError> {
        Ok(i64::from_le_bytes(self.get(p)?))
    }
    fn root(&self, base: usize) -> Result<usize, FeatherError> {
        Ok(base + self.u32(base)?)
    }
    fn field(&self, tab: usize, idx: usize) -> Result<Option<usize>, FeatherError> {
        let vt = (tab as i64 - self.i32(tab)? as i64) as usize;
        let vsize = self.u16(vt)? as usize;
        let o = 4 + idx * 2;
        if o >= vsize {
            return Ok(None);
        }
        let off = self.u16(vt + o)? as usize;
        Ok((off != 0).then_some(tab + off))
    }
    fn table(&self, tab: usize, idx: usize) -> Result<Option<usize>, FeatherError> {
        match self.field(tab, idx)? {
            Some(p) => Ok(Some(p + self.u32(p)?)),
            None => Ok(None),
        }
    }
    fn vector(&self, tab: usize, idx: usize) -> Result<(usize, usize), FeatherError> {
        match self.field(tab, idx)? {
            Some(p) => {
                let v = p + self.u32(p)?;
                Ok((v + 4, self.u32(v)?))
            }
            None => Ok((0, 0)),
        }
    }
    fn string(&self, tab: usize, idx: usize) -> Result<String, FeatherError> {
        let p = self.field(tab, idx)?.ok_or_else(|| FeatherError::Format("欄位沒有名稱".into()))?;
        let s = p + self.u32(p)?;
        let n = self.u32(s)?;
        let bytes = self.b.get(s + 4..s + 4 + n).ok_or_else(|| FeatherError::Format("名稱超出範圍".into()))?;
        Ok(String::from_utf8_lossy(bytes).into_owned())
    }
}

fn fmt_err(msg: &str) -> FeatherError {
    FeatherError::Format(msg.into())
}

/// 每列 8 bytes 的原始值，加上 validity bitmap（沒有空值時是 None）。
type RawColumn = (Vec<[u8; 8]>, Option<Vec<u8>>);

const TYPE_FLOATING_POINT: u8 = 3;
const TYPE_TIMESTAMP: u8 = 10;
const CODEC_ZSTD: u8 = 1;

pub fn read_column(src: &mut dyn ByteSource, want: &str) -> Result<Column, FeatherError> {
    let size = src.size();
    if size < 20 {
        return Err(fmt_err("檔案太小"));
    }
    let tail = src.read_at(size - 10, 10)?;
    if &tail[4..] != b"ARROW1" {
        return Err(fmt_err("結尾不是 ARROW1"));
    }
    let flen = i32::from_le_bytes(tail[..4].try_into().unwrap());
    if flen <= 0 || flen as u64 + 10 > size {
        return Err(fmt_err("footer 長度不對"));
    }
    let footer = src.read_at(size - 10 - flen as u64, flen as usize)?;
    let fb = Fb { b: &footer };
    let root = fb.root(0)?;
    let schema = fb.table(root, 1)?.ok_or_else(|| fmt_err("沒有 schema"))?;
    let (fields, nf) = fb.vector(schema, 1)?;
    let mut names = Vec::with_capacity(nf);
    let mut field_tabs = Vec::with_capacity(nf);
    for i in 0..nf {
        let t = fields + 4 * i;
        let ftab = t + fb.u32(t)?;
        names.push(fb.string(ftab, 0)?);
        field_tabs.push(ftab);
    }
    let col = names.iter().position(|n| n == want).ok_or_else(|| FeatherError::NoColumn(want.into()))?;
    let type_of = |i: usize| -> Result<u8, FeatherError> { fb.u8(fb.field(field_tabs[i], 2)?.ok_or_else(|| fmt_err("欄位沒有型別"))?) };
    if type_of(0)? != TYPE_TIMESTAMP {
        return Err(FeatherError::Unsupported("第一欄不是 timestamp".into()));
    }
    if type_of(col)? != TYPE_FLOATING_POINT {
        return Err(FeatherError::Unsupported(format!("「{want}」不是浮點數欄")));
    }
    let ts = fb.table(field_tabs[0], 3)?.ok_or_else(|| fmt_err("timestamp 沒有參數"))?;
    let unit = match fb.field(ts, 0)? {
        Some(p) => fb.u16(p)?,
        None => 0,
    };
    let ns_per_unit: i64 = match unit {
        0 => 1_000_000_000,
        1 => 1_000_000,
        2 => 1_000,
        3 => 1,
        u => return Err(fmt_err(&format!("timestamp 單位 {u}"))),
    };

    let (blocks, nb) = fb.vector(root, 3)?;
    if nb != 1 {
        return Err(FeatherError::Unsupported(format!("{nb} 個 record batch")));
    }
    let boff = fb.i64(blocks)? as u64;
    let mlen = fb.i32(blocks + 8)? as usize;
    let meta = src.read_at(boff, mlen)?;
    if meta.len() < 8 || meta[..4] != [0xff; 4] {
        return Err(fmt_err("record batch 開頭不對"));
    }
    let msg = Fb { b: &meta };
    let mroot = msg.root(8)?;
    let rb = msg.table(mroot, 2)?.ok_or_else(|| fmt_err("message 不是 record batch"))?;
    let (nodes, nn) = msg.vector(rb, 1)?;
    let (bufs, nbuf) = msg.vector(rb, 2)?;
    let compressed = match msg.table(rb, 3)? {
        None => false,
        Some(comp) => {
            let codec = match msg.field(comp, 0)? {
                Some(p) => msg.u8(p)?,
                None => 0,
            };
            if codec != CODEC_ZSTD {
                return Err(FeatherError::Unsupported(format!("壓縮格式 {codec}（只支援 ZSTD）")));
            }
            true
        }
    };
    if nn != nf || nbuf != 2 * nf {
        return Err(FeatherError::Unsupported("欄位不全是定長數值".into()));
    }
    let body = boff + mlen as u64;

    let mut read_buf = |i: usize| -> Result<Vec<u8>, FeatherError> {
        let off = msg.i64(bufs + 16 * i)? as u64;
        let len = msg.i64(bufs + 16 * i + 8)? as usize;
        if len == 0 {
            return Ok(Vec::new());
        }
        let raw = src.read_at(body + off, len)?;
        if !compressed {
            return Ok(raw);
        }
        if raw.len() < 8 {
            return Err(fmt_err("壓縮 buffer 太短"));
        }
        let ulen = i64::from_le_bytes(raw[..8].try_into().unwrap());
        if ulen == -1 {
            return Ok(raw[8..].to_vec());
        }
        let mut out = Vec::with_capacity(ulen as usize);
        let mut input = &raw[8..];
        let mut dec = ruzstd::decoding::StreamingDecoder::new(&mut input).map_err(|e| fmt_err(&format!("zstd：{e}")))?;
        dec.read_to_end(&mut out).map_err(|e| fmt_err(&format!("zstd：{e}")))?;
        if out.len() as i64 != ulen {
            return Err(fmt_err("解壓後長度不對"));
        }
        Ok(out)
    };

    let mut column = |i: usize| -> Result<RawColumn, FeatherError> {
        let rows = msg.i64(nodes + 16 * i)? as usize;
        let nulls = msg.i64(nodes + 16 * i + 8)?;
        let data = read_buf(2 * i + 1)?;
        if data.len() < rows * 8 {
            return Err(fmt_err("資料比列數短"));
        }
        let vals = data[..rows * 8].as_chunks::<8>().0.to_vec();
        let valid = if nulls > 0 { Some(read_buf(2 * i)?) } else { None };
        Ok((vals, valid))
    };
    let is_valid = |valid: &Option<Vec<u8>>, k: usize| valid.as_ref().is_none_or(|v| v.get(k >> 3).is_some_and(|b| b >> (k & 7) & 1 == 1));

    let (draw, dvalid) = column(0)?;
    let mut dates = Vec::with_capacity(draw.len());
    for (k, raw) in draw.iter().enumerate() {
        if !is_valid(&dvalid, k) {
            return Err(fmt_err("日期欄有空值"));
        }
        let ns = i64::from_le_bytes(*raw).checked_mul(ns_per_unit).ok_or_else(|| fmt_err("日期溢位"))?;
        let dt = DateTime::from_timestamp(ns.div_euclid(1_000_000_000), 0).ok_or_else(|| fmt_err("日期超出範圍"))?;
        dates.push(dt.date_naive());
    }
    let (vraw, vvalid) = column(col)?;
    let values = vraw
        .iter()
        .enumerate()
        .map(|(k, raw)| {
            let v = f64::from_le_bytes(*raw);
            (is_valid(&vvalid, k) && !v.is_nan()).then_some(v)
        })
        .collect::<Vec<_>>();
    if values.len() != dates.len() {
        return Err(fmt_err("日期與數值列數不同"));
    }
    Ok(Column { names, dates, values })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn content_range() {
        assert_eq!(parse_content_range("bytes 100-199/1000"), Some((100, 1000)));
        assert_eq!(parse_content_range("bytes */1000"), None);
        assert_eq!(parse_content_range("items 1-2/3"), None);
    }
}
