# Stream bank

The publisher of the shared stream catalog: it collects channels, probes them, cleans the list, builds the artwork
and publishes the files the apps download. The folder is self-contained - copy it anywhere and it runs from there.

## Start a run

```
pwsh -NoProfile -File stream-bank/stream-bank.ps1 <verb> [switches]
```

- `status` - what the folder holds: rows, files with hashes, last probe, caches.
- `collect` - find new channels, probe them, append the playing ones. The same as a run without a verb.
- `probe` - measure every row and write the report; the list is not changed.
- `clean` - probe, then remove the rows measured dead or region-locked. A row whose verdict is `unknown` stays.
- `artwork` - favicon atlas, logo sheet and tile packs from the caches; no network.
- `pack` - rebuild the collections and pack the catalog archive into `state/`; nothing is uploaded.
- `publish` - pack and upload the list as it is on disk, without probing it.
- `refresh` - the whole cycle, publication included.

`refresh -DryRun` reports and writes nothing to the list. Every switch and the exit codes are in the header of
`stream-bank.ps1`. The details of each stage and the policy behind it are in [data/README.md](data/README.md).

## What it needs

- PowerShell 7.
- `ffmpeg` for the artwork, `ffprobe` for the media kind of new rows. `FMS_FFMPEG` names a copy that is not on PATH.
- `gh`, signed in, for `publish` and `refresh`.
- `FMS_CONTRACTS_ROOT`, the root of the shared contracts catalog, for the asset-name gate of an artwork publication.

## Layout

- `stream-bank.ps1` - the only entry.
- `config.psd1` - every address, limit, path and default. The addresses are frozen: shipped apps have them built in.
- `modules/` - the implementation. A function gets the settings of the run as `-Run` and reads nothing else.
- `data/` - the published sources.
- `state/` - reports, backups, caches and staging; not in git.
- `tests/` - offline tests: `pwsh -NoProfile -File stream-bank/tests/Run-Tests.ps1`.
- `gates/` - the check that a pinned asset name stays published.
- `tools/` - generators of the contract tables and vectors.

The published format is the contract `STREAM-BANK`. Change the contract first, then this folder.
