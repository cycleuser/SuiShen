#!/usr/bin/env python3
"""Build the exam-paper ZIM collections the shelf can read.

    python3 scripts/build_exams_zim.py --fetch --out ~/Documents/重点文献
    python3 scripts/build_exams_zim.py --cet DIR --ky DIR --pol DIR --out DIR
    python3 scripts/build_exams_zim.py --check ~/Documents/重点文献/大学英语四六级真题.zim

The phone does not parse PDFs (and should not: a 3 GB scan corpus in a pocket is
not a feature), so the papers are turned into text here, one HTML entry per paper,
and packed into ordinary ZIM archives.  scripts/build_library.py then extracts
them like any other collection.

Sources are public repositories that collect the papers themselves; the script
only tidies them.  Each collection keeps the year in the entry's folder name so
that the shelf shows `year + collection` instead of an author:

    2023_CET4/2023年6月大学英语四级真题（第2套）.html
    2024_考研英语（一）/2024年考研英语（一）真题.html

Text layers come first.  A paper is taken from a PDF with a real text layer, else
from a Word copy, and only then OCR'd (English only; the Chinese instructions in
those scans come out as noise, which the title warns about).  Every source used
here is checked by --check before it reaches the phone.
"""
from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import hashlib
import html
import os
import re
import shutil
import subprocess
import sys
import tempfile
from collections import Counter
from dataclasses import dataclass, field
from pathlib import Path

try:
    import pymupdf
except ImportError:  # pragma: no cover - the message is the point
    sys.exit("pymupdf is missing: pip install pymupdf")

try:
    from libzim.writer import Creator, Hint, Item, StringProvider
except ImportError:  # pragma: no cover
    sys.exit("libzim is missing: pip install libzim")

import markdown as mdlib

pymupdf.TOOLS.mupdf_display_errors(False)


SOURCES = {
    # key: (url, sparse patterns or None, cache subdir)
    "cet": (
        "https://github.com/0609x/CET46-Resources",
        [
            "/四级真题/*/真题PDF/*",
            "/四级真题/*/真题Word/*",
            "/四级真题/*/答案解析/*",
            "/六级真题/*/真题PDF/*",
            "/六级真题/*/真题Word/*",
            "/六级真题/*/答案解析/*",
        ],
        "cet",
    ),
    "cet-docx": ("https://github.com/DieDiDi/CET4-6-past-exam-paper",
                 ["/四六级历年真题汇总/**/*.docx"], "cet-docx"),
    "kaoyan": ("https://github.com/Fantasia1999/kaoyanzhenti", None, "kaoyan"),
    "politics": ("https://github.com/TsekaLuk/Kaoyan-Politics-Papers", None, "politics"),
    "politics-topic": ("https://github.com/xyzxyq/kaoyanzhengzhi",
                       ["/*/*.md"], "politics-topic"),
}


# --------------------------------------------------------------------------- #
# text cleaning
# --------------------------------------------------------------------------- #

PAGE_FURNITURE = re.compile(
    r"^(?:[-–—·\s]*\d{1,4}[-–—·\s]*|第\s*\d+\s*页(?:\s*共\s*\d+\s*页)?|"
    r"共\s*\d+\s*页|英语[（(][一二][)）]试题|绝密★启用前|"
    r"\d{4}\s*年全国硕士研究生招生考试|"
    r"\d{4}\s*年\s*\d{1,2}\s*月大学英语[四六]级考试真题.*)$"
)

HEADING = re.compile(
    r"^(?:Part\s+[IVXLCⅠⅡⅢⅣⅤ]+(?:\s+.*)?|Section\s+[A-CⅠⅡⅢⅣⅤIVX]+(?:\s+.*)?|"
    r"Use\s+of\s+English|Writing|Listening\s+Comprehension|Reading\s+Comprehension|"
    r"Translation|Text\s+\d+|Passage\s+(?:One|Two|Three|Four)|"
    r"[一二三四五]、[^\n]{2,20})$"
)

ITEM = re.compile(r"^\s*(\d{1,3})\s*[.．、]\s*")
OPTION = re.compile(r"^\s*([A-D])\s*[)）.．]\s*")
OPTION_WITH_NUMBER = re.compile(r"^\s*(\d{1,3})\s*[.．]\s*([A-D])\s*[)）.．]\s*")

