# Native heartbeat layouts

The watch sends one `native_heartbeat_record` per hour over data logging (DLS tag 87). Its byte layout changes
between firmware releases and the record carries no layout id, so the app decodes it with a table derived from the
PebbleOS sources. `heartbeat_layouts.json` is the checked-in source of truth for that table.

| File | Purpose |
|---|---|
| `heartbeat_layouts.json` | Every tagged layout (offsets, scale constants, padding, fw tags) plus dev-only layout signatures |
| `generate_kotlin.py` | JSON -> `pebble/src/commonMain/kotlin/coredevices/pebble/battery/HeartbeatLayouts.kt` |
| `make_fixtures.py` | JSON -> golden records in `pebble/src/commonTest/kotlin/coredevices/pebble/battery/HeartbeatFixtures.kt` |
| `derive_layouts.py`, `group_layouts.py`, `finalize.py` | Rebuild the JSON from a PebbleOS clone |
| `commit_collisions.py` | Report `(version, size)` collisions across all commits, including untagged ones |
| `elf_crosscheck.py`, `elf_build_ids.py` | Cross-check a derived layout against DWARF of a release ELF (needs `pyelftools`) |

All scripts are Python 3 and, except the ELF tools, stdlib only. Run them with `python -I`.

## Regenerating the Kotlin table and test fixtures

```sh
cd tools/heartbeat-layouts
python -I generate_kotlin.py heartbeat_layouts.json
python -I make_fixtures.py heartbeat_layouts.json
cd ../.. && ./gradlew :pebble:testAndroidHostTest
```

`generate_kotlin.py` refuses JSON that breaks a decoder assumption (header shape, field kinds, bounds, padding
coverage) and prints whether a genuine tagged record can ever match a colliding dev-only signature.

## Rebuilding `heartbeat_layouts.json` after a firmware release

Work in a scratch directory outside this repo; the scripts only read the clone via `git show` and never build it.

```sh
git clone --filter=blob:none https://github.com/coredevices/PebbleOS.git <clone>
git -C <clone> fetch --tags

# 1. Layout of every release tag.
python -I derive_layouts.py <clone> per_tag.json

# 2. Layout of every commit touching the layout inputs (finds untagged dev layouts that share a size).
git -C <clone> log --all --format=%H -- '*analytics*' '*data_logging_service.h' '*build_id.h' > commits.txt
python -I derive_layouts.py <clone> per_commit.json $(cat commits.txt)

# 3. Optional: DWARF cross-check against release ELFs (one call per tag, results appended).
python -I elf_crosscheck.py per_tag.json v4.48.3 --json-out elf_crosscheck.json <dir>/firmware_asterix_v4.48.3.elf

# 4. Group, add dev-only signatures and cross-check results.
python -I group_layouts.py per_tag.json heartbeat_layouts.json
python -I finalize.py heartbeat_layouts.json per_commit.json elf_crosscheck.json
python -I commit_collisions.py per_commit.json per_tag.json
```

Copy the new `heartbeat_layouts.json` here, then regenerate the Kotlin table and fixtures as above. Check the
`versionSizeCollisions*` sections: layouts that share a version and size must either have identical battery
offsets or distinct scale signatures, otherwise the decoder skips those records.
