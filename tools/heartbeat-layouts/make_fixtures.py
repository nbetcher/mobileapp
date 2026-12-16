#!/usr/bin/env python3
"""Synthesize golden heartbeat records for HeartbeatDecoderTest straight from heartbeat_layouts.json.

Usage: python -I make_fixtures.py <heartbeat_layouts.json> [<out HeartbeatFixtures.kt>]

Independent of generate_kotlin.py: records are packed from each layout's full metric list (allMetrics), every
non-battery value is filled with deterministic random data, and expected physical values are computed here from
the values written. The default output is pebble/src/commonTest/kotlin/coredevices/pebble/battery/HeartbeatFixtures.kt.
"""
import json
import os
import random
import string
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_OUT = os.path.join(HERE, '..', '..', 'pebble', 'src', 'commonTest', 'kotlin', 'coredevices', 'pebble',
                           'battery', 'HeartbeatFixtures.kt')
SIGNED_KINDS = {'SIGNED', 'SCALED_SIGNED'}
SCALE_CONSTANTS = {100, 1000}


def battery_values(i):
    return {
        'battery_soc_pct': 8734 - 7 * i,
        'battery_soc_pct_drop': 125 + i,
        'battery_soc_pct_min': 1234 + i,
        'battery_voltage': 4012 - i,
        'battery_voltage_delta': -37 - i,
        'battery_temp_c': -5250 + 13 * i,
        'battery_tte_s': 3_000_000_000 + i,
        'battery_charge_time_ms': 2_500_000_000 + i,
        'battery_discharge_duration_ms': 1_200_000 + i,
    }


class Fixture:
    def __init__(self, name, payload, expected=None, skip_reason=None):
        assert (expected is None) != (skip_reason is None), name
        self.name, self.payload, self.expected, self.skip_reason = name, bytes(payload), expected, skip_reason


def filler(rng):
    while True:
        v = rng.getrandbits(32)
        if v != 0 and (v & 0xFFFF) not in SCALE_CONSTANTS and (v >> 16) not in SCALE_CONSTANTS:
            return v


def metrics(L):
    return {m['metric']: m for m in L['allMetrics']}


def build(L, rng, values, fw, timestamp, utc):
    buf = bytearray(L['totalSize'])
    covered = set()

    def put(offset, data):
        assert not covered & set(range(offset, offset + len(data))), (L['layoutId'], offset)
        covered.update(range(offset, offset + len(data)))
        buf[offset:offset + len(data)] = data

    header = {h['name']: h for h in L['header']}
    put(header['version']['offset'], bytes([L['recordVersion']]))
    put(header['timestamp']['offset'], struct.pack('<Q', timestamp))
    put(header['build_id']['offset'], bytes(rng.getrandbits(8) for _ in range(header['build_id']['size'])))
    for m in L['allMetrics']:
        name, offset, size = m['metric'], m['valueOffset'], m['valueSize']
        if m['kind'] == 'STRING':
            if name == 'fw_version':
                raw = fw.encode('ascii') + b'\0'
            else:
                raw = ''.join(rng.choice(string.ascii_letters) for _ in range(rng.randrange(size))).encode() + b'\0'
            assert len(raw) <= size, (name, raw)
            put(offset, raw + bytes(size - len(raw)))
        else:
            assert size == 4, m
            if name in values:
                v = values[name]
            elif name == 'utc_offset_s':
                v = utc
            else:
                v = filler(rng)
            put(offset, struct.pack('<i' if m['kind'] in SIGNED_KINDS and v < 2 ** 31 else '<I', v))
        if 'scaleOffset' in m:
            put(m['scaleOffset'], struct.pack('<H', m['scale']))
    padding = {b for o, n in L['paddingRanges'] for b in range(o, o + n)}
    assert padding == set(range(L['totalSize'])) - covered, L['layoutId']
    return buf


