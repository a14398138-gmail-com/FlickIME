#!/usr/bin/env python3
"""Aggregate FlickIME commit logs (JSONL) into counts and percentages.  Standard library only.

Usage:
  python tools/log_report.py LOG.jsonl [MORE.jsonl ...] [--by version|day|ab] [--min-len 3]

Groups: --by version (default; the `version` field), day (local date of `ts`, epoch ms),
ab (the kfl flag of the `ab` field: kfl=1, kfl=0, or none when absent).

Privacy: only numbers and enum-like names (version, via, kind, source, ab, date) are printed.
Text fields (reading, surface, context*, deleted, committed ...) are read for lengths only
and never printed.

Per group:
  commits / compositions   commit lines; distinct `comp` (n/a before 1.48).
  via, kind                share of commits by `via` (1.49+) and by `kind`.
  predictions              kind == PREDICTION taps: count, % of commits, by `source` (1.54+),
                           mean `pred_seen_len` (1.54+), kana saved = len(predicted_reading) - len(reading)
                           (`predicted_reading` is the word's own reading, `reading` what was typed when it
                           was tapped; a next word tapped before typing anything saves its whole reading),
                           summed and per tap.
  long readings (>= --min-len kana in `reading`):
                           % via live (one Enter), % bar tap (tap/select), % with plain kana shown first
                           (top_kana, 1.54+), % committed as plain kana (kind KANA), the share of kana and of
                           conversions committed by one Enter, and % of the live ones later corrected/retyped.
  kana_rank                histogram of `kana_rank` (-1 = plain kana absent from the bar), 1.54+.
  corrections              % of commits later "wrong" (a correction that deleted >= half of what was
                           committed, or a retype) and % "edited" (correction that deleted less than half);
                           same rule as tools/build_predict_eval.py.  A correction/retype points to its
                           commit by `ref_id` (= commit `id`, 1.48+) or else by `ref` (= commit `ts`).
  edits                    text that went away without a commit (1.57+): "compose_drop" lines by `reason` with the
                           mean `len` of the reading left, "text_delete" lines by `via` with the chars deleted
                           (`count`), and the number of "correction" / "undo_delete" lines; per 100 commits.
                           Moves (1.59+; one operation = a tap or flick of ◀▶, a tap in the composition, or one
                           slide however far): commits whose boundary the user moved first (`split_ops`), the mean
                           operations, and how far it ended from where it was (`split_from` - `consumed`, kana);
                           "cursor_move" lines (runs of cursor moves with nothing composed): runs, mean operations,
                           mean chars moved.
                           Edit lines carry no `ab`: with --by ab this part is left out.
  top_source               share of commits by the bucket the bar's first came from (1.58+).
Before the groups: lines that are not JSON (a cut file ends in half a line) and whether the file ends with the
"export_end" line that exports have from 1.58 on.
Lines lacking a field are skipped for that statistic; shown as n/a when nothing is left.
"""
import argparse, json, sys
from collections import Counter, defaultdict
from datetime import datetime


EDIT_TYPES = ('compose_drop', 'text_delete', 'correction', 'undo_delete', 'cursor_move')


def is_kana(ch):
    return 'ぁ' <= ch <= 'ゖ' or ch == 'ー' or 'ァ' <= ch <= 'ヺ'


def vtuple(v):
    """'1.58' -> (1, 58), so 1.9 sorts before 1.58; () when there is no version."""
    try:
        return tuple(int(x) for x in str(v).split('.'))
    except ValueError:
        return ()


def pct(n, d):
    return 'n/a' if not d else '%.1f%% (%d/%d)' % (100.0 * n / d, n, d)


def load(paths):
    rows = []
    for p in paths:
        broken, last = 0, None
        with open(p, encoding='utf-8') as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    r = json.loads(line)
                except ValueError:
                    broken += 1
                    continue
                if isinstance(r, dict):
                    rows.append(r)
                    last = r
        # exports from 1.58 end with an "export_end" line: a file without it (or with half a line) was cut
        end = 'yes' if last is not None and last.get('type') == 'export_end' else 'no (cut, or exported before 1.58)'
        print('file %d: lines not JSON: %d, export_end: %s' % (paths.index(p) + 1, broken, end))
    print()
    return rows


def ab_key(r):
    """kfl flag value from `ab`, parsed defensively (separators: comma, space, semicolon, pipe)."""
    ab = r.get('ab')
    if not isinstance(ab, str):
        return 'none'
    for tok in ab.replace(';', ',').replace('|', ',').replace(' ', ',').split(','):
        tok = tok.strip()
        if tok.startswith('kfl='):
            return tok
    return 'none'


def group_key(r, by):
    if by == 'version':
        return str(r.get('version', 'none'))
    if by == 'ab':
        return ab_key(r)
    ts = r.get('ts')
    if not isinstance(ts, (int, float)):
        return 'none'
    return datetime.fromtimestamp(ts / 1000.0).strftime('%Y-%m-%d')