PARA_START = re.compile(
    r"^(?:Directions\s*[:：]|Questions?\s+\d+\s+(?:and|to)\s+\d+\s+are\s+based|"
    r"Passage\s+(?:One|Two|Three|Four)|Text\s+\d+|Part\s+[IVXLC]|Section\s+[A-C])",
    re.IGNORECASE,
)

CN_NUM = {"一": "1", "二": "2", "三": "3", "四": "4", "五": "5",
          "六": "6", "七": "7", "八": "8", "九": "9", "十": "10"}


def squash(line: str) -> str:
    """PDF text arrives with the justification baked in as runs of spaces."""
    line = line.replace("\u00a0", " ").replace("\u3000", " ")
    line = re.sub(r"[ \t]{2,}", " ", line)
    return line.strip()


def is_chinese(text: str) -> bool:
    han = sum(1 for ch in text if "\u4e00" <= ch <= "\u9fff")
    return han * 3 > len(text)


def join_lines(lines: list[str]) -> str:
    out = ""
    for line in lines:
        if not out:
            out = line
        elif out.endswith(("-", "\u2014")) and not out.endswith("--"):
            out = out[:-1] + line          # a word split across a line break
        elif is_chinese(out) or is_chinese(line):
            out += line                     # Chinese typesetting has no space
        else:
            out += " " + line
    return re.sub(r"\s{2,}", " ", out).strip()


def space_item_option(line: str) -> str:
    return re.sub(r"^(\s*\d{1,3}\s*[.．])\s*([A-D]\s*[)）.．])", r"\1 \2", line)


def mark_blank(line: str) -> str:
    """`... and 1` at a line end is a cloze blank, not a sentence number."""
    bare = line.strip()
    if re.fullmatch(r"(?:[1-9]|1\d|20)", bare) and not ITEM.match(bare):
        return f"__{bare}__"
    m = re.search(r"(?<=\s)((?:[1-9]|1\d|20))$", line)
    if m and not ITEM.match(line.strip()):
        return line[: m.start(1) - 1].rstrip() + f" __{m.group(1)}__"
    return line


def drop_furniture(pages: list[list[str]]) -> list[str]:
    """Removes page numbers and the header repeated on every page."""
    norm = lambda s: re.sub(r"\d+", "#", s)
    counts: Counter[str] = Counter()
    for page in pages:
        for line in set(norm(l) for l in page if l):
            counts[line] += 1
    pages_n = max(1, len(pages))
    repeated = {
        line for line, n in counts.items()
        if n >= max(3, pages_n * 0.6) and len(line) < 70
    }

    out: list[str] = []
    for page in pages:
        lines = [l for l in page if l]
        for edge in (lines[:2], lines[-2:]):
            for line in list(edge):
                if PAGE_FURNITURE.match(line):
                    lines.remove(line)
        for line in lines:
            if PAGE_FURNITURE.match(line) or norm(line) in repeated:
                continue
            out.append(line)
    return out


def reorder_options(lines: list[str]) -> list[str]:
    """A two-column PDF prints A, C, B, D; put each question's options back in order."""
    out: list[str] = []
    run: list[tuple[int | None, str, str]] = []

    def flush() -> None:
        nonlocal run
        if not run:
            return
        groups: dict[int | None, list[tuple[str, str]]] = {}
        order: list[int | None] = []
        for q, letter, line in run:
            if q not in groups:
                groups[q] = []
                order.append(q)
            groups[q].append((letter, line))
        for q in order:
            opts = groups[q]
            letters = {l for l, _ in opts}
            if q is not None and len(letters) == 4 and letters == set("ABCD"):
                out.extend(line for _, line in sorted(opts))
            else:
                out.extend(line for _, line in opts)
        run = []

    last_q: int | None = None
    for line in lines:
        m = OPTION_WITH_NUMBER.match(line)
        if m:
            q = int(m.group(1))
            if run and last_q is not None and q != last_q:
                flush()
            last_q = q
            run.append((q, m.group(2), line))
            continue
        m = OPTION.match(line)
        if m:
            run.append((last_q, m.group(1), line))
            continue
        if run:
            flush()
            last_q = None
        out.append(line)
    flush()
    return out


