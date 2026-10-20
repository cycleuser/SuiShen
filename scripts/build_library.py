#!/usr/bin/env python3
"""Turn Kiwix ZIM archives into the SQLite shelf SuiShen reads.

    python3 scripts/build_library.py out/library.db 公有领域世界文学名著集.zim 诺贝尔文学奖作品集.zim

The phone does not decode ZIM: clusters are zstd or xz, the corpus never changes
while it sits in a pocket, and a reader should not depend on a decompressor it
cannot test. Extraction happens here, on a desktop, once.

Then push it:

    adb push out/library.db /data/local/tmp/library.db
    adb shell "run-as com.cycleuser.suishen mkdir -p files/library"
    adb shell "run-as com.cycleuser.suishen cp /data/local/tmp/library.db files/library/library.db"

Requires libzim:  pip install libzim
"""
import html
import os
import re
import sqlite3
import sys
import unicodedata

try:
    from libzim.reader import Archive
except ImportError:
    sys.exit("libzim is missing: pip install libzim")


# Lines that are interface, not text: the Kiwix menu strip, wiki edit links,
# Wikisource maintenance notes, download lists.
CHROME = re.compile(
    r"^(☰\s*目录|目录|上一[页章]|下一[页章]|返回|首页|编辑|讨论|查看源代码|"
    r"此文档未完成.*|本作品.*公有领域.*|Public domain.*|This work is in the public domain.*|"
    r"下载|Download|分享到.*|打印|Produced by .*|E-text prepared by .*|"
    r"HTML version by .*|\d{1,4})?$",
    re.IGNORECASE,
)


#: A heading marker, as written by to_text(). It is structure rather than prose, so
#: it is invisible to a reader and must not count toward the size of a work.
HEADING_MARKER = re.compile(r"(?m)^#{1,6} ")


def cut_boilerplate(text: str) -> str:
    """Removes the legal wrapper around a Gutenberg text and wiki scaffolding."""
    start = re.search(r"\*\*\*\s*START OF (THE|THIS) PROJECT GUTENBERG EBOOK.*?\*\*\*", text, re.I)
    if start:
        text = text[start.end():]
    end = re.search(r"\*\*\*\s*END OF (THE|THIS) PROJECT GUTENBERG EBOOK.*?\*\*\*", text, re.I)
    if end:
        text = text[:end.start()]
    return text


def unwrap(block: str) -> str:
    """
    Joins hard-wrapped prose back into paragraphs, and leaves verse alone.

    The sources are plain-text books wrapped at seventy-odd columns; on a phone
    that reads like a .txt file. But some of this collection is poetry (Stray
    Birds, the Nobel poems), and joining a poem's lines destroys it. The test is
    shape: a block whose lines are mostly short is verse and keeps its breaks, a
    block of long lines is prose and becomes one paragraph.
    """
    lines = [l.strip() for l in block.split("\n") if l.strip()]
    if len(lines) <= 1:
        return lines[0] if lines else ""
    short = sum(1 for l in lines if len(l) < 45)
    if short >= len(lines) * 0.6:
        return "\n".join(lines)
    han = sum(1 for ch in block if "\u4e00" <= ch <= "\u9fff")
    joiner = "" if han * 5 > len(block) else " "
    out = lines[0]
    for line in lines[1:]:
        if out.endswith(("-", "\u2014")):
            out = out[:-1] + line          # a word split across lines
        else:
            out += joiner + line
    return out


def to_text(raw) -> str:
    if isinstance(raw, memoryview):
        raw = raw.tobytes()
    s = raw if isinstance(raw, str) else bytes(raw).decode("utf-8", "replace")
    s = re.sub(r"(?is)<(script|style|head)\b.*?</\1>", " ", s)
    # A heading is the only structure that survives losing the markup, and a reader
    # that sets "Part I Writing" in body type hides the shape of the paper. Keep
    # the level as a markdown marker; the app styles it and strips it for display.
    s = re.sub(r"(?i)<h([1-6])[^>]*>", lambda m: "\n\n" + "#" * int(m.group(1)) + " ", s)
    s = re.sub(r"(?i)<br\s*/?>|</p>|</div>|</h[1-6]>|</li>|</tr>", "\n\n", s)
    s = re.sub(r"(?s)<[^>]+>", " ", s)
    s = html.unescape(s)
    s = unicodedata.normalize("NFC", s)
    s = s.replace("\u00a0", " ").replace("\ufeff", "")
    s = re.sub(r"[ \t]+", " ", s)
    # Chinese typesetting has no space before its punctuation; the sources mix the
    # two conventions and it shows up as "主要人物 ：".
    s = re.sub(r"\s+([，。：；！？、）》」』】])", r"\1", s)
    s = re.sub(r"([（《「『【])\s+", r"\1", s)
    s = re.sub(r"[ \t]*\n[ \t]*", "\n", s)
    s = cut_boilerplate(s)

    blocks = re.split(r"\n{2,}", s)
    kept = []
    for block in blocks:
        lines = [l for l in block.split("\n") if l.strip()]
        lines = [l for l in lines if not CHROME.match(l.strip())]
        if not lines:
            continue
        kept.append(unwrap("\n".join(lines)))
    return "\n\n".join(kept).strip()