def expected_sample(L, values, fw, timestamp, utc, layout_id=None):
    present = metrics(L)

    def raw(name):
        return values.get(name) if name in present else None

    def scaled(name):
        return None if name not in present else values[name] / present[name]['scale']

    has_data = (raw('battery_soc_pct') or 0) != 0 or (raw('battery_voltage') or 0) != 0
    socdrop_ok = L['layoutId'] != 'v1_s336'
    return dict(
        timestampSec=timestamp,
        utcOffsetSec=utc if 'utc_offset_s' in present else None,
        fwVersion=fw if 'fw_version' in present else None,
        layoutId=layout_id or L['layoutId'],
        socPct=scaled('battery_soc_pct') if has_data else None,
        socDropPct=scaled('battery_soc_pct_drop') if has_data and socdrop_ok else None,
        socMinPct=scaled('battery_soc_pct_min') if raw('battery_soc_pct_min') else None,
        voltageV=scaled('battery_voltage') if has_data else None,
        voltageDeltaV=scaled('battery_voltage_delta') if has_data else None,
        timeToEmptySec=raw('battery_tte_s') or None,
        chargeTimeMs=raw('battery_charge_time_ms'),
        dischargeTimeMs=raw('battery_discharge_duration_ms'),
        temperatureC=scaled('battery_temp_c') if raw('battery_temp_c') else None,
    )


