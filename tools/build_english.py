#!/usr/bin/env python3
"""Build kana-reading -> English candidates (assets/en.tsv).

usage: build_english.py JMDICT_E SUDACHI_DIR EXTRA_TSV OUT.tsv [OLD_EN_TSV]
  JMDICT_E:    JMdict_e (XML, or .gz) from http://ftp.edrdg.org/pub/Nihongo/JMdict_e.gz (EDRDG, CC BY-SA 4.0)
  SUDACHI_DIR: small_lex.csv, core_lex.csv (SudachiDict raw lexicon, Apache-2.0:
               https://d2ej7fkh96fzlu.cloudfront.net/sudachidict-raw/<version>/*.zip)
  EXTRA_TSV:   tools/english_extra.tsv (hand-made: reading TAB word [TAB word ...], newer service / tech words)
  OLD_EN_TSV:  the en.tsv this replaces: its words that newer JMdict editions dropped (ThinkPad, MSDN ...) are kept
               when they still sound like the reading (the table of 0.33 was built from an older JMdict)

The 12/11 table: build_english.py JMdict_e SUDACHI_DIR tools/english_extra.tsv app/src/main/assets/en.tsv OLD_EN_TSV
(JMdict_e of 2026-12-10, SudachiDict raw v20261015, the table of 0.33 as OLD_EN_TSV).

Sources, in this order for each reading (at most MAX_PER_READING words; then OLD_EN_TSV's):
- the hand-made list;
- JMdict katakana loanwords whose English gloss (or source word) *sounds like* the katakana (モーニング -> morning,
  not ねこ -> cat), spelled as JMdict spells them (Google, not google: up to 12/11 proper nouns were lowercased);
- SudachiDict entries spelled in Latin letters (Windows, GitHub): common nouns and general proper nouns, the
  person / place names only from small_lex; not the ones whose normalised form is katakana (AFRIKA -> アフリカ),
  nor on a reading that is also an everyday Japanese word (わかる -> WACUL).
A loanword matches its English word when the consonants agree, by class (voicing and spelling aside), the first
sound included (マージン is not "commission").
"""
import csv, gzip, os, re, sys
import xml.etree.ElementTree as ET
from difflib import SequenceMatcher

MAX_PER_READING = 4


def hira(s):
    return ''.join(chr(ord(ch) - 0x60) if 'ァ' <= ch <= 'ヶ' else ch for ch in s)


# consonant classes, so that voicing and English spelling do not matter (ユーザー / user, デザイン / design)
KATA = {}
for row, cls in [('カキクケコガギグゲゴ', 'K'), ('サシスセソザジズゼゾチヂヅ', 'S'), ('タテトダデドツ', 'T'),
                 ('ナニヌネノン', 'N'), ('ハヒヘホ', 'H'), ('フバビブベボパピプペポヴ', 'P'), ('マミムメモ', 'M'),
                 ('ヤユヨ', 'Y'), ('ラリルレロ', 'R'), ('ワヲ', 'W')]:
    for ch in row:
        KATA[ch] = cls


LABIAL = set('パピプペポバビブベボマミムメモ')


def kata_skels(k):
    """Consonant skeletons of a katakana word: ン before p / b / m may be an English m (キャンプ: camp) or n (インバータ:
    inverter)."""
    out = [KATA.get(ch, '') for ch in k]
    m = [('M' if ch == 'ン' and i + 1 < len(k) and k[i + 1] in LABIAL else c) for i, (ch, c) in enumerate(zip(k, out))]
    return {''.join(out), ''.join(m)}


EN = {'k': 'K', 'c': 'K', 'q': 'K', 'g': 'K', 's': 'S', 'z': 'S', 'j': 'S', 't': 'T', 'd': 'T', 'n': 'N', 'h': 'H',
      'f': 'P', 'v': 'P', 'b': 'P', 'p': 'P', 'm': 'M', 'y': 'Y', 'r': 'R', 'l': 'R', 'w': 'W'}
VOWELS = 'aeiou'


