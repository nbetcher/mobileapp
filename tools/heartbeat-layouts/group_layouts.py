#!/usr/bin/env python3
"""Group per-tag layouts (output of derive_layouts.py) into distinct layouts and check keying.

Usage: python -I group_layouts.py <per_tag.json> <out heartbeat_layouts.json>
"""
import json
import sys
from collections import OrderedDict, defaultdict

per_tag = json.load(open(sys.argv[1], encoding='utf-8'))
OUT = sys.argv[2]

BATTERY_PREFIX = 'battery_'


def battery_sig(r):
    return tuple((m['metric'], m['kind'], m['valueOffset'], m.get('scaleOffset'), m.get('scale'))
                 for m in r['metrics'] if m['metric'].startswith(BATTERY_PREFIX))


def scale_sig(r):
    """All scale fields of the record: (offset, constant). This is what a validator can check."""
    return tuple((m['scaleOffset'], m['scale']) for m in r['metrics'] if 'scaleOffset' in m)


def padding_ranges(r):
    spans = [(h['offset'], h['size']) for h in r['header']]
    for m in r['metrics']:
        spans.append((m['valueOffset'], m['valueSize']))
        if 'scaleOffset' in m:
            spans.append((m['scaleOffset'], 2))
    spans.sort()
    gaps, cur = [], 0
    for o, n in spans:
        assert o >= cur, (r['ref'], o, cur)
        if o > cur:
            gaps.append([cur, o - cur])
        cur = o + n
    if cur < r['total_size']:
        gaps.append([cur, r['total_size'] - cur])
    return gaps


def metric_off(r, name):
    m = next((m for m in r['metrics'] if m['metric'] == name), None)
    return None if m is None else {'valueOffset': m['valueOffset'], 'kind': m['kind']}


layouts = OrderedDict()
errors = [r for r in per_tag if 'error' in r]
emitting = [r for r in per_tag if r.get('emits_native_heartbeat')]
non_emitting = [r['ref'] for r in per_tag if 'error' not in r and not r.get('emits_native_heartbeat')]
struct_but_no_dls = [r['ref'] for r in per_tag if r.get('impl_path') and not r.get('emits_native_heartbeat')]

for r in emitting:
    h = r['layout_hash']
    if h not in layouts:
        fw = next((m for m in r['metrics'] if m['metric'] == 'fw_version'), None)
        layouts[h] = OrderedDict(
            layoutId=None,
            layoutHash=h,
            recordVersion=r['record_version'],
            totalSize=r['total_size'],
            metricCount=r['metric_count'],
            packed=r['struct_packed'],
            packedAttr=r['struct_packed_attr'],
            packedAttrPosition=r['struct_packed_attr_position'],
            unpaddedSize=r['unpadded_size'],
            buildIdLen=r['build_id_expected_len'],
            header=r['header'],
            paddingRanges=padding_ranges(r),
            otherUsefulFields={n: metric_off(r, n) for n in ('utc_offset_s', 'uptime_s', 'last_reboot_reason',
                                                             'unexpected_reboot_count')},
            fwVersionStringOffset=fw['valueOffset'] if fw else None,
            fwVersionStringLength=fw['valueSize'] if fw else None,
            fields=[OrderedDict((k, m[k]) for k in
                                ('metric', 'kind', 'valueOffset', 'valueType', 'scaleOffset', 'scale')
                                if k in m)
                    for m in r['metrics'] if m['metric'].startswith(BATTERY_PREFIX)],
            scaleFields=[{'metric': m['metric'], 'scaleOffset': m['scaleOffset'], 'scale': m['scale']}
                         for m in r['metrics'] if 'scaleOffset' in m],
            allMetrics=[OrderedDict((k, m[k]) for k in
                                    ('metric', 'kind', 'valueOffset', 'valueSize', 'scaleOffset', 'scale', 'def_line')
                                    if k in m) for m in r['metrics']],
            defPath=r['def_path'], defBlob=r['def_blob'],
            implPath=r['impl_path'], implBlob=r['impl_blob'],
            structLine=r['struct_line'], versionLine=r['record_version_line'],
            dlsCreateSites=r['dls_create_sites'],
            firmwareTags=[], firstTagCommit=r['commit'], firstTagDate=r['date'],
        )
    layouts[h]['firmwareTags'].append(r['ref'])
    # invariants that must hold for every tag sharing a layout
    assert layouts[h]['recordVersion'] == r['record_version']
    assert not r['struct_has_conditionals'] and not r['def_has_preprocessor_directives'], r['ref']
    assert layouts[h]['packed'] == r['struct_packed'], r['ref']