def to_markdown(lines: list[str]) -> str:
    # Word documents pad headings with tabs and justification spaces.
    lines = [squash(l) for l in lines]
    lines = reorder_options([mark_blank(space_item_option(l)) for l in lines])
    blocks: list[str] = []
    buf: list[str] = []

    def flush() -> None:
        if buf:
            blocks.append(join_lines(buf))
            buf.clear()

    for line in lines:
        if HEADING.match(line) and len(line) < 60:
            flush()
            blocks.append("## " + line)
        elif ITEM.match(line) or OPTION.match(line) or OPTION_WITH_NUMBER.match(line):
            flush()
            blocks.append(line)
        elif PARA_START.match(line):
            flush()
            buf.append(line)
        else:
            buf.append(line)
    flush()

    # "Part I" and "Writing" arrive as two blocks (sometimes two headings);
    # on the shelf they should read as one line.
    merged: list[str] = []
    for block in blocks:
        if merged and merged[-1].startswith("## "):
            prev = merged[-1][3:]
            cur = block[3:] if block.startswith("## ") else block
            if re.fullmatch(r"(?:Part|Section)\s+[IVXLCⅠⅡⅢⅣⅤA-C]+", prev) \
                    and len(cur) < 40 and not ITEM.match(cur):
                merged[-1] = "## " + prev + " " + cur
                continue
        merged.append(block)
    return "\n\n".join(merged)


# --------------------------------------------------------------------------- #
# sources -> text
# --------------------------------------------------------------------------- #

def pdf_pages(path: Path) -> list[list[str]]:
    doc = pymupdf.open(path)
    return [[squash(l) for l in page.get_text("text").split("\n")] for page in doc]


def pdf_chars(path: Path) -> int:
    try:
        return sum(len("".join(page)) for page in pdf_pages(path))
    except Exception:
        return 0


def word_lines(path: Path) -> list[str]:
    if path.suffix.lower() == ".docx":
        try:
            import docx
        except ImportError:
            return []
        return [p.text for p in docx.Document(str(path)).paragraphs]
    try:  # legacy .doc and .rtf: macOS ships a converter
        out = subprocess.run(["textutil", "-convert", "txt", "-stdout", str(path)],
                             capture_output=True, timeout=120)
        return out.stdout.decode("utf-8", "replace").split("\n")
    except Exception:
        return []


def ocr_pages(path: Path, cache: Path) -> list[str]:
    """Last resort: English OCR.  Chinese headings in a scan do not survive it."""
    key = hashlib.sha1(f"{path}:{path.stat().st_mtime}".encode()).hexdigest()[:16]
    cached = cache / f"{key}.txt"
    if cached.is_file():
        return cached.read_text(encoding="utf-8").split("\n\f\n")
    pages = []
    doc = pymupdf.open(path)
    for page in doc:
        png = page.get_pixmap(dpi=220).tobytes("png")
        out = subprocess.run(["tesseract", "stdin", "stdout", "-l", "eng", "--psm", "3"],
                             input=png, capture_output=True)
        pages.append(out.stdout.decode("utf-8", "replace"))
    cache.mkdir(parents=True, exist_ok=True)
    cached.write_text("\n\f\n".join(pages), encoding="utf-8")
    return pages


#: The 考研政治 classification files are somebody else's keyword scraper, and they
#: say so in the text: the path it walked, the score threshold it applied, the
#: keywords that made it keep a question. A reader wants questions and answers,
#: not a crawl log, so the notes are dropped on the way in.
SCRAPER_NOTE = re.compile(r"^(来源汇总|共检出\s*\d+\s*题|命中[：:]|关键词[：:]|规则阈值)")
SCORE_TAG = re.compile(r"（score\s*[=≥]\s*\d+）")


def scrub_scraper_notes(lines: list[str]) -> list[str]:
    out = []
    for line in lines:
        # The notes are markdown list items ("- 命中：…") and headings, so the
        # marker has to be found after the bullet, not at column zero.
        if SCRAPER_NOTE.match(line.strip().lstrip("#*->•· \t")):
            continue
        out.append(SCORE_TAG.sub("", line))
    return out


