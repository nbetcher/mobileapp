#!/usr/bin/env python3
"""Generate HeartbeatLayouts.kt (the on-device heartbeat decoder table) from heartbeat_layouts.json.

Usage: python -I generate_kotlin.py <heartbeat_layouts.json> [<out HeartbeatLayouts.kt>]

The default output is pebble/src/commonMain/kotlin/coredevices/pebble/battery/HeartbeatLayouts.kt in this repo.
Every assumption the decoder makes about the JSON is checked here; the script fails instead of emitting a
table it cannot vouch for.
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_OUT = os.path.join(HERE, '..', '..', 'pebble', 'src', 'commonMain', 'kotlin', 'coredevices', 'pebble',
                           'battery', 'HeartbeatLayouts.kt')

# metric -> (Kotlin property, expected kind, expected value type)
BATTERY_METRICS = {
    'battery_soc_pct': ('soc', 'SCALED_UNSIGNED', 'uint32_t'),
    'battery_soc_pct_drop': ('socDrop', 'SCALED_UNSIGNED', 'uint32_t'),
    'battery_soc_pct_min': ('socMin', 'SCALED_UNSIGNED', 'uint32_t'),
    'battery_voltage': ('voltage', 'SCALED_UNSIGNED', 'uint32_t'),
    'battery_voltage_delta': ('voltageDelta', 'SCALED_SIGNED', 'int32_t'),
    'battery_temp_c': ('temperature', 'SCALED_SIGNED', 'int32_t'),
    'battery_tte_s': ('timeToEmptyOffset', 'UNSIGNED', 'uint32_t'),
    'battery_charge_time_ms': ('chargeTimeOffset', 'TIMER', 'uint32_t'),
    'battery_discharge_duration_ms': ('dischargeTimeOffset', 'TIMER', 'uint32_t'),
}
SCALED_PROPS = ['soc', 'socDrop', 'socMin', 'voltage', 'voltageDelta', 'temperature']
OFFSET_PROPS = ['timeToEmptyOffset', 'chargeTimeOffset', 'dischargeTimeOffset']
# battery_soc_pct_drop was computed with an inverted formula in these releases.
UNRELIABLE_SOC_DROP_TAGS = {'v4.9.158', 'v4.9.159'}
HEADER = [('version', 'uint8_t', 1), ('timestamp', 'uint64_t', 8), ('build_id', 'uint8_t', 20)]


class LayoutError(Exception):
    pass


def check(cond, msg):
    if not cond:
        raise LayoutError(msg)


def in_bounds(lid, size, offset, length, what):
    check(offset is not None and 0 <= offset and offset + length <= size,
          f'{lid}: {what} at {offset} (+{length}) outside record of {size} bytes')


def tagged_layout(L):
    lid, size = L['layoutId'], L['totalSize']
    check(isinstance(L['recordVersion'], int) and 0 <= L['recordVersion'] <= 255, f'{lid}: bad recordVersion')
    header = [(h['name'], h['type'], h['size']) for h in L['header']]
    check(header == HEADER, f'{lid}: unexpected header {header}')
    hoff = {h['name']: h['offset'] for h in L['header']}
    check(hoff['version'] == 0, f'{lid}: version not at offset 0')
    expected_ts = 1 if L['packed'] else 8
    check(hoff['timestamp'] == expected_ts, f'{lid}: timestamp at {hoff["timestamp"]}, expected {expected_ts}')

    utc = L['otherUsefulFields'].get('utc_offset_s')
    if utc is not None:
        check(utc['kind'] == 'SIGNED', f'{lid}: utc_offset_s kind {utc["kind"]}')
        in_bounds(lid, size, utc['valueOffset'], 4, 'utc_offset_s')
    fw_off, fw_len = L['fwVersionStringOffset'], L['fwVersionStringLength']
    check((fw_off is None) == (fw_len is None), f'{lid}: fw_version offset/length mismatch')
    if fw_off is not None:
        check(fw_len > 1, f'{lid}: fw_version length {fw_len}')
        in_bounds(lid, size, fw_off, fw_len, 'fw_version')

    props = {}
    for f in L['fields']:
        spec = BATTERY_METRICS.get(f['metric'])
        if spec is None:
            print(f'note: {lid}: battery metric {f["metric"]} not decoded', file=sys.stderr)
            continue
        prop, kind, vtype = spec
        check(f['kind'] == kind and f['valueType'] == vtype,
              f'{lid}: {f["metric"]} is {f["kind"]}/{f["valueType"]}, expected {kind}/{vtype}')
        check(prop not in props, f'{lid}: duplicate {f["metric"]}')
        in_bounds(lid, size, f['valueOffset'], 4, f['metric'])
        if prop in SCALED_PROPS:
            check(f.get('scaleOffset') is not None and f.get('scale', 0) > 0, f'{lid}: {f["metric"]} scale missing')
            check(any(s['scaleOffset'] == f['scaleOffset'] and s['scale'] == f['scale'] for s in L['scaleFields']),
                  f'{lid}: {f["metric"]} scale not listed in scaleFields')
            props[prop] = (f['valueOffset'], f['scale'])
        else:
            props[prop] = f['valueOffset']

    scale_pairs = [(s['scaleOffset'], s['scale']) for s in L['scaleFields']]
    check(scale_pairs, f'{lid}: no scale fields')
    for o, c in scale_pairs:
        in_bounds(lid, size, o, 2, 'scale field')
        check(0 < c <= 0xFFFF, f'{lid}: scale constant {c} does not fit uint16')
    padding = [tuple(p) for p in L['paddingRanges']]
    check(not (L['packed'] and padding), f'{lid}: packed layout with padding')
    pad_bytes = set()
    for o, n in padding:
        in_bounds(lid, size, o, n, 'padding')
        pad_bytes.update(range(o, o + n))
    check(len(pad_bytes) + L['unpaddedSize'] == size, f'{lid}: padding does not cover {size - L["unpaddedSize"]} bytes')
    check(not any(o in pad_bytes or o + 1 in pad_bytes for o, _ in scale_pairs), f'{lid}: scale field in padding')

    tags = set(L['firmwareTags'])
    unreliable_drop = bool(tags & UNRELIABLE_SOC_DROP_TAGS)
    check(not unreliable_drop or tags <= UNRELIABLE_SOC_DROP_TAGS,
          f'{lid}: mixes releases with and without the inverted soc drop formula')
    return dict(
        id=lid, recordVersion=L['recordVersion'], totalSize=size, packed=L['packed'],
        timestampOffset=hoff['timestamp'], utcOffsetOffset=utc['valueOffset'] if utc else None,
        fwVersionOffset=fw_off, fwVersionLength=fw_len, socDropReliable=not unreliable_drop,
        props=props, scaleFields=scale_pairs, paddingRanges=padding, tags=L['firmwareTags'],
    )


def dev_signature(D):
    check(D['commits'], f'dev layout {D["layoutHash"]} without commits')
    did = f'dev_{D["commits"][0]}'
    pairs = [tuple(p) for p in D['scaleFields']]
    # An empty signature would match (and so mask) every record of this version and size.
    check(pairs, f'{did}: dev layout without scale fields')
    for o, c in pairs:
        in_bounds(did, D['totalSize'], o, 2, 'scale field')
        check(0 < c <= 0xFFFF, f'{did}: scale constant {c} does not fit uint16')
    return dict(id=did, recordVersion=D['recordVersion'], totalSize=D['totalSize'], scaleFields=pairs,
                commits=D['commits'])


def collision_report(tagged, dev):
    """For each tagged/dev pair sharing (version, size): can a genuine tagged record pass the dev signature?"""
    for t in tagged:
        t_scale = dict(t['scaleFields'])
        t_pad = {b for o, n in t['paddingRanges'] for b in range(o, o + n)}
        for d in dev:
            if (d['recordVersion'], d['totalSize']) != (t['recordVersion'], t['totalSize']):
                continue
            blockers = [o for o, c in d['scaleFields']
                        if (o in t_scale and t_scale[o] != c) or o in t_pad or o + 1 in t_pad]
            verdict = (f'never matches (dev scale offsets {blockers[:4]} are tagged padding/other scales)'
                       if blockers else 'only matches if data bytes equal the dev scale constants')
            print(f'collision {t["id"]} vs {d["id"]}: a {t["id"]} record {verdict}', file=sys.stderr)


def kt_opt(v):
    return 'null' if v is None else str(v)


def kt_int_pairs(pairs, indent):
    if not pairs:
        return 'intArrayOf()'
    flat = [f'{a}, {b},' for a, b in pairs]
    lines = [' '.join(flat[i:i + 8]) for i in range(0, len(flat), 8)]
    pad = ' ' * indent
    return 'intArrayOf(\n' + ''.join(f'{pad}    {l}\n' for l in lines) + f'{pad})'


def kt_tagged(t):
    p = t['props']
    ind = ' ' * 8
    out = [f'{ind}HeartbeatLayout(',
           f'{ind}    id = "{t["id"]}",',
           f'{ind}    recordVersion = {t["recordVersion"]},',
           f'{ind}    totalSize = {t["totalSize"]},',
           f'{ind}    packed = {"true" if t["packed"] else "false"},',
           f'{ind}    fields = HeartbeatFields(',
           f'{ind}        timestampOffset = {t["timestampOffset"]},',
           f'{ind}        utcOffsetOffset = {kt_opt(t["utcOffsetOffset"])},',
           f'{ind}        fwVersionOffset = {kt_opt(t["fwVersionOffset"])},',
           f'{ind}        fwVersionLength = {kt_opt(t["fwVersionLength"])},']
    for prop in SCALED_PROPS:
        v = p.get(prop)
        out.append(f'{ind}        {prop} = ' + ('null' if v is None else f'ScaledField({v[0]}, {v[1]})') + ',')
    out.append(f'{ind}        socDropReliable = {"true" if t["socDropReliable"] else "false"},')
    for prop in OFFSET_PROPS:
        out.append(f'{ind}        {prop} = {kt_opt(p.get(prop))},')
    out += [f'{ind}    ),',
            f'{ind}    scaleFields = {kt_int_pairs(t["scaleFields"], 12)},',
            f'{ind}    paddingRanges = {kt_int_pairs(t["paddingRanges"], 12)},',
            f'{ind}),']
    return '\n'.join(out)


def kt_dev(d):
    ind = ' ' * 8
    return '\n'.join([
        f'{ind}DevLayoutSignature(',
        f'{ind}    id = "{d["id"]}",',
        f'{ind}    recordVersion = {d["recordVersion"]},',
        f'{ind}    totalSize = {d["totalSize"]},',
        f'{ind}    scaleFields = {kt_int_pairs(d["scaleFields"], 12)},',
        f'{ind}),'])


def render(tagged, dev, tag_to_layout):
    tag_lines = '\n'.join(f'        "{k}" to "{v}",' for k, v in tag_to_layout.items())
    return f'''// Generated by tools/heartbeat-layouts/generate_kotlin.py from heartbeat_layouts.json. Do not edit.
package coredevices.pebble.battery

internal data class ScaledField(val valueOffset: Int, val scale: Int)

internal data class HeartbeatFields(
    val timestampOffset: Int,
    val utcOffsetOffset: Int?,
    val fwVersionOffset: Int?,
    val fwVersionLength: Int?,
    val soc: ScaledField?,
    val socDrop: ScaledField?,
    val socMin: ScaledField?,
    val voltage: ScaledField?,
    val voltageDelta: ScaledField?,
    val temperature: ScaledField?,
    val socDropReliable: Boolean,
    val timeToEmptyOffset: Int?,
    val chargeTimeOffset: Int?,
    val dischargeTimeOffset: Int?,
)

internal class HeartbeatLayout(
    val id: String,
    val recordVersion: Int,
    val totalSize: Int,
    val packed: Boolean,
    val fields: HeartbeatFields,
    /** (offset, uint16 constant) pairs. */
    val scaleFields: IntArray,
    /** (offset, length) pairs of always-zero bytes. */
    val paddingRanges: IntArray,
)

/** Untagged development-build layout; only its scale signature is known and it is never decoded. */
internal class DevLayoutSignature(
    val id: String,
    val recordVersion: Int,
    val totalSize: Int,
    /** (offset, uint16 constant) pairs. */
    val scaleFields: IntArray,
)

internal object HeartbeatLayouts {{
    val tagged: List<HeartbeatLayout> = listOf(
{chr(10).join(kt_tagged(t) for t in tagged)}
    )

    val devOnly: List<DevLayoutSignature> = listOf(
{chr(10).join(kt_dev(d) for d in dev)}
    )

    val tagToLayout: Map<String, String> = mapOf(
{tag_lines}
    )
}}
'''


def main():
    if len(sys.argv) not in (2, 3):
        sys.exit(__doc__)
    src = sys.argv[1]
    out = sys.argv[2] if len(sys.argv) == 3 else os.path.normpath(DEFAULT_OUT)
    data = json.load(open(src, encoding='utf-8'))
    try:
        check(data.get('endianness') == 'little', 'expected little-endian records')
        tagged = [tagged_layout(L) for L in data['layouts']]
        dev = [dev_signature(D) for D in data['devOnlyLayouts']]
        ids = [t['id'] for t in tagged] + [d['id'] for d in dev]
        check(len(ids) == len(set(ids)), f'duplicate layout ids {ids}')
        tag_to_layout = data['tagToLayout']
        tagged_ids = {t['id'] for t in tagged}
        for tag, lid in tag_to_layout.items():
            check(lid in tagged_ids, f'tag {tag} maps to unknown layout {lid}')
        for t in tagged:
            for tag in t['tags']:
                check(tag_to_layout.get(tag) == t['id'], f'tag {tag} not mapped to {t["id"]}')
    except LayoutError as e:
        sys.exit(f'error: {e}')
    collision_report(tagged, dev)
    with open(out, 'w', encoding='utf-8', newline='\n') as f:
        f.write(render(tagged, dev, tag_to_layout))
    print(f'wrote {out}: {len(tagged)} tagged layouts, {len(dev)} dev-only signatures, {len(tag_to_layout)} tags',
          file=sys.stderr)


if __name__ == '__main__':
    main()
