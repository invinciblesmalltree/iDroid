#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later

"""The terms of the sources named on standard input, one path a line, that name no license
(no SPDX identifier) but carry their own: the comment their first copyright line is in, without
the copyright lines themselves (scripts/build-gpu.sh lists those), each distinct text once, under
the first source that carries it. For Turnip's notices (build-gpu.sh, turnip_notices)."""

import re
import sys

COMMENT = re.compile(r'^\s*(/\*|\*|//|#|;|--)')
MARKER = re.compile(r'^\s*(/\*+|\*+(?!/)|//+|#+|;+|--)\s?')
# A copyright line: the word and a year, a (c) or a "by"; not "copyright notice" in a clause.
HOLDER = re.compile(r'(?i)^\s*(copyright\s*(\(c\)|©|\d|by\b)|\(c\)\s*\d)')
TERMS = re.compile(r'(?i)permission|redistribution|licen[cs]e')


def terms(text):
    """The terms of `text`, a source's start, or None where it names a license or has none."""
    if 'SPDX-License-Identifier' in text:
        return None
    m = re.search(r'(?im)^.*copyright', text)
    if not m:
        return None
    start = text.rfind('\n', 0, m.start()) + 1
    opened = text.rfind('/*', 0, m.start())
    in_block = opened >= 0 and text.find('*/', opened, m.start()) < 0
    lines = []
    for line in text[start:].splitlines():
        if not in_block and not COMMENT.match(line):
            break
        lines.append(MARKER.sub('', re.sub(r'\s*\*+/\s*$', '', line)).rstrip())
        if in_block and '*/' in line:
            break
    body = '\n'.join(l for l in lines if not HOLDER.match(l)).strip('\n')
    return body if TERMS.search(body) else None


def main():
    seen = {}
    for path in sys.stdin.read().split('\n'):
        if not path:
            continue
        try:
            with open(path, encoding='utf-8', errors='replace') as f:
                body = terms(f.read(40000))
        except OSError:
            continue
        if body:
            seen.setdefault(' '.join(body.split()).lower(), [body, []])[1].append(path)
    for body, paths in seen.values():
        more = ' and %d more' % (len(paths) - 1) if len(paths) > 1 else ''
        print('--- %s%s' % (re.sub(r'^.*?/mesa/', '', paths[0]), more))
        print(body)
        print()


if __name__ == '__main__':
    main()