def lines_for(path: Path, ocr_cache: Path | None = None) -> tuple[list[str], bool]:
    """(lines, used_ocr).  Uses a text layer when there is one."""
    suffix = path.suffix.lower()
    if suffix == ".md":
        raw = path.read_text(encoding="utf-8", errors="replace").split("\n")
        return scrub_scraper_notes(raw), False
    if suffix in (".docx", ".doc", ".rtf"):
        return word_lines(path), False
    pages = pdf_pages(path)
    flat = [[l for l in p if l] for p in pages]
    if sum(len("".join(p)) for p in flat) > 500:
        return drop_furniture(flat), False
    if ocr_cache is None or shutil.which("tesseract") is None:
        return [], False
    pages = [[squash(x) for x in page.split("\n")] for page in ocr_pages(path, ocr_cache)]
    return drop_furniture(pages), True


# --------------------------------------------------------------------------- #
# catalogues
# --------------------------------------------------------------------------- #

@dataclass
class Paper:
    folder: str
    title: str
    path: Path
    ocr: bool = False
    note: str = ""


def year_month(folder: str) -> tuple[str, str]:
    m = re.match(r"(\d{4})[.\-年](\d{1,2})", folder)
    if m:
        return m.group(1), str(int(m.group(2)))
    m = re.match(r"(\d{4})", folder)
    return (m.group(1), "") if m else ("", "")


def set_number(name: str) -> str | None:
    m = re.search(r"第\s*(\d{1,2}|[一二三四五六七八九十])\s*套", name)
    if m:
        return CN_NUM.get(m.group(1), m.group(1))
    m = re.search(r"卷\s*([一二三四五六七八九十])", name)
    if m:
        return CN_NUM.get(m.group(1), m.group(1))
    m = re.search(r"[（(]\s*(\d|[一二三四五六七八九十])\s*[）)]\s*$", name)
    if m:
        return CN_NUM.get(m.group(1), m.group(1))
    m = re.search(r"[_\-](\d{1,2})(?:\.[A-Za-z]+)?$", name)
    if m:
        return m.group(1)
    return None


def cet_rows(root: Path, docx_root: Path | None = None) -> list[Paper]:
    """One entry per paper; picks the best text source and drops duplicates."""
    groups: dict[tuple, list[tuple[int, Path]]] = {}
    for level_dir, short in (("四级真题", "CET4"), ("六级真题", "CET6")):
        base = root / level_dir
        if not base.is_dir():
            continue
        for folder in sorted(base.iterdir()):
            if not folder.is_dir():
                continue
            year, month = year_month(folder.name)
            if not year:
                continue
            for sub, kind in (("真题PDF", "paper"), ("真题Word", "paper"),
                              ("答案解析", "answer")):
                subdir = folder / sub
                if not subdir.is_dir():
                    continue
                order = 0
                for f in sorted(subdir.iterdir()):
                    if f.suffix.lower() not in (".pdf", ".docx", ".doc", ".rtf"):
                        continue
                    order += 1
                    no = set_number(f.stem) or f"#{order}"
                    groups.setdefault((short, year, month, kind, no), []).append((0, f))

    # A second repository fills a few holes with Word files (2015–2017, 2023.03).
    if docx_root is not None and docx_root.is_dir():
        for f in docx_root.rglob("*.docx"):
            m = re.search(r"(\d{4})[.年](\d{1,2})", str(f.parent))
            if not m:
                continue
            year, month = m.group(1), str(int(m.group(2)))
            short = "CET6" if "六级" in f.name else ("CET4" if "四级" in f.name else None)
            if not short:
                continue
            no = set_number(f.stem) or "?"
            groups.setdefault((short, year, month, "paper", no), []).append((1, f))

    out: list[Paper] = []
    for (short, year, month, kind, no), candidates in sorted(groups.items()):
        best: tuple[int, Path] | None = None
        for score, path in candidates:
            if path.suffix.lower() == ".pdf":
                score = 3 if pdf_chars(path) > 500 else 0
            else:
                score = 2
            if best is None or score > best[0]:
                best = (score, path)
        if best is None:
            continue
        if best[0] == 0:
            # A scanned answer key is not worth an OCR pass: the paper itself is
            # the part you practise from.
            if kind == "answer" or not shutil.which("tesseract"):
                continue
        label = "大学英语四级" if short == "CET4" else "大学英语六级"
        stem = f"{year}年{month}月{label}真题" if month else f"{year}年{label}真题"
        suffix = "（答案与解析）" if kind == "answer" else ""
        title = f"{stem}（第{no}套）{suffix}" if not str(no).startswith("#") else f"{stem}{suffix}"
        out.append(Paper(f"{year}_{short}", title, best[1], ocr=best[0] == 0))
    return out


