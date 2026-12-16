#!/usr/bin/env python3
"""Derive the native_heartbeat_record byte layout for every git tag of PebbleOS.

Usage: python -I derive_layouts.py <path-to-PebbleOS-clone> <out-json> [refs...]

Reads sources only via `git show <tag>:<path>` (never checks out or builds anything).
For each tag:
  * locates the C file that defines `struct native_heartbeat_record`
  * parses the struct header fields (before the X-macro include) and the per-kind
    X-macro field bodies used inside the struct (so changes in macro sizes are caught)
  * resolves the included analytics.def path and parses its entries (any preprocessor
    directive inside the def is reported, as it would make layouts conditional)
  * resolves BUILD_ID_EXPECTED_LEN, HEARTBEAT_RECORD_VERSION, DLS tag value and the
    dls_create() site for DlsSystemTagAnalyticsNativeHeartbeat
  * computes the offset of every field and the total packed size.
"""
import ast
import hashlib
import json
import re
import subprocess
import sys
from collections import OrderedDict

REPO = sys.argv[1]
OUT = sys.argv[2]
REFS = sys.argv[3:]

TYPE_SIZES = {
    'uint8_t': 1, 'int8_t': 1, 'char': 1, 'bool': 1,
    'uint16_t': 2, 'int16_t': 2,
    'uint32_t': 4, 'int32_t': 4, 'float': 4,
    'uint64_t': 8, 'int64_t': 8, 'time_t': None,  # time_t deliberately unknown
}
PACKED_ATTR = r'(?:PBL_PACKED|PACKED|__attribute__\s*\(\(\s*_?_?packed_?_?\s*\)\))'
STRUCT_RE = re.compile(r'(' + PACKED_ATTR + r'\s*)?struct\s+(' + PACKED_ATTR + r'\s+)?native_heartbeat_record\s*\{')
# arm-none-eabi (AAPCS) natural alignment of the scalar types used in the record
ALIGN_ARM_EABI = {'uint8_t': 1, 'int8_t': 1, 'char': 1, 'bool': 1, 'uint16_t': 2, 'int16_t': 2,
                  'uint32_t': 4, 'int32_t': 4, 'float': 4, 'uint64_t': 8, 'int64_t': 8}
KINDS = ['UNSIGNED', 'SIGNED', 'SCALED_UNSIGNED', 'SCALED_SIGNED', 'TIMER', 'STRING']


def git(*args, check=True):
    r = subprocess.run(['git', '-C', REPO, *args], capture_output=True)
    if check and r.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)}: {r.stderr.decode(errors='replace')}")
    return r.stdout.decode('utf-8', errors='replace')


def show(ref, path):
    return git('show', f'{ref}:{path}')


def blob_id(ref, path):
    return git('rev-parse', f'{ref}:{path}').strip()


def strip_comments(src):
    src = re.sub(r'/\*.*?\*/', lambda m: ' ' * 0 + '\n' * m.group(0).count('\n'), src, flags=re.S)
    src = re.sub(r'//[^\n]*', '', src)
    return src


def join_continuations(src):
    return re.sub(r'\\\r?\n', ' ', src)


_BINOPS = {ast.Add: lambda a, b: a + b, ast.Sub: lambda a, b: a - b, ast.Mult: lambda a, b: a * b}


def _eval_node(node):
    if isinstance(node, ast.Constant) and type(node.value) is int:
        return node.value
    if isinstance(node, ast.BinOp) and type(node.op) in _BINOPS:
        return _BINOPS[type(node.op)](_eval_node(node.left), _eval_node(node.right))
    if isinstance(node, ast.UnaryOp) and isinstance(node.op, ast.USub):
        return -_eval_node(node.operand)
    raise ValueError(f'unsupported expression node {ast.dump(node)}')


def eval_int(expr, defines):
    expr = expr.strip()
    for k, v in defines.items():
        expr = re.sub(r'\b%s\b' % re.escape(k), str(v), expr)
    if not re.fullmatch(r'[0-9()+\-* ]+', expr):
        raise ValueError(f'cannot evaluate {expr!r}')
    return _eval_node(ast.parse(expr, mode='eval').body)


def parse_decls(body, defines, key=None):
    """Parse 'type name[len];' declarations. Returns list of (name, type, size, count)."""
    out = []
    for decl in body.split(';'):
        decl = ' '.join(decl.split())
        if not decl:
            continue
        m = re.fullmatch(r'(?:const )?(\w+) (\w+(?: ?## ?\w+)*)(?: ?\[(.+)\])?', decl)
        if not m:
            raise ValueError(f'unparsed decl {decl!r}')
        typ, name, arr = m.group(1), m.group(2).replace(' ', ''), m.group(3)
        if typ not in TYPE_SIZES or TYPE_SIZES[typ] is None:
            raise ValueError(f'unknown type {typ} in {decl!r}')
        count = eval_int(arr, defines) if arr is not None else 1
        out.append((name, typ, TYPE_SIZES[typ], count))
    return out


