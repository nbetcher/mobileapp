#!/usr/bin/env python3
"""Print GNU build-id (the 20 bytes copied into native_heartbeat_record.build_id) and the
native_heartbeat_record DWARF size for release ELFs. Usage: python -I elf_build_ids.py <elf>..."""
import site
import struct
import sys
sys.path.append(site.getusersitepackages())
from elftools.elf.elffile import ELFFile

for p in sys.argv[1:]:
    with open(p, 'rb') as f:
        elf = ELFFile(f)
        ids = []
        for sec in elf.iter_sections():
            if sec.header.sh_type != 'SHT_NOTE':
                continue
            for note in sec.iter_notes():
                if note['n_type'] == 'NT_GNU_BUILD_ID':
                    ids.append((sec.name, note['n_desc']))
        print(p.replace('\\', '/').split('/')[-1], ids)