def kaoyan_rows(root: Path) -> list[Paper]:
    out = []
    for paper_dir, label in (("英语一", "英语（一）"), ("英语二", "英语（二）")):
        base = root / "公共课" / "英语真题" / paper_dir
        if not base.is_dir():
            continue
        for pdf in sorted(base.glob("*.pdf")):
            m = re.search(r"(19|20)\d{2}", pdf.stem)
            if not m:
                continue                      # bundled multi-year files
            year = m.group(0)
            out.append(Paper(f"{year}_考研{label}", f"{year}年考研{label}真题", pdf))
    return out


def politics_rows(root: Path) -> list[Paper]:
    out = []
    for md in sorted(root.glob("solutions/*/*.md")):
        m = re.search(r"(19|20)\d{2}", md.stem)
        if m:
            year = m.group(0)
            out.append(Paper(f"{year}_考研政治", f"{year}年考研政治真题（含答案与解析）", md))
    return out


def politics_topic_rows(root: Path) -> list[Paper]:
    out = []
    for md in sorted(root.glob("*/*.md")):
        m = re.match(r"(\d{4})_", md.name)
        if not m:
            continue
        year = m.group(1)
        topic = md.stem.split("_")[-1]
        out.append(Paper(f"{year}_考研政治分类", f"{year}年考研政治·{topic}真题汇总", md))
    return out


# --------------------------------------------------------------------------- #
# rendering and packing
# --------------------------------------------------------------------------- #

CSS = """
body{font-family:-apple-system,'Noto Serif CJK SC','Songti SC',serif;max-width:46em;
margin:1em auto;padding:0 1.1em 3em;line-height:1.7;color:#1a1a1a;background:#fff;
word-wrap:break-word}
h1{font-size:1.35em;line-height:1.35;margin:.6em 0 .8em}
h2{font-size:1.08em;line-height:1.4;margin:1.4em 0 .5em;padding-bottom:.2em;
border-bottom:1px solid #e3e3e3}
p{margin:.55em 0}
.note{color:#666;font-size:.9em;border-left:3px solid #ddd;padding-left:.7em}
.nav{border-bottom:1px solid #ddd;margin-bottom:1em;padding:.4em 0;font-size:.9em;color:#666}
.idx a{display:block;padding:.18em 0;text-decoration:none;color:#0645ad}
.idx h2{margin-top:1.2em}
"""

PAGE = """<!DOCTYPE html>
<html lang="zh"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>{title}</title><style>{css}</style></head>
<body><div class="nav"><a href="index.html">☰ 目录</a></div>
<h1>{title}</h1>
{note}
{body}
</body></html>"""

OCR_NOTE = ('<p class="note">这一份原件是扫描件，正文由 OCR 整理，'
            '中文说明可能有误，英文题目与选项可用于练习。</p>')


class Entry(Item):
    def __init__(self, path: str, title: str, content: bytes, front: bool = False):
        super().__init__()
        self._path, self._title, self._content, self._front = path, title, content, front

    def get_path(self) -> str:
        return self._path

    def get_title(self) -> str:
        return self._title

    def get_mimetype(self) -> str:
        return "text/html"

    def get_contentprovider(self):
        return StringProvider(self._content)

    def get_hints(self):
        hints = {Hint.COMPRESS: True}
        if self._front:
            hints[Hint.FRONT_ARTICLE] = True
        return hints


def safe_name(name: str) -> str:
    name = re.sub(r'[\\/:*?"<>|]', "·", name)
    return re.sub(r"\s+", " ", name).strip()


def prime_ocr(rows: list[Paper], cache: Path, jobs: int = 6) -> None:
    """Runs the OCR pass once per paper, in parallel; render() then reads the cache."""
    pending = [p.path for p in rows if p.path.suffix.lower() == ".pdf"
               and pdf_chars(p.path) <= 500]
    if not pending:
        return
    print(f"    ocr: {len(pending)} scanned papers, {jobs} at a time")
    with concurrent.futures.ProcessPoolExecutor(max_workers=jobs) as pool:
        list(pool.map(ocr_pages, pending, [cache] * len(pending)))


