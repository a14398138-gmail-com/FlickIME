#!/usr/bin/env python3
"""FlickIME commit log (JSONL) -> evaluation set for prediction / conversion.

usage: build_predict_eval.py LOG.jsonl OUT_DIR [TEST_FROM_TS]

Writes OUT_DIR/events.jsonl: every usable commit in time order, one per line:
  {"i", "ts", "split": "warm"|"dev"|"test"|"edited", "context", "context_kind", "reading", "surface", "kind", "target": bool}
- commits deleted right afterwards (a correction removing >= half of it) are dropped:
  they were wrong, so they are neither learned nor scored; so are commits replaced by the same
  reading typed again (a "retype" line, from 1.05)
- "target": scored for prediction (2..12 reading chars, surface is not just the kana / a symbol)
- "context": the 40 characters before the composition, as the phone's engine had them (engine_context below);
  when what the composition showed cannot be told apart, no context (counted in summary.json "context")
- commits the user then deleted part of (less than half, from 12/10) are kept and learned, as the app learned them,
  but never scored (split "edited" instead of dev / test): what was committed is not known to be what the user
  wanted, and scoring it as the answer favours whatever engine and zenz model wrote it at the time
- split by time: first 60% "warm" (only learned), next 20% "dev" (tune on this), last 20% "test" (report only);
  with TEST_FROM_TS (ms), commits from then on are "test" and the earlier ones "warm" (a newer log as the test)
Also writes OUT_DIR/bad.tsv (👎 reports: reading, the text the user wrote instead before pressing ✓, context, shown candidates),
OUT_DIR/events.tsv (same rows, for the JVM test) and OUT_DIR/summary.json.
"""
import json, sys, os, re

log, out = sys.argv[1], sys.argv[2]
os.makedirs(out, exist_ok=True)
rows, broken = [], 0
for l in open(log, encoding='utf-8'):
    if not l.strip():
        continue
    try:
        rows.append(json.loads(l))
    except ValueError:
        broken += 1   # a file cut on the way ends in half a line (a 12/13 export stopped at exactly 512 KiB)
if broken:
    print('WARNING: %d line(s) are not JSON (the file may be cut short)' % broken, file=sys.stderr)
commits = sorted((r for r in rows if r.get('type', 'commit') == 'commit'), key=lambda r: r['ts'])
wrong, edited = set(), set()
for r in rows:
    if r.get('type') == 'correction' and len(r.get('deleted', '')) * 2 >= len(r.get('committed', '')) > 0:
        wrong.add(r['ref'])
    elif r.get('type') == 'correction' and r.get('deleted'):
        edited.add(r['ref'])
    elif r.get('type') == 'retype':
        wrong.add(r['ref'])

KANA = re.compile(r'^[ぁ-ゖーァ-ヺ]+$')


def katakana(s):
    return ''.join(chr(ord(ch) + 0x60) if 'ぁ' <= ch <= 'ゖ' else ch for ch in s)


def engine_context(r):
    """The text before the composition: what the phone's engine was given as the left context, and how it was found.

    The log's context_before is the text before the cursor when the commit was made, so it ends with what the
    composition showed. Up to 1.26 that was the reading; from 1.27 the live conversion shows the converted text there
    (the first candidate, which is usually the answer). Only stripping the reading left that in the context: on the
    12/08 test split 266 of 648 scored rows had the answer at the end of their context (12/11).
    From 1.52 the commit line carries the engine's context itself (engine_context)."""
    if 'engine_context' in r:
        return r['engine_context'], 'logged'
    full = r.get('full_reading') or ''
    # 80 characters when the text is longer than 40 (from 1.43): after the shown text goes, 40 are still left
    ctx = r.get('context_long') or r.get('context_before', '')
    if not full:
        return ctx, 'next_word'   # nothing was being composed
    # how much of the reading was committed: logged from 1.48; before that the committed reading is the head of it
    consumed = r.get('consumed', len(r['reading']) if full.startswith(r['reading']) else len(full))
    rest = full[consumed:]
    shown = [full, katakana(full), r['surface'] + rest,
             r['top'] + rest if r.get('top') else '',   # no top: the bare kana rest would leave the converted head
             (r.get('unsure') or '').split('@')[0],   # the live conversion, when it had a doubtful word (1.43+)
             r['surface'] if rest else '']   # a partial commit with the cursor at the split (◀): only the left half is before it
    hits = [d for d in shown if d and ctx.endswith(d)]
    if not hits:
        # something else was shown (another live conversion, a converted head with a kana tail ...): its length is
        # not known, so no context rather than one that may hold part of the answer
        return '', 'unknown'
    d = max(hits, key=len)   # nested matches: the longer one leaves nothing of the shown text behind
    return ctx[:len(ctx) - len(d)], 'reading' if d in (full, katakana(full)) else 'converted'


