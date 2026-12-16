#!/usr/bin/env python3
"""Add dev-commit collision data, ELF cross-check results and decoder notes to heartbeat_layouts.json.

Usage: python -I finalize.py <heartbeat_layouts.json> <per_commit.json> [<elf_crosscheck.json>]

<elf_crosscheck.json> is the --json-out file written by elf_crosscheck.py.
"""
import json
import sys
from collections import OrderedDict, defaultdict

path, pc_path = sys.argv[1], sys.argv[2]
elf_path = sys.argv[3] if len(sys.argv) > 3 else None
d = json.load(open(path, encoding='utf-8'), object_pairs_hook=OrderedDict)
pc = json.load(open(pc_path, encoding='utf-8'))
tagged = {L['layoutHash']: L['layoutId'] for L in d['layouts']}

dev = OrderedDict()
for r in sorted((r for r in pc if r.get('emits_native_heartbeat')), key=lambda r: r['date']):
    h = r['layout_hash']
    if h in tagged:
        continue
    e = dev.setdefault(h, OrderedDict(
        layoutHash=h, recordVersion=r['record_version'], totalSize=r['total_size'], packed=r['struct_packed'],
        battery=[{k: m[k] for k in ('metric', 'kind', 'valueOffset', 'scaleOffset', 'scale') if k in m}
                 for m in r['metrics'] if m['metric'].startswith('battery_')],
        scaleFields=[[m['scaleOffset'], m['scale']] for m in r['metrics'] if 'scaleOffset' in m],
        commits=[]))
    e['commits'].append(r['commit'])

by_vs = defaultdict(list)
for L in d['layouts']:
    by_vs[(L['recordVersion'], L['totalSize'])].append(('tagged', L['layoutId'], L['scaleFields'], L['fields']))
for e in dev.values():
    by_vs[(e['recordVersion'], e['totalSize'])].append(('dev:' + ','.join(e['commits']), e['layoutHash'],
                                                        [{'scaleOffset': o, 'scale': s} for o, s in e['scaleFields']],
                                                        e['battery']))
coll = []
for (v, s), items in sorted(by_vs.items()):
    if len(items) < 2:
        continue
    sigs = {json.dumps([(x['scaleOffset'], x['scale']) for x in it[2]]) for it in items}
    bats = {json.dumps([(b['metric'], b['valueOffset'], b.get('scaleOffset')) for b in it[3]]) for it in items}
    coll.append(OrderedDict(recordVersion=v, totalSize=s, members=[it[0] + ' ' + it[1] for it in items],
                            batteryOffsetsIdentical=len(bats) == 1,
                            scaleSignaturesDistinct=len(sigs) == len(items)))

d['devOnlyLayouts'] = list(dev.values())
d['versionSizeCollisionsIncludingDevCommits'] = coll
hash_to_id = {L['layoutHash']: L['layoutId'] for L in d['layouts']}
if elf_path:
    d['elfDwarfCrossCheck'] = [OrderedDict(tag=e['tag'], elf=e['elf'], layout=hash_to_id.get(e['layoutHash']),
                                           match=e['match'])
                               for e in json.load(open(elf_path, encoding='utf-8'))]
else:
    print('warning: no ELF cross-check results given; elfDwarfCrossCheck left empty', file=sys.stderr)
    d['elfDwarfCrossCheck'] = []
d['notes'] = OrderedDict(
    header='uint8 version @0; uint64 timestamp (UTC seconds since epoch, little-endian); uint8 build_id[20] '
           '(GNU build-id of the firmware ELF). Packed layouts: offsets 0/1/9, metrics from 29. Unpacked '
           '(v4.9.158..v4.9.184): offsets 0/8/16, metrics from 36, natural ARM alignment, struct padded to 8.',
    scaleFields='Every *_scale uint16 is written with the compile-time scale constant from analytics.def '
                '(record->metric_<key>_scale = (scale)); value/scale gives the unit value.',
    padding='Record is memset to 0 before filling, so padding bytes in unpacked layouts are always 0.',
    validation='Accept only if: DLS tag 87 and system UUID; item size == totalSize; byte0 == recordVersion; '
               'every scaleFields entry (offset, constant) matches; every paddingRanges byte is 0 (unpacked '
               'layouts); otherwise skip. Battery values all 0 / soc 0 means no data.',
)
with open(path, 'w', encoding='utf-8') as f:
    json.dump(d, f, indent=1)
for c in coll:
    print(c)
print('dev-only layouts', len(dev))