def analyze_ref(ref):
    info = OrderedDict(ref=ref)
    info['commit'] = git('rev-parse', '--short=9', f'{ref}^{{commit}}').strip()
    info['date'] = git('log', '-1', '--format=%cs', f'{ref}^{{commit}}').strip()
    paths = git('ls-tree', '-r', '--name-only', ref).splitlines()
    pathset = set(paths)

    # DLS tag value
    dls_vals = {}
    for p in paths:
        if p.endswith('data_logging_service.h'):
            m = re.search(r'DlsSystemTagAnalyticsNativeHeartbeat\s*=\s*(\d+)', show(ref, p))
            if m:
                dls_vals[p] = int(m.group(1))
    info['dls_tag_defs'] = dls_vals

    # Candidate implementation files
    cands = [p for p in paths if 'analytics' in p.lower() and p.endswith('.c')
             and not p.startswith(('tests/', 'tools/')) and '/tests/' not in p]
    impl = []
    dls_create_sites = []
    for p in cands:
        s = show(ref, p)
        if STRUCT_RE.search(s):
            impl.append((p, s))
        elif re.search(r'native_heartbeat_record\s*\{', s):
            raise RuntimeError(f'{ref}: unrecognised struct declaration form in {p}')
        for m in re.finditer(r'dls_create\s*\(\s*DlsSystemTagAnalyticsNativeHeartbeat[^;]*;', s, re.S):
            line = s[:m.start()].count('\n') + 1
            dls_create_sites.append({'path': p, 'line': line, 'call': ' '.join(m.group(0).split())})
    info['dls_create_sites'] = dls_create_sites
    if not impl:
        info['emits_native_heartbeat'] = False
        return info
    if len(impl) != 1:
        raise RuntimeError(f'{ref}: multiple struct definitions {[p for p, _ in impl]}')
    impl_path, src = impl[0]
    info['impl_path'] = impl_path
    info['impl_blob'] = blob_id(ref, impl_path)
    info['emits_native_heartbeat'] = bool(dls_create_sites) and bool(dls_vals)

    # BUILD_ID_EXPECTED_LEN
    bid = {}
    for p in paths:
        if p.endswith('build_id.h'):
            m = re.search(r'#\s*define\s+BUILD_ID_EXPECTED_LEN\s+\(?\s*(\d+)\s*\)?', show(ref, p))
            if m:
                bid[p] = int(m.group(1))
    if len(set(bid.values())) != 1:
        raise RuntimeError(f'{ref}: ambiguous BUILD_ID_EXPECTED_LEN {bid}')
    info['build_id_expected_len'] = next(iter(bid.values()))
    info['build_id_expected_len_src'] = sorted(bid)

    m = re.search(r'#\s*define\s+(NATIVE_)?HEARTBEAT_RECORD_VERSION\s+(\d+)', src)
    info['record_version'] = int(m.group(2))
    info['record_version_line'] = src[:m.start()].count('\n') + 1
    info['record_version_macro'] = (m.group(1) or '') + 'HEARTBEAT_RECORD_VERSION'

    # Struct body
    m = STRUCT_RE.search(src)
    info['struct_line'] = src[:m.start()].count('\n') + 1
    info['struct_packed_attr'] = (m.group(1) or m.group(2) or '').strip()
    info['struct_packed_attr_position'] = 'before_struct_keyword' if m.group(1) else (
        'between_struct_and_tag' if m.group(2) else 'none')
    # GCC ignores an attribute placed before the `struct` keyword in a declaration with no
    # declarator (see PebbleOS commit fac6968e0); only the struct-tag position is honoured.
    info['struct_packed'] = bool(m.group(2))
    packed = info['struct_packed']
    end = src.index('\n};', m.end())
    body = join_continuations(src[m.end():end])
    info['struct_has_conditionals'] = bool(re.search(r'^\s*#\s*(if|ifdef|ifndef|elif|else)\b', body, re.M))
    first_def = body.index('#define')
    header_txt = strip_comments(body[:first_def])
    defines = {'BUILD_ID_EXPECTED_LEN': info['build_id_expected_len']}
    hdr = parse_decls(header_txt, defines)
    info['header'] = [{'name': n, 'type': t, 'size': s * c} for n, t, s, c in hdr]

    # Macro bodies inside the struct
    macros = {}
    for mm in re.finditer(r'#\s*define\s+PBL_ANALYTICS_METRIC_DEFINE_(\w+)\(([^)]*)\)([^\n]*)', body):
        kind, args, mbody = mm.group(1), [a.strip() for a in mm.group(2).split(',')], mm.group(3)
        macros[kind] = (args, ' '.join(mbody.split()))
    if set(macros) != set(KINDS):
        raise RuntimeError(f'{ref}: unexpected macro kinds {sorted(macros)}')
    info['struct_macros'] = {k: v[1] for k, v in macros.items()}
    inc = re.search(r'#\s*include\s*[<"]([^>"]*analytics\.def)[>"]', body).group(1)
    def_candidates = [p for p in paths if p.endswith('/' + inc) or p == inc]
    if len(def_candidates) != 1:
        raise RuntimeError(f'{ref}: cannot resolve def include {inc}: {def_candidates}')
    def_path = def_candidates[0]
    info['def_include'] = inc
    info['def_path'] = def_path
    info['def_blob'] = blob_id(ref, def_path)
    dsrc = show(ref, def_path)
    info['def_has_preprocessor_directives'] = bool(re.search(r'^\s*#', dsrc, re.M))
    dclean = strip_comments(join_continuations(dsrc))
    entries = []
    for em in re.finditer(r'PBL_ANALYTICS_METRIC_DEFINE_(\w+)\s*\(([^)]*)\)', dclean):
        kind = em.group(1)
        args = [a.strip() for a in em.group(2).split(',')]
        line = dclean[:em.start()].count('\n') + 1
        entries.append((kind, args, line))
    leftover = re.sub(r'PBL_ANALYTICS_METRIC_DEFINE_\w+\s*\([^)]*\)', '', dclean).strip()
    if leftover:
        raise RuntimeError(f'{ref}: unparsed def content {leftover[:200]!r}')

    # Compute layout
    fields = []
    off = 0
    max_align = 1

    def place(off, typ):
        nonlocal max_align
        if packed:
            return off
        a = ALIGN_ARM_EABI[typ]
        max_align = max(max_align, a)
        return (off + a - 1) // a * a

    for h in info['header']:
        off = place(off, h['type'])
        fields.append({'name': h['name'], 'offset': off, 'size': h['size'], 'type': h['type']})
        h['offset'] = off
        off += h['size']
    metrics = []
    for kind, args, line in entries:
        margs, mbody = macros[kind]
        sub = dict(zip(margs, args))
        key = sub['key']
        # Expand macro body textually
        text = mbody
        for a, v in sub.items():
            text = re.sub(r'\b%s\b' % re.escape(a), v, text)
        text = text.replace(' ## ', '##').replace('##', '')
        decls = parse_decls(text, defines)
        m_entry = {'metric': key, 'kind': kind, 'def_line': line}
        if kind.startswith('SCALED'):
            m_entry['scale'] = int(sub['scale'])
        if kind == 'STRING':
            m_entry['len'] = int(sub['len'])
        for n, t, s, c in decls:
            off = place(off, t)
            fields.append({'name': n, 'offset': off, 'size': s * c, 'type': t})
            if n == f'metric_{key}':
                m_entry['valueOffset'] = off
                m_entry['valueType'] = t if c == 1 else f'{t}[{c}]'
                m_entry['valueSize'] = s * c
            elif n == f'metric_{key}_scale':
                m_entry['scaleOffset'] = off
                m_entry['scaleType'] = t
            else:
                raise RuntimeError(f'{ref}: unexpected field {n}')
            off += s * c
        metrics.append(m_entry)
    info['metrics'] = metrics
    info['unpadded_size'] = sum(f['size'] for f in fields)
    off = (off + max_align - 1) // max_align * max_align
    info['total_size'] = off
    info['metric_count'] = len(metrics)
    # Signature of the full layout
    sig = json.dumps([(f['name'], f['offset'], f['size'], f['type']) for f in fields])
    info['layout_hash'] = hashlib.sha256(sig.encode()).hexdigest()[:16]
    # static_assert on packing?
    info['has_static_assert_packed'] = 'must be packed' in src
    return info


def main():
    refs = REFS or [l.split()[0] for l in git('for-each-ref', '--sort=creatordate',
                                               '--format=%(refname:short)', 'refs/tags').splitlines()]
    results = []
    for r in refs:
        try:
            results.append(analyze_ref(r))
        except Exception as e:  # report, never guess
            results.append({'ref': r, 'error': str(e)})
        print(r, results[-1].get('record_version'), results[-1].get('total_size'),
              results[-1].get('layout_hash'), results[-1].get('error', ''), file=sys.stderr)
    with open(OUT, 'w', encoding='utf-8') as f:
        json.dump(results, f, indent=1)


if __name__ == '__main__':
    main()