def en_skels(w):
    """Consonant skeletons of an English spelling, one per way of reading its c / g / ch (soft or hard), and the class of
    its first sound ('V' for a vowel)."""
    w = w.lower()
    w = re.sub(r'^gh', 'g', w)   # ghost, ghoul (gh is silent elsewhere: night)
    w = re.sub(r"^(k|g|p|m)n", 'n', re.sub(r'^wr', 'r', re.sub(r'^ps', 's', w)))   # knife, gnome, pneumonia, mnemonic, wrap, psycho
    for a, b in [('tch', 'S'), ('ph', 'P'), ('th', 'S'), ('sh', 'S'), ('ck', 'K'), ('qu', 'Kw'), ('x', 'KS'),
                 ('wh', 'w'), ('gh', '')]:
        w = w.replace(a, b)
    outs = set()
    for soft in (True, False):
        for ch_s in (True, False):
            v = w.replace('ch', 'S' if ch_s else 'K')
            if soft:
                v = re.sub(r'[cg](?=[eiy])', 'S', v)
            outs.add(''.join(c if c in 'SKP' else EN.get(c, '') for c in v))
    first = 'V' if w[:1] in VOWELS else (outs and min(outs)[:1]) or ''
    return outs, first


WEAK = set('VYWH')   # an English u / hour / one, a katakana ユ / ア / ワ / ハ: either may start the other


def kata_first(k):
    return 'V' if k[:1] in 'アイウエオァィゥェォ' else KATA.get(k[:1], '')


def squeeze(s):
    return re.sub(r'(.)\1+', r'\1', s)


def norm(s):
    # r / h / w / y are the least reliable between the two spellings (an English r is often a long vowel)
    return squeeze(s.replace('R', '').replace('H', '').replace('W', '').replace('Y', ''))


def sounds_like(kata, word):
    kskels = kata_skels(kata)
    skels, first = en_skels(word)
    fa = kata_first(kata)
    # the first sound must agree (マージン is not "commission", リッチ is not "wealthy")
    if len(word) < 2:
        return False
    # (ceremony: セ, formalin: ホ)
    if fa != first and not (fa in WEAK and first in WEAK) and not (first == 'K' and fa == 'S' and word[:1].lower() in 'cg') \
            and not (first == 'P' and fa == 'H' and word[:1].lower() == 'f'):
        return False
    best = 0.0
    for a in kskels:
        for b in skels:
            if not a or not b:
                continue
            na, nb = norm(a), norm(b)
            if not na or not nb:   # ハロー / hello: only r, h, w, y in it
                na, nb = squeeze(a), squeeze(b)
            # a single consonant must match exactly
            best = max(best, (1.0 if na == nb else 0.0) if min(len(na), len(nb)) <= 1 else SequenceMatcher(None, na, nb).ratio())
    return best >= 0.75


OK_WORD = re.compile(r"^[A-Za-z][A-Za-z0-9'.\-]*( [A-Za-z0-9][A-Za-z0-9'.\-]*){0,2}$")
XML_LANG = '{http://www.w3.org/XML/1998/namespace}lang'


def jmdict(path):
    """reading -> [(word, rank)]: rank 0 for common words (re_pri), 1 otherwise."""
    out = {}
    f = gzip.open(path, 'rb') if path.endswith('.gz') else open(path, 'rb')
    for _, e in ET.iterparse(f, events=('end',)):
        if e.tag != 'entry':
            continue
        senses = e.findall('sense')
        langs = {ls.get(XML_LANG, 'eng') for s in senses for ls in s.findall('lsource')}
        # from another language (アルバイト: German), unless some sense is from English too
        if langs and 'eng' not in langs:
            e.clear(); continue
        words = []
        for s in senses:
            for ls in s.findall('lsource'):
                # wasei (プッシュホン: push phone) and partial (ピーナッツ: peanut) sources too: what the katakana spells
                if ls.get(XML_LANG, 'eng') == 'eng' and ls.text:
                    words.append(ls.text)
            for g in s.findall('gloss'):
                if g.text and g.get(XML_LANG, 'eng') == 'eng':
                    words.append(g.text)
        for r in e.findall('r_ele'):
            reb = r.findtext('reb') or ''
            if not re.fullmatch(r'[ァ-ヶー・]+', reb):
                continue
            kata = reb.replace('・', '')
            rank = 0 if r.find('re_pri') is not None else 1
            for g in words:
                g = re.sub(r'\s*\(.*?\)\s*', ' ', g).strip()
                g = re.sub(r'^to ', '', g)   # verbs: アプルーブ "to approve"
                if OK_WORD.match(g) and sounds_like(kata, g):
                    lst = out.setdefault(hira(kata), [])
                    if all(w != g for w, _ in lst):
                        lst.append((g, rank))
        e.clear()
    return {r: [w for w, _ in sorted(lst, key=lambda x: x[1])] for r, lst in out.items()}


