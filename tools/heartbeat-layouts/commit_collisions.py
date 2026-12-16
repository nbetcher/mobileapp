#!/usr/bin/env python3
"""Check (recordVersion,totalSize) collisions across EVERY commit that touched the layout
inputs (including untagged dev commits). Usage: python -I commit_collisions.py per_commit.json per_tag.json"""
import json, sys
from collections import defaultdict
pc = json.load(open(sys.argv[1], encoding='utf-8'))
pt = json.load(open(sys.argv[2], encoding='utf-8'))
tag_hashes = {r['layout_hash'] for r in pt if r.get('emits_native_heartbeat')}
errs = [r for r in pc if 'error' in r]
print('errors', [(r['ref'][:9], r['error']) for r in errs])
by = defaultdict(dict)
for r in pc:
    if not r.get('emits_native_heartbeat'):
        continue
    bat = tuple((m['metric'], m['valueOffset'], m.get('scaleOffset')) for m in r['metrics'] if m['metric'].startswith('battery_'))
    by[(r['record_version'], r['total_size'])].setdefault(r['layout_hash'], {'bat': bat, 'commits': [], 'tagged': r['layout_hash'] in tag_hashes})['commits'].append((r['date'], r['commit']))
dev_only = set()
for k in sorted(by):
    v = by[k]
    bats = {json.dumps(x['bat']) for x in v.values()}
    flag = 'COLLISION' if len(v) > 1 else ''
    flag += ' BATTERY-DIFFERS' if len(bats) > 1 else ''
    print(k, len(v), flag)
    for h, x in v.items():
        print('   ', h, 'tagged' if x['tagged'] else 'DEV-ONLY', sorted(x['commits'])[0], '..', sorted(x['commits'])[-1], len(x['commits']))
        if len(bats) > 1:
            print('      ', x['bat'])

# For each (version,size) collision, does the full scale-field signature (offset,constant)
# distinguish the colliding layouts, and does a record of one pass the other's scale checks?
print('\n--- scale-signature analysis of collisions (all commits) ---')
recs = {}
for r in pc:
    if r.get('emits_native_heartbeat'):
        recs.setdefault(r['layout_hash'], r)
for k in sorted(by):
    v = by[k]
    if len(v) < 2:
        continue
    hs = list(v)
    for a in hs:
        for b in hs:
            if a == b:
                continue
            ra, rb = recs[a], recs[b]
            a_scale = {m['scaleOffset']: m['scale'] for m in ra['metrics'] if 'scaleOffset' in m}
            fails = [m['metric'] for m in rb['metrics'] if 'scaleOffset' in m and a_scale.get(m['scaleOffset']) != m['scale']]
            print(k, 'producer', ra['commit'], '-> validator', rb['commit'], 'scale checks not guaranteed to pass:', fails)
