import json, os, subprocess, sys, glob
from decimal import Decimal, ROUND_HALF_UP
D = sys.argv[2] if len(sys.argv) > 2 else os.path.join(os.path.dirname(os.path.abspath(__file__)), '../../../loadtest/home-read')
B, A = D+'/golden-before', D+'/golden-after'

def sql(q):
    r = subprocess.run(['docker','compose','exec','-T','mysql','mysql','-uroot','-ploadtest-root','membershipflow','-N','-B','-e',q],
                       cwd=D, capture_output=True, text=True)
    if r.returncode: print(r.stderr); sys.exit(1)
    return [l.split('\t') for l in r.stdout.strip().split('\n') if l]

def sets(now, days, old_window_days=None):
    w = max(7, days)
    base = f"TIMESTAMP('{now}') - INTERVAL {days} DAY"
    bfrom = f"{base} - INTERVAL {old_window_days if old_window_days else w} DAY"
    q = f"""
    WITH cur AS (SELECT course_id, source_id, price FROM (SELECT ph.course_id, ph.source_id, ph.price,
        ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) rn
        FROM price_history ph JOIN crawl_source cs ON cs.id=ph.source_id
        WHERE cs.active AND ph.collected_at BETWEEN TIMESTAMP('{now}') - INTERVAL 48 HOUR AND TIMESTAMP('{now}')) t WHERE rn=1),
    bas AS (SELECT course_id, source_id, price FROM (SELECT ph.course_id, ph.source_id, ph.price,
        ROW_NUMBER() OVER (PARTITION BY ph.course_id, ph.source_id ORDER BY ph.collected_at DESC, ph.id DESC) rn
        FROM price_history ph JOIN crawl_source cs ON cs.id=ph.source_id
        WHERE cs.active AND ph.collected_at BETWEEN {bfrom} AND {base}) t WHERE rn=1)
    SELECT c.id,
      (SELECT GROUP_CONCAT(source_id ORDER BY source_id) FROM cur WHERE cur.course_id=c.id),
      (SELECT GROUP_CONCAT(source_id ORDER BY source_id) FROM bas WHERE bas.course_id=c.id),
      (SELECT MIN(cur.price) FROM cur JOIN bas b2 ON b2.course_id=cur.course_id AND b2.source_id=cur.source_id WHERE cur.course_id=c.id),
      (SELECT MIN(b3.price) FROM bas b3 JOIN cur c3 ON c3.course_id=b3.course_id AND c3.source_id=b3.source_id WHERE b3.course_id=c.id)
    FROM membership_course c WHERE c.active"""
    out = {}
    for cid, cs, bs, cc, bc in sql(q):
        out[int(cid)] = dict(cur=set(cs.split(',')) if cs!='NULL' else set(), bas=set(bs.split(',')) if bs!='NULL' else set(),
                             cc=None if cc=='NULL' else int(cc), bc=None if bc=='NULL' else int(bc))
    return out

def rate_sql(c, b):
    return (Decimal(c-b)*Decimal(100)/Decimal(b)).quantize(Decimal('0.01'), rounding=ROUND_HALF_UP)

def rate_java(c, b):
    import math
    r = (c-b)/b*100
    return math.floor(r*100+0.5)/100

def load(d, pattern):
    return {os.path.basename(f): json.load(open(f)) for f in glob.glob(f'{d}/{pattern}')}

def ranking(d, p, s):
    items = []
    for pg in range(0, 40):
        f = f'{d}/ranking-{p}-{s}-{pg}.json'
        if not os.path.exists(f): break
        items += json.load(open(f))['content']
    return items

NOW_AFTER = sys.argv[1]
report = []
all_files = sorted(set(os.listdir(B)) | set(os.listdir(A)))
changed_files = [f for f in all_files if f!='detail' and (not os.path.exists(f'{B}/{f}') or not os.path.exists(f'{A}/{f}') or open(f'{B}/{f}').read()!=open(f'{A}/{f}').read())]
print('top-level files changed:', len(changed_files), 'of', len([f for f in all_files if f!='detail']))
print('  ', [f for f in changed_files if not f.startswith('ranking-')])

ok = True
for p, days in [('1d',1),('7d',7),('30d',30),('90d',90)]:
    st = sets(NOW_AFTER, days)
    exp = {}
    for cid, v in st.items():
        if v['bc'] is None or v['bc']==0: continue
        r = rate_sql(v['cc'], v['bc'])
        exp[cid] = (v['cc'], v['bc'], r)
    for s in ['GAIN','LOSS']:
        after = ranking(A, p, s); before = ranking(B, p, s)
        sign = 1 if s=='GAIN' else -1
        want = sorted([(cid,)+t for cid,t in exp.items() if t[2]*sign>0], key=lambda x:(-sign*x[3], x[0]))
        got = [(i['courseId'], i['currentPrice'], i['basePrice'], Decimal(str(i['changeRate'])).quantize(Decimal('0.01'))) for i in after]
        match = got == [(w[0], w[1], w[2], w[3]) for w in want]
        ok &= match
        bmap = {i['courseId']:(i['currentPrice'],i['basePrice'],i['changeRate']) for i in before}
        amap = {i['courseId']:(i['currentPrice'],i['basePrice'],i['changeRate']) for i in after}
        diff = sorted(cid for cid in set(bmap)|set(amap) if bmap.get(cid)!=amap.get(cid))
        comp = [cid for cid in diff if st[cid]['cur']!=st[cid]['bas']]
        other = [cid for cid in diff if st[cid]['cur']==st[cid]['bas']]
        print(f'{p} {s}: before={len(before)} after={len(after)} after_matches_rule={match} changed={len(diff)} composition_changed={len(comp)} unexplained={other}')

st7 = sets(NOW_AFTER, 7)
st7_old = sets(NOW_AFTER, 7, old_window_days=3)
det_changed = []; det_fields = set(); det_mismatch = []
for f in sorted(os.listdir(f'{A}/detail')):
    a = json.load(open(f'{A}/detail/{f}')); b = json.load(open(f'{B}/detail/{f}'))
    cid = int(f.split('.')[0])
    v = st7[cid]
    want = None
    if a.get('latestPrice') is not None and v['bc'] not in (None, 0):
        want = rate_java(v['cc'], v['bc'])
    if a.get('changeRate') != want: det_mismatch.append((cid, a.get('changeRate'), want))
    if a != b:
        det_changed.append(cid)
        det_fields |= {k for k in set(a)|set(b) if a.get(k)!=b.get(k)}
o = st7_old
reason = {}
for cid in det_changed:
    comp = st7[cid]['cur'] != st7[cid]['bas']
    win = st7[cid]['bas'] != o[cid]['bas']
    reason[cid] = ('composition' if comp else '') + ('+window' if win else '')
print('detail: changed', len(det_changed), 'fields', det_fields, 'after_mismatch_vs_rule', det_mismatch[:5], len(det_mismatch))
from collections import Counter
print('  reasons', Counter(reason.values()))
print('  unexplained', [c for c,r in reason.items() if r==''])
sb = json.load(open(f'{B}/summary.json')); sa = json.load(open(f'{A}/summary.json'))
print('summary before', sb, '\n        after ', sa)
print('ALL_RANKINGS_MATCH_RULE', ok)