def make(data):
    rng = random.Random(87)
    layouts = {L['layoutId']: L for L in data['layouts']}
    order = [L['layoutId'] for L in data['layouts']]
    fixtures = []

    def record(lid, i, values=None, fw=None, timestamp=None, utc=None):
        L = layouts[lid]
        values = battery_values(i) if values is None else values
        fw = (L['firmwareTags'][-1] if fw is None else fw) if L['fwVersionStringOffset'] is not None else None
        timestamp = 1_780_000_000 + 3600 * i if timestamp is None else timestamp
        utc = (-18000 if i % 2 else 19800) if utc is None else utc
        values = {k: v for k, v in values.items() if k in metrics(L)}
        buf = build(L, rng, values, fw, timestamp, utc)
        return buf, (L, values, fw, timestamp, utc)

    def decoded(name, buf, args, layout_id=None):
        fixtures.append(Fixture(name, buf, expected=expected_sample(*args, layout_id=layout_id)))

    def skipped(name, buf, reason):
        fixtures.append(Fixture(name, buf, skip_reason=reason))

    # One genuine record per tagged layout, fw_version = the layout's latest release tag.
    for i, lid in enumerate(order):
        buf, args = record(lid, i)
        decoded(f'layout_{lid}', buf, args)

    buf, args = record('v3_s573', 40, fw='v4.48.2-14-gabcdef0')
    decoded('fw_dev_build_suffix', buf, args)

    # v1_s480 and v1_s480_2 share size, version and battery offsets; fw tags and v1_s480's tail padding split them.
    assert order.index('v1_s480') < order.index('v1_s480_2')
    buf, args = record('v1_s480', 41, fw='v4.9.167')
    decoded('v1_s480_record_with_v1_s480_2_tag', buf, args, layout_id='v1_s480_2')
    buf, _ = record('v1_s480_2', 42, fw='v4.9.166')
    skipped('v1_s480_2_record_with_v1_s480_tag', buf, 'fw tag')
    buf, args = record('v1_s480', 43, fw='v4.9.166-2-gdeadbee')
    decoded('v1_s480_dev_build_matches_both', buf, args, layout_id='v1_s480')
    buf, args = record('v1_s480_2', 44, fw='v4.9.167-1-gcafe00')
    decoded('v1_s480_2_dev_build', buf, args)

    buf, _ = record('v1_s527', 45, fw='v4.32.0')
    assert data['tagToLayout']['v4.32.0'] != 'v1_s527'
    skipped('fw_tag_of_other_layout', buf, 'fw tag')

    assert layouts['v2_s523']['totalSize'] == layouts['v1_s523']['totalSize']
    buf, _ = record('v1_s523', 46)
    buf[0] = 2
    skipped('v1_s523_record_with_version_2', buf, 'fw tag')

    L = layouts['v3_s573']
    fw_off, fw_len = L['fwVersionStringOffset'], L['fwVersionStringLength']
    buf, _ = record('v3_s573', 47)
    buf[fw_off:fw_off + fw_len] = b'v' * fw_len
    skipped('fw_not_terminated', buf, 'fw_version not terminated')
    buf, _ = record('v3_s573', 48, fw='4.48.0')
    skipped('fw_without_v_prefix', buf, 'invalid fw_version')
    buf, _ = record('v3_s573', 49, fw='v4.48.0.1.2')
    skipped('fw_too_many_components', buf, 'invalid fw_version')
    buf, _ = record('v3_s573', 50, fw='')
    skipped('fw_empty', buf, 'invalid fw_version')

    buf, _ = record('v3_s573', 51)
    struct.pack_into('<H', buf, metrics(L)['battery_voltage']['scaleOffset'], 100)
    skipped('wrong_battery_scale', buf, 'scale mismatch')
    L = layouts['v1_s527']
    other = next(m for m in L['allMetrics'] if 'scaleOffset' in m and not m['metric'].startswith('battery_'))
    buf, _ = record('v1_s527', 52)
    struct.pack_into('<H', buf, other['scaleOffset'], other['scale'] - 1)
    skipped(f'wrong_{other["metric"]}_scale', buf, 'scale mismatch')

    buf, _ = record('v1_s560', 53)
    buf[3] = 1
    skipped('nonzero_header_padding', buf, 'non-zero padding')
    L = layouts['v1_s552']
    o, n = L['paddingRanges'][-1]
    assert o + n == L['totalSize']
    buf, _ = record('v1_s552', 54)
    buf[o + n - 1] = 0x40
    skipped('nonzero_trailing_padding', buf, 'non-zero padding')
    o, n = layouts['v1_s472']['paddingRanges'][2]
    buf, _ = record('v1_s472', 55)
    buf[o + 1] = 0x80
    skipped('nonzero_padding_after_scale', buf, 'non-zero padding')

    # Dev-only layouts: never decoded, also when a record satisfies a tagged layout as well.
    tagged_by_vs = {(L['recordVersion'], L['totalSize']): L for L in data['layouts']}
    for D in data['devOnlyLayouts']:
        key = (D['recordVersion'], D['totalSize'])
        dev_id = D['commits'][0]
        buf = bytearray(D['totalSize'])
        buf[0] = D['recordVersion']
        struct.pack_into('<Q', buf, 1 if D['packed'] else 8, 1_780_000_000)
        for o, c in D['scaleFields']:
            struct.pack_into('<H', buf, o, c)
        for b in D['battery']:
            struct.pack_into('<i', buf, b['valueOffset'], 4000 if b['metric'] == 'battery_voltage' else 50)
        skipped(f'dev_{dev_id}_signature_only', buf, 'dev-only')
        T = tagged_by_vs.get(key)
        if T is None:
            continue
        buf, _ = record(T['layoutId'], 60 + len(fixtures))
        reserved = {b for o, n in T['paddingRanges'] for b in range(o, o + n)}
        reserved |= {b for s in T['scaleFields'] for b in (s['scaleOffset'], s['scaleOffset'] + 1)}
        reserved |= set(range(T['fwVersionStringOffset'], T['fwVersionStringOffset'] + T['fwVersionStringLength']))
        tagged_scales = {s['scaleOffset']: s['scale'] for s in T['scaleFields']}
        for o, c in D['scaleFields']:
            if tagged_scales.get(o) == c:
                continue
            assert o not in reserved and o + 1 not in reserved, (dev_id, o)
            struct.pack_into('<H', buf, o, c)
        skipped(f'dev_{dev_id}_and_{T["layoutId"]}_both_match', buf, 'dev-only')

    sizes = {L['totalSize'] for L in data['layouts']} | {D['totalSize'] for D in data['devOnlyLayouts']}
    for n in (400, layouts['v3_s573']['totalSize'] - 1, layouts['v3_s573']['totalSize'] + 1):
        assert n not in sizes
    unknown = bytearray(400)
    unknown[0] = 1
    skipped('unknown_size', unknown, 'unknown size')
    buf, _ = record('v3_s573', 70)
    skipped('truncated_by_one_byte', buf[:-1], 'unknown size')
    skipped('extended_by_one_byte', buf + b'\0', 'unknown size')
    buf, _ = record('v3_s573', 71)
    buf[0] = 9
    skipped('unknown_version', buf, 'no layout for version')
    skipped('empty', b'', 'empty payload')
    skipped('one_byte', b'\x03', 'unknown size')
    skipped('header_only', bytes([3]) + bytes(28), 'unknown size')

    no_data = dict(battery_soc_pct=0, battery_voltage=0, battery_soc_pct_drop=55, battery_voltage_delta=-12,
                   battery_soc_pct_min=0, battery_temp_c=0, battery_tte_s=0, battery_charge_time_ms=1000,
                   battery_discharge_duration_ms=3_600_000)
    buf, args = record('v3_s573', 72, values=no_data)
    decoded('no_battery_data', buf, args)
    buf, args = record('v1_s507', 73, values=dict(no_data, battery_charge_time_ms=0))
    decoded('no_battery_data_packed_v1', buf, args)
    buf, args = record('v3_s573', 74, values=dict(battery_values(74), battery_soc_pct=0, battery_voltage=3700))
    decoded('soc_zero_with_voltage', buf, args)
    buf, args = record('v3_s579', 75, values=dict(battery_values(75), battery_voltage_delta=-2_000_000_000,
                                                   battery_temp_c=-1, battery_tte_s=0xFFFFFFFF))
    decoded('int32_and_uint32_extremes', buf, args)

    buf, _ = record('v3_s573', 76, timestamp=2 ** 63 + 5)
    skipped('timestamp_high_bit', buf, 'timestamp out of range')
    return fixtures