def link_flags(rows):
    """Return (wrong, edited) sets of commit identities ('id', n) / ('ts', n)."""
    ids = {r['id'] for r in rows if r.get('type', 'commit') == 'commit' and 'id' in r}
    wrong, edited = set(), set()

    def target(r):
        if r.get('ref_id') in ids:
            return ('id', r['ref_id'])
        return ('ts', r.get('ref'))
    for r in rows:
        t = r.get('type')
        if t == 'correction':
            d, c = r.get('deleted', ''), r.get('committed', '')
            if not isinstance(d, str) or not isinstance(c, str):
                continue
            if len(d) * 2 >= len(c) > 0:
                wrong.add(target(r))
            elif d:
                edited.add(target(r))
        elif t == 'retype':
            wrong.add(target(r))
    return wrong, edited


def ident(r):
    return ('id', r['id']) if 'id' in r else ('ts', r.get('ts'))


def flagged(r, s):
    return ('id' in r and ('id', r['id']) in s) or ('ts', r.get('ts')) in s


def report(name, commits, wrong, edited, min_len, edits=None):
    n = len(commits)
    print('== %s ==' % name)
    print('commits: %d' % n)
    comps = {c['comp'] for c in commits if 'comp' in c}
    print('compositions: %s' % (len(comps) if comps else 'n/a'))
    for field in ('via', 'kind'):
        cnt = Counter(str(c[field]) for c in commits if field in c)
        tot = sum(cnt.values())
        print('%s: %s' % (field, ', '.join('%s %s' % (k, pct(v, tot)) for k, v in cnt.most_common()) or 'n/a'))
    # predictions
    preds = [c for c in commits if c.get('kind') == 'PREDICTION']
    print('prediction taps: %s of commits' % pct(len(preds), n))
    if preds:
        src = Counter(str(c['source']) for c in preds if c.get('source') is not None)
        print('  by source: %s' % (', '.join('%s %d' % kv for kv in src.most_common()) or 'n/a'))
        seen = [c['pred_seen_len'] for c in preds if isinstance(c.get('pred_seen_len'), (int, float))]
        print('  mean pred_seen_len: %s' % ('%.2f (n=%d)' % (sum(seen) / len(seen), len(seen)) if seen else 'n/a'))
        # the word's own reading is logged as predicted_reading; reading is what had been typed when it was tapped
        sv = [len(c['predicted_reading']) - len(c['reading']) for c in preds
              if isinstance(c.get('predicted_reading'), str) and isinstance(c.get('reading'), str)]
        print('  kana saved: %s' % ('%d total, %.2f per tap (n=%d)' % (sum(sv), sum(sv) / len(sv), len(sv)) if sv else 'n/a'))
    # long readings
    longs = [c for c in commits if isinstance(c.get('reading'), str)
             and sum(1 for ch in c['reading'] if is_kana(ch)) >= min_len]
    print('readings >= %d kana: %d' % (min_len, len(longs)))
    if longs:
        viaed = [c for c in longs if 'via' in c]
        live = [c for c in viaed if c['via'] == 'live']
        tap = [c for c in viaed if c['via'] in ('tap', 'select')]
        print('  live (one Enter): %s' % pct(len(live), len(viaed)) + '  [lines with via]')
        print('  bar tap: %s' % pct(len(tap), len(viaed)))
        # the kana-first A/B (1.54+): how often plain kana stood first, how often kana was what was committed,
        # and how each was committed (one Enter on the live conversion vs a tap in the bar)
        tk = [c for c in longs if isinstance(c.get('top_kana'), bool)]
        print('  plain kana shown first (top_kana): %s' % pct(sum(1 for c in tk if c['top_kana']), len(tk)))
        ks = [c for c in longs if c.get('kind') == 'KANA']
        print('  plain kana committed (kind KANA): %s' % pct(len(ks), sum(1 for c in longs if 'kind' in c)))
        for label, part in (('kana', [c for c in viaed if c.get('kind') == 'KANA']),
                            ('conversions', [c for c in viaed if c.get('kind') not in (None, 'KANA', 'PREDICTION')])):
            print('  %s committed by one Enter (via live): %s' % (label, pct(sum(1 for c in part if c['via'] == 'live'), len(part))))
        bad = sum(1 for c in live if flagged(c, wrong) or flagged(c, edited))
        print('  live later corrected/retyped (wrong or edited): %s' % pct(bad, len(live)))
        badw = sum(1 for c in live if flagged(c, wrong))
        print('  live later wrong: %s' % pct(badw, len(live)))
    # kana_rank
    kr = [c['kana_rank'] for c in commits if isinstance(c.get('kana_rank'), int)]
    if kr:
        h = Counter(min(k, 5) for k in kr)
        print('kana_rank: %s (n=%d)' % (', '.join('%s:%d' % ('>=5' if k == 5 else k, h[k]) for k in sorted(h)), len(kr)))
    else:
        print('kana_rank: n/a')
    ts_ = Counter(str(c['top_source']) for c in commits if 'top_source' in c)
    print('top_source: %s' % (', '.join('%s %s' % (k, pct(v, sum(ts_.values()))) for k, v in ts_.most_common()) or 'n/a'))
    # the boundary moved by hand before a commit (1.59+: the fields are there only then)
    if any(vtuple(c.get('version')) >= (1, 59) for c in commits):
        sm = [c for c in commits if isinstance(c.get('split_ops'), int)]
        newer = sum(1 for c in commits if vtuple(c.get('version')) >= (1, 59))
        d = [c['split_from'] - c['consumed'] for c in sm if isinstance(c.get('split_from'), int) and isinstance(c.get('consumed'), int)]
        print('boundary moved first: %s of 1.59+ commits; operations %s; ended from where it was %s' % (
            pct(len(sm), newer), '%.1f mean' % (sum(c['split_ops'] for c in sm) / len(sm)) if sm else 'n/a',
            '%.1f kana mean (n=%d)' % (sum(d) / len(d), len(d)) if d else 'n/a'))
    else:
        print('boundary moved first: n/a')
    w = sum(1 for c in commits if flagged(c, wrong))
    e = sum(1 for c in commits if flagged(c, edited) and not flagged(c, wrong))
    print('later wrong (deleted>=half or retyped): %s' % pct(w, n))
    print('later edited (deleted<half): %s' % pct(e, n))
    if edits is not None:
        report_edits(edits, n)
    print()


