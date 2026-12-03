import json, os, sys, statistics
d = sys.argv[1]; tags = sys.argv[2:]
names = ['list','summary','ranking_gain','ranking_loss','source_comparison','detail','prices']
def cpu(tag, who):
    vals=[float(l.split()[1].rstrip('%')) for l in open(f"{d}/stats-{tag}.txt") if who in l]
    return f"{statistics.mean(vals):.0f}%" if vals else "-"
print("| run | req/s | fail | home p50 | home p95 | home p99 | detail p95 | MySQL CPU | backend CPU |")
print("|---|---|---|---|---|---|---|---|---|")
rows={}
for t in tags:
    p=f"{d}/step-{t}.json"
    if not os.path.exists(p): continue
    m=json.load(open(p))['metrics']; rows[t]=m
    h=m['home_page_ms']['values']; de=m['detail_page_ms']['values']
    print(f"| {t} | {m['http_reqs']['values']['rate']:.1f} | {m['failed']['values']['rate']*100:.1f}% | {h['p(50)']:.0f} | {h['p(95)']:.0f} | {h['p(99)']:.0f} | {de['p(95)']:.0f} | {cpu(t,'mysql')} | {cpu(t,'backend')} |")
print()
print("| run | " + " | ".join(names) + " |  (p95 ms)")
for t,m in rows.items():
    print(f"| {t} | " + " | ".join(f"{m[f'http_req_duration{{name:{n}}}']['values']['p(95)']:.0f}" for n in names) + " |")