def render(rows: list[Paper], ocr_cache: Path | None) -> tuple[list[Entry], list[str], int]:
    entries: list[Entry] = []
    skipped: list[str] = []
    ocr_used = 0
    seen_base: dict[str, int] = {}
    seen_text: dict[str, str] = {}
    for paper in rows:
        try:
            lines, ocr = lines_for(paper.path, ocr_cache)
            if len("".join(lines)) < 300:
                skipped.append(f"{paper.path.name}: no text")
                continue
            if paper.path.suffix.lower() == ".md":
                body = mdlib.markdown("\n".join(lines), extensions=["extra", "tables"])
            else:
                body = mdlib.markdown(to_markdown(lines), extensions=["extra", "sane_lists"])
            ocr_used += 1 if ocr else 0
            page = PAGE.format(title=html.escape(paper.title), css=CSS,
                               note=OCR_NOTE if ocr else "", body=body)
            digest = hashlib.sha1(page.encode()).hexdigest()
            if digest in seen_text:
                skipped.append(f"{paper.path.name}: same text as {seen_text[digest]}")
                continue
            seen_text[digest] = paper.path.name
            # Different files in the repositories end up with the same title, and a
            # ZIM refuses two entries on one path.  Number the repeats instead of
            # dropping them: "2019年考研政治·马原" twice means two different scans.
            base = f"{paper.folder}/{safe_name(paper.title)}"
            repeat = seen_base.get(base, 0)
            seen_base[base] = repeat + 1
            suffix = "" if repeat == 0 else f" ({repeat + 1})"
            entries.append(Entry(f"{base}{suffix}.html",
                                 paper.title + suffix, page.encode()))
        except Exception as exc:  # a broken source must not kill the collection
            skipped.append(f"{paper.path.name}: {exc}")
    return entries, skipped, ocr_used


def write_index(entries: list[Entry], title: str, desc: str) -> Entry:
    groups: dict[str, list[tuple[str, str]]] = {}
    for entry in entries:
        folder = entry.get_path().split("/")[0]
        groups.setdefault(folder, []).append((entry.get_path(), entry.get_title()))
    lines = [f"<h1>{html.escape(title)}</h1>", f"<p>{html.escape(desc)}</p>", '<div class="idx">']
    for folder in sorted(groups, reverse=True):
        lines.append(f"<h2>{html.escape(folder)}</h2>")
        for path, paper in sorted(groups[folder], key=lambda x: x[1]):
            lines.append(f'<a href="{html.escape(path)}">{html.escape(paper)}</a>')
    lines.append("</div>")
    return Entry("index.html", title,
                 PAGE.format(title=html.escape(title), css=CSS, note="",
                             body="\n".join(lines)).encode(), front=True)


def pack(entries: list[Entry], out: Path, name: str, title: str, desc: str) -> None:
    if out.exists():
        out.unlink()
    creator = Creator(out)
    # Full-text index inside the ZIM as well: the phone searches its own SQLite
    # export, but the file should stay useful in Kiwix and libzim readers.
    creator.config_indexing(True, "zho")
    creator.config_verbose(False)
    # add_metadata and add_item are only legal between start() and finish(), and
    # the context manager is what does that bookkeeping.
    with creator as c:
        c.set_mainpath("index.html")
        c.add_metadata("Title", title)
        c.add_metadata("Language", "zho")
        c.add_metadata("Date", datetime.date.today().isoformat())
        c.add_metadata("Creator", "SuiShen scripts/build_exams_zim.py")
        c.add_metadata("Publisher", "SuiShen")
        c.add_metadata("Description", desc)
        c.add_metadata("Name", name)
        for entry in entries:
            c.add_item(entry)


# --------------------------------------------------------------------------- #
# fetching
# --------------------------------------------------------------------------- #

def fetch(cache: Path) -> None:
    cache.mkdir(parents=True, exist_ok=True)
    for key, (url, sparse, sub) in SOURCES.items():
        dest = cache / sub
        if dest.is_dir():
            print(f"  {key}: already in {dest}")
            continue
        print(f"  {key}: {url}")
        cmd = ["git", "clone", "--depth", "1"]
        if sparse:
            cmd += ["--filter=blob:none", "--sparse"]
        cmd += [url, str(dest)]
        subprocess.run(cmd, check=True)
        if sparse:
            subprocess.run(["git", "-C", str(dest), "sparse-checkout", "set",
                            "--no-cone", *sparse], check=True)