# Stable ids: L<version>_<size>_<n>
seen = defaultdict(int)
for h, L in layouts.items():
    key = (L['recordVersion'], L['totalSize'])
    seen[key] += 1
    L['layoutId'] = f"v{L['recordVersion']}_s{L['totalSize']}" + (f"_{seen[key]}" if seen[key] > 1 else '')

# Keying analysis
by_vs = defaultdict(list)
for h, L in layouts.items():
    by_vs[(L['recordVersion'], L['totalSize'])].append(L)
collisions = []
for k, Ls in by_vs.items():
    if len(Ls) > 1:
        bsigs = {json.dumps(L['fields']) for L in Ls}
        collisions.append({'recordVersion': k[0], 'totalSize': k[1],
                           'layouts': [L['layoutId'] for L in Ls],
                           'batteryOffsetsIdentical': len(bsigs) == 1})

# Does the full scale-field signature disambiguate layouts that share (version,size)?
scale_sigs = defaultdict(list)
for h, L in layouts.items():
    scale_sigs[json.dumps([(s['scaleOffset'], s['scale']) for s in L['scaleFields']])].append(L['layoutId'])

# Cross-layout: can a record of layout A pass layout B's scale checks (same size)?
cross = []
Ls = list(layouts.values())
for a in Ls:
    for b in Ls:
        if a is b or a['totalSize'] != b['totalSize']:
            continue
        a_scale = {s['scaleOffset']: s['scale'] for s in a['scaleFields']}
        # A record produced under layout a: scale offsets in a hold constants, other bytes are data.
        # b's validator checks b's scaleOffsets. Count checks that would be guaranteed to pass
        # (b expects constant c at offset o and a writes the same constant there).
        guaranteed = [s for s in b['scaleFields'] if a_scale.get(s['scaleOffset']) == s['scale']]
        cross.append({'producer': a['layoutId'], 'validator': b['layoutId'],
                      'sameVersion': a['recordVersion'] == b['recordVersion'],
                      'bScaleChecks': len(b['scaleFields']),
                      'guaranteedPass': len(guaranteed),
                      'notGuaranteed': [s['metric'] for s in b['scaleFields']
                                        if a_scale.get(s['scaleOffset']) != s['scale']]})

summary = OrderedDict(
    source='derived by fwtools/derive_layouts.py + group_layouts.py from git tags of coredevices/PebbleOS',
    endianness='little',
    dlsTag=87,
    layouts=list(layouts.values()),
    versionSizeCollisions=collisions,
    scaleSignatureGroups=scale_sigs,
    crossValidation=cross,
    tagToLayout={t: L['layoutId'] for L in layouts.values() for t in L['firmwareTags']},
    tagsWithErrors=[{'ref': r['ref'], 'error': r['error']} for r in errors],
    tagsWithoutNativeHeartbeat=non_emitting,
    tagsWithStructButNoDlsSession=struct_but_no_dls,
)
with open(OUT, 'w', encoding='utf-8') as f:
    json.dump(summary, f, indent=1)

for L in layouts.values():
    print(L['layoutId'], L['layoutHash'], 'n_metrics', L['metricCount'], 'fw', L['fwVersionStringOffset'],
          L['fwVersionStringLength'], 'tags', L['firmwareTags'][0], '..', L['firmwareTags'][-1], len(L['firmwareTags']))
    print('   ', [(f['metric'], f['valueOffset'], f.get('scaleOffset'), f.get('scale')) for f in L['fields']])
print('collisions', json.dumps(collisions))
print('scale sig groups with >1 layout', {k: v for k, v in scale_sigs.items() if len(v) > 1})
for c in cross:
    print('cross', c)
print('errors', summary['tagsWithErrors'])
print('struct but no dls', struct_but_no_dls)