context_kinds, unknown_targets = {}, set()
events = []
for r in commits:
    if r['ts'] in wrong:
        continue
    reading, surface = r.get('predicted_reading') or r['reading'], r['surface']
    if not reading or not surface:
        continue
    # long unconverted commits are usually forced (cursor moved), not a choice
    if r['kind'] == 'KANA' and r.get('rank', 0) < 0 and len(reading) > 6:
        continue
    target = (2 <= len(reading) <= 12 and r['kind'] in ('SENTENCE', 'WORD', 'PREDICTION', 'ENGLISH')
              and not KANA.match(surface) and surface != reading)
    ctx, how = engine_context(r)
    context_kinds[how] = context_kinds.get(how, 0) + 1
    if target and how == 'unknown':
        unknown_targets.add(r['ts'])
    events.append({'ts': r['ts'], 'context': ctx[-40:], 'context_kind': how, 'reading': reading, 'surface': surface,
                   'kind': r['kind'], 'target': target, 'rank': r.get('rank', 0),
                   # what was being composed when this was picked: longer than reading for a partial commit
                   # (only the first word of what was typed was committed)
                   'full': r.get('full_reading') or r['reading']})

n = len(events)
test_from = int(sys.argv[3]) if len(sys.argv) > 3 else None
for i, e in enumerate(events):
    e['i'] = i
    if test_from is not None:
        e['split'] = 'test' if e['ts'] >= test_from else 'warm'
    else:
        e['split'] = 'warm' if i < n * 0.6 else 'dev' if i < n * 0.8 else 'test'
    if e['split'] != 'warm' and e['ts'] in edited:
        e['split'] = 'edited'
with open(os.path.join(out, 'events.jsonl'), 'w', encoding='utf-8') as f:
    for e in events:
        f.write(json.dumps(e, ensure_ascii=False) + '\n')
# the same as TSV for the JVM test (Android's org.json is a stub there): i split target reading surface kind context rank full
# (rank -1 = committed without picking a candidate, e.g. Enter; kind KANA is also the bar's kana candidates)
def esc(x): return x.replace('\\', '\\\\').replace('\t', '\\t').replace('\n', '\\n')
with open(os.path.join(out, 'events.tsv'), 'w', encoding='utf-8') as f:
    for e in events:
        f.write('\t'.join([str(e['i']), e['split'], '1' if e['target'] else '0', esc(e['reading']), esc(e['surface']), e['kind'], esc(e['context']), str(e['rank']), esc(e['full'])]) + '\n')
# 👎 reports: conversions where no candidate was right, with the answer committed afterwards
bad = [r for r in rows if r.get('type') == 'bad' and r.get('answer')]
with open(os.path.join(out, 'bad.tsv'), 'w', encoding='utf-8') as f:
    for r in bad:
        f.write('\t'.join([esc(r['reading']), esc(r['answer']), esc(r.get('context_before', '')), esc(' / '.join(r.get('shown', [])))]) + '\n')
summary = {s: {'events': sum(e['split'] == s for e in events), 'targets': sum(e['split'] == s and e['target'] for e in events)}
           for s in ('warm', 'dev', 'test', 'edited')}
summary['dropped_corrected'] = len(wrong)
# how each commit's context was found (engine_context); "unknown" ones are scored with no context
summary['context'] = context_kinds
summary['context_unknown_scored'] = {s: sum(e['split'] == s and e['ts'] in unknown_targets for e in events) for s in ('dev', 'test')}
summary['bad_reports'] = len(bad)
summary['broken_lines'] = broken
# from 1.58 an export ends with an "export_end" line: without it the file was cut (null: an older export)
ends = [r for r in rows if r.get('type') == 'export_end']
def vtuple(v):
    try:
        return tuple(int(x) for x in str(v).split('.'))
    except ValueError:
        return ()
summary['export_end'] = bool(ends) if ends or any(vtuple(r.get('version')) >= (1, 58) for r in rows[-50:]) else None
json.dump(summary, open(os.path.join(out, 'summary.json'), 'w'), indent=1)
print(json.dumps(summary))