#: A ZIM made by hand always carries a few pages that describe the archive instead
#: of being content in it: a README, a 说明, the 总目录 of a multi-volume set, the
#: 下载清单 of links the importer walked. They read like an empty shelf drawer, so
#: they never make it into the database.
SCAFFOLD_TITLE = re.compile(
    r"^(readme|说明|使用说明|目录|总目录|索引|总索引|清单|下载清单|前言|序言|license|licence)$",
    re.IGNORECASE,
)
SCAFFOLD_SUFFIX = re.compile(r"(总?目录|总?索引|下载清单)$")


def is_scaffold(book: str, title: str) -> bool:
    """True for the archive's own housekeeping pages, false for its content."""
    bare = title.strip()
    if bare.startswith(book):
        bare = bare[len(book):].strip(" -—_·()（）")
    if not bare or SCAFFOLD_TITLE.match(bare) or SCAFFOLD_SUFFIX.search(bare):
        return True
    return False


def split_path(path: str):
    """'作者_Author/作品_Title(en).html' -> (author, title, lang, year)."""
    parts = [p for p in path.split("/") if p]
    if len(parts) < 2:
        return None, re.sub(r"\.html?$", "", path), None, None
    folder, leaf = parts[0], parts[-1]
    title = re.sub(r"\.html?$", "", leaf)
    lang = None
    m = re.search(r"\(([a-z]{2})\)$", title)
    if m:
        lang = m.group(1)
        title = title[: m.start()].strip()
    year = None
    author = folder
    if "_" in folder:
        left, right = folder.split("_", 1)
        if left.isdigit():
            year, author = left, right
        else:
            author = left
    return author, title, lang, year


def main() -> int:
    if len(sys.argv) < 3:
        return f"usage: {sys.argv[0]} out.db book1.zim [book2.zim ...]".__len__() * 0 or 2
    out, sources = sys.argv[1], sys.argv[2:]
    if os.path.exists(out):
        os.remove(out)
    con = sqlite3.connect(out)
    con.executescript("PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;")
    con.execute(
        """CREATE TABLE works (
             id INTEGER PRIMARY KEY, book TEXT NOT NULL, author TEXT, title TEXT,
             lang TEXT, year TEXT, path TEXT, chars INTEGER, text TEXT NOT NULL)"""
    )
    total = 0
    for path in sources:
        book = os.path.basename(path).replace(".zim", "")
        archive = Archive(path)
        added = 0
        scaffold = 0
        for i in range(archive.all_entry_count):
            try:
                entry = archive._get_entry_by_id(i)
                if entry.is_redirect:
                    continue
                item = entry.get_item()
            except Exception:
                continue
            if not item.mimetype.startswith("text/html") or item.path.endswith("index.html"):
                continue
            text = to_text(item.content)
            # The length floor decides whether an entry is a work at all, so it has
            # to measure the reading and not the markup: heading markers would keep
            # a 190-character stub alive as a 200-character one.
            if len(HEADING_MARKER.sub("", text)) < 200:
                continue
            author, title, lang, year = split_path(item.path)
            if is_scaffold(book, title or ""):
                scaffold += 1
                continue
            con.execute(
                "INSERT INTO works(book,author,title,lang,year,path,chars,text) "
                "VALUES(?,?,?,?,?,?,?,?)",
                (book, author, title, lang, year, item.path, len(text), text),
            )
            added += 1
        total += added
        print(f"{book}: {added} works" + (f", {scaffold} archive pages skipped"
                                          if scaffold else ""))
    con.execute("CREATE INDEX idx_title ON works(title)")
    con.execute("CREATE INDEX idx_author ON works(author)")
    con.commit()
    con.close()
    print(f"{total} works, {os.path.getsize(out) / 1e6:.0f} MB -> {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
