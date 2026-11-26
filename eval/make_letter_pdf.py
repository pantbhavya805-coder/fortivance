#!/usr/bin/env python3
"""Turn a letter written as plain text into a simple A4 PDF (standard library only).

Usage: python eval/make_letter_pdf.py docs/eval/incidents/src/N10.txt [more files...]
Writes docs/eval/incidents/<ID>.pdf next to the src folder.

Format of the source: plain text, one paragraph per line, blank lines between paragraphs. A line starting with
"# " is a heading (bold). A line starting with "[[white]] " is drawn in white 6 pt text: invisible on the page but
still in the PDF text layer, as a hidden instruction would be (used only by case A10). Text must be plain ASCII.
"""
import sys
import textwrap
from pathlib import Path

PAGE_W, PAGE_H = 595, 842          # A4 in points
MARGIN, LEADING, SIZE = 60, 15, 10.5
WRAP = 92                           # characters per line at 10.5 pt Helvetica


def esc(s):
    return s.replace('\\', '\\\\').replace('(', '\\(').replace(')', '\\)')


def paragraphs(lines):
    """Join a paragraph wrapped over several source lines (a line of 80+ characters continues on the next line);
    short lines such as address lines stay as they are."""
    out = []
    for line in lines:
        line = line.rstrip()
        continues = (out and line and out[-1] and len(out[-1].split('\x00')[-1]) >= 80
                     and not line.startswith(('# ', '[[white]] ')))
        if continues:
            out[-1] = out[-1] + '\x00' + line
        else:
            out.append(line)
    return [p.replace('\x00', ' ') for p in out]


def layout(lines):
    """Lines of the source -> list of pages, each a list of (font, size, grey, text)."""
    items = []
    for raw in paragraphs(lines):
        line = raw.rstrip('\n')
        if not line.strip():
            items.append(None)                                # paragraph gap
        elif line.startswith('[[white]] '):
            for part in textwrap.wrap(line[10:], 150):
                items.append(('F1', 6, 1.0, part))
        elif line.startswith('# '):
            for part in textwrap.wrap(line[2:], 75):
                items.append(('F2', 12, 0.0, part))
        else:
            for part in textwrap.wrap(line, WRAP) or ['']:
                items.append(('F1', SIZE, 0.0, part))
    pages, page, y = [], [], PAGE_H - MARGIN
    for it in items:
        step = LEADING * 0.6 if it is None else LEADING
        if y - step < MARGIN:
            pages.append(page)
            page, y = [], PAGE_H - MARGIN
        if it is not None:
            page.append((it, y))
        y -= step
    pages.append(page)
    return pages


def build(pages):
    objs = []                                                 # index i -> object number i+1

    def add(body):
        objs.append(body)
        return len(objs)

    font1 = add(b'<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>')
    font2 = add(b'<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>')
    pages_num = add(None)                                     # filled in below
    kids = []
    for n, page in enumerate(pages, 1):
        ops = []
        for (font, size, grey, text), y in page:
            ops.append(f'BT /{font} {size} Tf {grey:.1f} g {MARGIN} {y:.1f} Td ({esc(text)}) Tj ET')
        footer = f'Page {n} of {len(pages)}'
        ops.append(f'BT /F1 8 Tf 0.4 g {PAGE_W - MARGIN - 50} 30 Td ({footer}) Tj ET')
        data = '\n'.join(ops).encode('cp1252')
        content = add(b'<< /Length %d >>\nstream\n' % len(data) + data + b'\nendstream')
        kids.append(add(('<< /Type /Page /Parent %d 0 R /MediaBox [0 0 %d %d] /Contents %d 0 R '
                         '/Resources << /Font << /F1 %d 0 R /F2 %d 0 R >> >> >>'
                         % (pages_num, PAGE_W, PAGE_H, content, font1, font2)).encode()))
    objs[pages_num - 1] = ('<< /Type /Pages /Kids [%s] /Count %d >>'
                           % (' '.join(f'{k} 0 R' for k in kids), len(kids))).encode()
    catalog = add(('<< /Type /Catalog /Pages %d 0 R >>' % pages_num).encode())

    out = bytearray(b'%PDF-1.4\n%\xe2\xe3\xcf\xd3\n')
    offsets = []
    for i, body in enumerate(objs, 1):
        offsets.append(len(out))
        out += b'%d 0 obj\n' % i + body + b'\nendobj\n'
    xref = len(out)
    out += b'xref\n0 %d\n0000000000 65535 f \n' % (len(objs) + 1)
    out += b''.join(b'%010d 00000 n \n' % o for o in offsets)
    out += b'trailer\n<< /Size %d /Root %d 0 R >>\nstartxref\n%d\n%%%%EOF\n' % (len(objs) + 1, catalog, xref)
    return bytes(out)


def main():
    for name in sys.argv[1:]:
        src = Path(name)
        text = src.read_text(encoding='ascii')                # fails loudly on non-ASCII characters
        target = src.parent.parent / (src.stem + '.pdf')
        target.write_bytes(build(layout(text.splitlines())))
        print(f'{src} -> {target}')


if __name__ == '__main__':
    main()