def kt_value(v):
    if v is None:
        return 'null'
    if isinstance(v, str):
        assert '"' not in v and '\\' not in v and '$' not in v
        return f'"{v}"'
    if isinstance(v, float):
        return repr(v)
    return str(v)


LONG_FIELDS = {'timestampSec', 'timeToEmptySec', 'chargeTimeMs', 'dischargeTimeMs'}


def kt_sample(s):
    lines = ['BatterySample(']
    for k, v in s.items():
        lit = kt_value(v)
        if k in LONG_FIELDS and v is not None:
            lit += 'L'
        lines.append(f'            {k} = {lit},')
    lines.append('        )')
    return '\n'.join(lines)


def kt_hex(payload):
    h = payload.hex()
    chunks = [h[i:i + 80] for i in range(0, len(h), 80)] or ['']
    return ' +\n            '.join(f'"{c}"' for c in chunks)


def render(fixtures):
    names = [f.name for f in fixtures]
    assert len(names) == len(set(names)), names
    items = []
    for f in fixtures:
        items.append('\n'.join([
            '    HeartbeatFixture(',
            f'        name = "{f.name}",',
            f'        payloadHex = {kt_hex(f.payload)},',
            f'        expected = {kt_sample(f.expected) if f.expected else "null"},',
            f'        skipReason = {kt_value(f.skip_reason)},',
            '    ),']))
    body = '\n'.join(items)
    return f'''// Generated by tools/heartbeat-layouts/make_fixtures.py from heartbeat_layouts.json. Do not edit.
package coredevices.pebble.battery

internal class HeartbeatFixture(
    val name: String,
    val payloadHex: String,
    val expected: BatterySample?,
    val skipReason: String?,
)

internal val heartbeatFixtures: List<HeartbeatFixture> = listOf(
{body}
)
'''


def main():
    if len(sys.argv) not in (2, 3):
        sys.exit(__doc__)
    out = sys.argv[2] if len(sys.argv) == 3 else os.path.normpath(DEFAULT_OUT)
    data = json.load(open(sys.argv[1], encoding='utf-8'))
    fixtures = make(data)
    with open(out, 'w', encoding='utf-8', newline='\n') as f:
        f.write(render(fixtures))
    print(f'wrote {out}: {len(fixtures)} fixtures', file=sys.stderr)


if __name__ == '__main__':
    main()
