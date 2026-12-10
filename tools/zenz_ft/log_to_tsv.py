"""Commit-log eval set (events.jsonl from tools/build_predict_eval.py) -> train.py TSV: surface \t reading \t left context.
Keeps the commits of the given splits (default warm: the part that no eval split scores, so dev / test stay unseen) that
convert a whole reading: SENTENCE, WORD, KANA (the reading kept as kana) and ENGLISH. PREDICTION (the reading is only the
typed prefix) and SYMBOL are left out. Commits deleted or retyped right after were already dropped by build_predict_eval.
OUT ending in .csv is written as a CSV (surface, reading, context; no header) for colab_train.ipynb instead.
The log is the author's own writing: the output is private (keep it out of git; counts only on stdout).
usage: python3 tools/zenz_ft/log_to_tsv.py EVENTS.jsonl OUT.tsv|OUT.csv [splits=warm]"""
import csv
import json
import sys

src, out = sys.argv[1], sys.argv[2]
splits = set((sys.argv[3] if len(sys.argv) > 3 else 'warm').split(','))
KINDS = ('SENTENCE', 'WORD', 'KANA', 'ENGLISH')


def esc(s):
    return s.replace('\\', '\\\\').replace('\t', '\\t').replace('\n', '\\n')


n = ctx = last = 0
with open(out, 'w', encoding='utf-8', newline='') as f:
    w = csv.writer(f, lineterminator='\n') if out.endswith('.csv') else None
    for line in open(src, encoding='utf-8'):
        e = json.loads(line)
        if e['split'] not in splits or e['kind'] not in KINDS:
            continue
        if not e['surface'] or not e['reading'] or len(e['reading']) > 100:
            continue
        if w:
            w.writerow([e['surface'], e['reading'], e.get('context') or ''])
        else:
            f.write(esc(e['surface']) + '\t' + esc(e['reading']) + '\t' + esc(e.get('context') or '') + '\n')
        n += 1
        ctx += bool(e.get('context'))
        last = max(last, e['ts'])
print('examples', n, 'with context', ctx, 'last ts', last)