# --------------------------------------------------------------------------- #
# main
# --------------------------------------------------------------------------- #

COLLECTIONS = [
    ("大学英语四六级真题", "大学英语四六级真题",
     "CET-4 / CET-6 past papers 2013–2026, with the published answer analyses.",
     ["cet"]),
    ("考研英语真题", "考研英语真题",
     "Postgraduate entrance exam English (papers I and II), 1998–2026.",
     ["kaoyan"]),
    ("考研政治真题", "考研政治真题",
     "Postgraduate entrance exam politics: full papers 2021–2024 and the "
     "topic-by-topic collection 1994–2025.",
     ["politics", "politics-topic"]),
]


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__,
                                 formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--cet", type=Path, help="CET46-Resources checkout")
    ap.add_argument("--cet-docx", type=Path, help="CET4-6-past-exam-paper checkout")
    ap.add_argument("--ky", type=Path, help="kaoyanzhenti checkout")
    ap.add_argument("--pol", type=Path, help="Kaoyan-Politics-Papers checkout")
    ap.add_argument("--pol-topic", type=Path, help="kaoyanzhengzhi checkout")
    ap.add_argument("--fetch", action="store_true", help="clone the sources first")
    ap.add_argument("--cache", type=Path, default=Path("build/exams-src"))
    ap.add_argument("--out", type=Path, default=Path.home() / "Documents" / "重点文献")
    ap.add_argument("--no-ocr", action="store_true", help="skip papers without a text layer")
    ap.add_argument("--check", type=Path, help="report what a built ZIM contains")
    args = ap.parse_args()

    if args.check:
        from libzim.reader import Archive
        archive = Archive(str(args.check))
        print(f"{args.check.name}: {archive.all_entry_count} entries")
        def meta(key: str) -> str:
            raw = archive.get_metadata(key)
            return raw.decode("utf-8", "replace") if isinstance(raw, (bytes, bytearray)) else str(raw)

        print("  title:", meta("Title"))
        print("  description:", meta("Description"))
        shown = 0
        for i in range(archive.all_entry_count):
            entry = archive._get_entry_by_id(i)
            if entry.is_redirect or entry.path == "index.html":
                continue
            item = entry.get_item()
            text = re.sub(r"<[^>]+>", " ", bytes(item.content).decode("utf-8", "replace"))
            text = re.sub(r"\s+", " ", text)
            print(f"  {entry.path}  ({len(text)} chars)")
            shown += 1
            if shown >= 8:
                break
        return 0

    if args.fetch:
        fetch(args.cache)

    roots = {
        "cet": args.cet or args.cache / "cet",
        "kaoyan": args.ky or args.cache / "kaoyan",
        "politics": args.pol or args.cache / "politics",
        "politics-topic": args.pol_topic or args.cache / "politics-topic",
    }
    docx_root = args.cet_docx or args.cache / "cet-docx"

    ocr_cache = None if args.no_ocr else args.cache.parent / "exams-ocr"

    args.out.mkdir(parents=True, exist_ok=True)
    for name, title, desc, keys in COLLECTIONS:
        rows: list[Paper] = []
        for key in keys:
            root = roots[key]
            if not root.is_dir():
                print(f"  {key}: missing {root} (pass --fetch)")
                continue
            if key == "cet":
                rows += cet_rows(root, docx_root)
            else:
                rows += {"kaoyan": kaoyan_rows, "politics": politics_rows,
                         "politics-topic": politics_topic_rows}[key](root)
        if not rows:
            print(f"==> {name}: no sources, skipped")
            continue
        if ocr_cache is not None:
            prime_ocr(rows, ocr_cache)
        entries, skipped, ocr_used = render(rows, ocr_cache)
        index = write_index(entries, title, desc)
        target = args.out / f"{name}.zim"
        pack(entries + [index], target, name, title, desc)
        size = target.stat().st_size / 1e6
        print(f"==> {target.name}: {len(entries)} papers "
              f"({ocr_used} via OCR), {size:.1f} MB")
        for line in skipped[:6]:
            print(f"    skipped {line}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
