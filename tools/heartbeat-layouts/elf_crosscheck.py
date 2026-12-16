#!/usr/bin/env python3
"""Cross-check a derived layout against DWARF in a release ELF.

Re-implements the essential logic of PebbleOS tools/analytics_heartbeat_layout.py
(find DW_TAG_structure_type 'native_heartbeat_record', read member offsets/sizes).

Usage: python -I elf_crosscheck.py <per_tag.json> <tag> [--json-out <results.json>] <elf> [<elf> ...]

With --json-out, one {tag, elf, layoutHash, match} entry per ELF is appended to the JSON list in
<results.json> (created if missing); finalize.py copies those entries into heartbeat_layouts.json.
"""
import json
import os
import site
import sys

# -I drops the user site dir; pyelftools was installed with pip --user, so add it explicitly.
sys.path.append(site.getusersitepackages())
from elftools.elf.elffile import ELFFile

STRUCT = 'native_heartbeat_record'


def name(die):
    a = die.attributes.get('DW_AT_name')
    if a is None:
        return None
    return a.value.decode() if isinstance(a.value, bytes) else str(a.value)


def strip(t):
    while t.tag in ('DW_TAG_typedef', 'DW_TAG_const_type', 'DW_TAG_volatile_type') and 'DW_AT_type' in t.attributes:
        t = t.get_DIE_from_attribute('DW_AT_type')
    return t


def type_size(t):
    t = strip(t)
    if 'DW_AT_byte_size' in t.attributes:
        return t.attributes['DW_AT_byte_size'].value
    if t.tag == 'DW_TAG_array_type':
        el = type_size(t.get_DIE_from_attribute('DW_AT_type'))
        n = 1
        for c in t.iter_children():
            if c.tag == 'DW_TAG_subrange_type':
                if 'DW_AT_count' in c.attributes:
                    n *= c.attributes['DW_AT_count'].value
                elif 'DW_AT_upper_bound' in c.attributes:
                    n *= c.attributes['DW_AT_upper_bound'].value + 1
        return el * n
    return None


def find_struct(elf):
    dw = elf.get_dwarf_info()
    found = []
    for cu in dw.iter_CUs():
        # quick filter: only CUs whose name looks like the analytics implementation
        top = cu.get_top_DIE()
        cu_name = name(top) or ''
        if 'analytics' not in cu_name:
            continue
        for die in top.iter_children():
            if die.tag == 'DW_TAG_structure_type' and name(die) == STRUCT and 'DW_AT_byte_size' in die.attributes:
                found.append((cu_name, die))
    return found


def members(die):
    out = []
    for c in die.iter_children():
        if c.tag != 'DW_TAG_member':
            continue
        loc = c.attributes['DW_AT_data_member_location'].value
        out.append((name(c), loc, type_size(c.get_DIE_from_attribute('DW_AT_type'))))
    return out


def expected_fields(rec):
    res = [(h['name'], h['offset'], h['size']) for h in rec['header']]
    for m in rec['metrics']:
        res.append(('metric_' + m['metric'], m['valueOffset'], m['valueSize']))
        if 'scaleOffset' in m:
            res.append(('metric_' + m['metric'] + '_scale', m['scaleOffset'], 2))
    return res


def main():
    args = sys.argv[1:]
    json_out = None
    if '--json-out' in args:
        i = args.index('--json-out')
        json_out = args[i + 1]
        del args[i:i + 2]
    per_tag = {r['ref']: r for r in json.load(open(args[0], encoding='utf-8'))}
    tag = args[1]
    rec = per_tag[tag]
    exp = expected_fields(rec)
    ok_all = True
    results = []
    for path in args[2:]:
        with open(path, 'rb') as f:
            elf = ELFFile(f)
            structs = find_struct(elf)
            if not structs:
                print(path, 'STRUCT NOT FOUND')
                ok_all = False
                results.append({'tag': tag, 'elf': os.path.basename(path), 'layoutHash': rec['layout_hash'],
                                'match': False})
                continue
            for cu_name, die in structs:
                size = die.attributes['DW_AT_byte_size'].value
                got = members(die)
                ok = (size == rec['total_size'] and got == exp)
                ok_all &= ok
                results.append({'tag': tag, 'elf': os.path.basename(path), 'layoutHash': rec['layout_hash'],
                                'match': ok})
                print(f"{path.split('/')[-1]} CU={cu_name} dwarf_size={size} derived_size={rec['total_size']} "
                      f"members={len(got)} expected={len(exp)} MATCH={ok}")
                if not ok:
                    for g, e in zip(got, exp):
                        if g != e:
                            print('   first mismatch dwarf', g, 'derived', e)
                            break
    print('ALL MATCH' if ok_all else 'MISMATCH')
    if json_out:
        prior = json.load(open(json_out, encoding='utf-8')) if os.path.exists(json_out) else []
        with open(json_out, 'w', encoding='utf-8') as f:
            json.dump(prior + results, f, indent=1)


if __name__ == '__main__':
    main()