def per100(k, n):
    return '%.1f per 100 commits' % (100.0 * k / n) if n else 'n/a per 100 commits'


def report_edits(edits, n):
    """compose_drop / text_delete (1.57+), correction and undo_delete lines of one group: numbers only."""
    t = defaultdict(list)
    for r in edits:
        t[r.get('type')].append(r)
    cd = t['compose_drop']
    if cd:
        reasons = Counter(str(r.get('reason')) for r in cd)
        lens = [r['len'] for r in cd if isinstance(r.get('len'), int)]
        print('compose_drop: %d (%s); reason: %s; mean len %s' % (
            len(cd), per100(len(cd), n), ', '.join('%s %d' % kv for kv in reasons.most_common()),
            '%.1f' % (sum(lens) / len(lens)) if lens else 'n/a'))
    else:
        print('compose_drop: n/a')
    td = t['text_delete']
    if td:
        vias = Counter(str(r.get('via')) for r in td)
        cnt = [r['count'] for r in td if isinstance(r.get('count'), int)]
        print('text_delete: %d (%s); via: %s; chars %s' % (
            len(td), per100(len(td), n), ', '.join('%s %d' % kv for kv in vias.most_common()),
            '%d total, %.1f mean' % (sum(cnt), sum(cnt) / len(cnt)) if cnt else 'n/a'))
    else:
        print('text_delete: n/a')
    print('correction lines: %d, undo_delete lines: %d' % (len(t['correction']), len(t['undo_delete'])))
    cm = [r for r in t['cursor_move'] if isinstance(r.get('ops'), int)]
    if cm:
        mv = [abs(r['moved']) for r in cm if isinstance(r.get('moved'), int)]
        print('cursor_move: %d runs (%s); operations %.1f mean; chars moved %s' % (
            len(cm), per100(len(cm), n), sum(r['ops'] for r in cm) / len(cm),
            '%.1f mean (n=%d)' % (sum(mv) / len(mv), len(mv)) if mv else 'n/a'))
    else:
        print('cursor_move: n/a')


def main():
    ap = argparse.ArgumentParser(description='Aggregate FlickIME commit logs (numbers only).')
    ap.add_argument('logs', nargs='+')
    ap.add_argument('--by', choices=('version', 'day', 'ab'), default='version')
    ap.add_argument('--min-len', type=int, default=3)
    a = ap.parse_args()
    rows = load(a.logs)
    wrong, edited = link_flags(rows)
    groups = defaultdict(list)
    edit_groups = defaultdict(list)
    for r in rows:
        t = r.get('type', 'commit')
        if t == 'commit':
            groups[group_key(r, a.by)].append(r)
        elif t in EDIT_TYPES:
            edit_groups[group_key(r, a.by)].append(r)
    if not groups:
        print('no commit lines')
        return
    # versions sort numerically (1.9 before 1.10); everything else as text
    keys = sorted(groups, key=lambda k: [(0, int(x), '') if x.isdigit() else (1, 0, x) for x in k.replace('-', '.').split('.')]
                  if a.by == 'version' else [(1, 0, k)])
    for k in keys:
        report('%s=%s' % (a.by, k), groups[k], wrong, edited, a.min_len,
               None if a.by == 'ab' else edit_groups.get(k, []))


if __name__ == '__main__':
    main()