LATIN = re.compile(r"^[A-Za-z][A-Za-z0-9 .'&+\-]*$")


def sudachi(d):
    """reading -> [word], cheapest first. Not for a reading that small_lex also writes in kanji or hiragana (わかる: 分かる,
    not WACUL): those are everyday Japanese words."""
    japanese = set()
    for row in csv.reader(open(os.path.join(d, 'small_lex.csv'), encoding='utf-8')):
        if len(row) >= 13 and re.search(r'[ぁ-ゖ一-鿿]', row[4] or row[0]) and re.fullmatch(r'[ァ-ヶー]+', row[11]):
            japanese.add(hira(row[11]))
    rows = {}
    for fn, kinds in (('small_lex.csv', ('普通名詞', '一般', '人名', '地名')), ('core_lex.csv', ('普通名詞', '一般'))):
        for row in csv.reader(open(os.path.join(d, fn), encoding='utf-8')):
            if len(row) < 13 or row[5] != '名詞':
                continue
            s = row[4] or row[0]
            if not LATIN.match(s) or not LATIN.match(row[12]) or len(s) > 30:
                continue
            if not (row[6] == '普通名詞' or row[6] == '固有名詞' and row[7] in kinds):
                continue
            if not re.fullmatch(r'[ァ-ヶー]+', row[11]):
                continue
            r = hira(row[11])
            if r in japanese:
                continue
            cost = int(row[3]) if row[3].lstrip('-').isdigit() else 99999
            k = (r, s)
            if k not in rows or rows[k] > cost:
                rows[k] = cost
    out = {}
    for (r, s), cost in sorted(rows.items(), key=lambda x: x[1]):
        out.setdefault(r, []).append(s)
    return out


def old_table(path):
    out = {}
    for line in open(path, encoding='utf-8'):
        f = line.rstrip('\n').split('\t')
        kata = ''.join(chr(ord(ch) + 0x60) if 'ぁ' <= ch <= 'ゖ' else ch for ch in f[0])
        # acronyms are read letter by letter (アールエフアイディー: RFID), which sounds_like does not follow
        ws = [w for w in f[1:] if w and (sounds_like(kata, w) or re.fullmatch(r'[A-Z][A-Z0-9&.\-]+', w))]
        if ws:
            out[f[0]] = ws
    return out


def extra(path):
    out = {}
    for line in open(path, encoding='utf-8'):
        line = line.rstrip('\n')
        if not line or line.startswith('#'):
            continue
        f = line.split('\t')
        out.setdefault(f[0], []).extend(w for w in f[1:] if w)
    return out


if __name__ == '__main__':
    jm, sd, ex, out = sys.argv[1:5]
    tables = [extra(ex), jmdict(jm), sudachi(sd)] + ([old_table(sys.argv[5])] if len(sys.argv) > 5 else [])
    merged, n_from = {}, [0] * len(tables)
    for t, table in enumerate(tables):
        for r, ws in table.items():
            lst = merged.setdefault(r, [])
            for w in ws:
                # one spelling per word (OK / ok): the first source's
                if len(lst) < MAX_PER_READING and all(x.lower() != w.lower() for x in lst):
                    lst.append(w); n_from[t] += 1
    with open(out, 'w', encoding='utf-8', newline='\n') as f:
        for r in sorted(merged):
            f.write(r + '\t' + '\t'.join(merged[r]) + '\n')
    print('readings', len(merged), 'words from extra / JMdict / Sudachi / old table', n_from)
