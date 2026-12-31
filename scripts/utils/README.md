<sub class="doc-stamp">26.12.30 13:12</sub>

# Utility Scripts

Development utilities and tools for FastMediaSorter v2.

## Testing

### Smoke & Critical Tests

```powershell
.\scripts\utils\run-maestro-smoke.ps1              # Run smoke tests
.\scripts\utils\run-maestro-smoke.ps1 -Suite critical  # Run critical tests
```

### Stress Tests

```powershell
.\scripts\utils\run-stress.ps1                     # All stress tests (with monitoring)
.\scripts\utils\run-stress.ps1 -Test monkey        # Only monkey (random taps)
.\scripts\utils\run-stress.ps1 -Test navigation    # Only rapid navigation
.\scripts\utils\run-stress.ps1 -Test lifecycle     # Only lifecycle torture
.\scripts\utils\run-stress.ps1 -NoMonitor          # Quick mode (no monitoring)

.\scripts\utils\run-maestro-stress.ps1 -Suite all -Monitor -Report  # Full stress with report
```

### Test Setup

```powershell
.\scripts\utils\setup_test_media.ps1               # Upload test media to device
.\scripts\utils\setup-avd-for-tests.ps1            # Configure AVD for Maestro
```

## Development Tools

### Run Configurations

```powershell
.\scripts\utils\create-run-configs.ps1             # Generate IDE run configs
```

### String Resources

```powershell
.\scripts\utils\set-android-string.ps1             # Update single string
.\scripts\utils\batch-set-android-string.ps1       # Update multiple strings from JSON
```

### Source Control

```powershell
.\scripts\utils\commit-push.ps1                    # Interactive commit+push
```

### Quality Checks

```powershell
.\scripts\utils\check-typo-lint.ps1                             # typo + lint + Activity checks
.\scripts\utils\check-typo-lint.ps1 -SkipTypo                  # lint + Activity checks
.\scripts\utils\check-typo-lint.ps1 -SkipLint                  # typo + Activity checks
.\scripts\utils\check-typo-lint.ps1 -FailOnActivityWarnings    # non-zero exit on Activity warnings
```

### Room Schema

- `derive-room-schema.ps1` - writes the declared database version's exported schema without a compile, for additive migrations; `-Check` compares it with the file on disk.

### Process Helpers

- `filedo-cli.ps1` - dot-sourced FileDO CLI wrapper (`commands --json` probe, capability-gated `nohist`, native fallback); verified by `test-filedo-cli.ps1`.
- `filedo-step-stats.ps1` - reports the FileDO steps the scripts recorded and times them against the native way.
- `filedo-guard.ps1` - dot-sourced `Test-Path` equivalent answered by `filedo exists`; verified by `filedo-guard.tests/Run-Tests.ps1`.
- `convert-to-filedo-guard.ps1` - renames `Test-Path` calls by syntax tree and connects the guard library.
- `spawn-handle-isolation.ps1` - dot-sourced library that keeps a spawned Gradle client from inheriting any pipe of its callers.
- `ticket-id-grammar.ps1` / `ticket_id_grammar.py` - shared readers for active and legacy ticket-id regexes declared in `.sza-profile.json`.

### Test Assets

```powershell
.\scripts\utils\generate_test_images.py            # Generate test image files
```

### Installation

```powershell
.\scripts\utils\Install_release_on_adb_connected_device.ps1  # Install release APK
```

## Usage Notes

All utility scripts should be run from project root:

```powershell
cd <your FastMediaSorter_mob_v2 checkout>
.\scripts\utils\run-stress.ps1
```

## Test Suites

- **smoke**: Basic functionality (6 tests, ~10 min)
- **critical**: Core features (6 tests, ~7 min)
- **stress**: Stability under load (3 tests, ~15 min)

Test logs and reports are saved to `temp/`.

## Delivery

- `get-delivery-version.ps1` - prints the version of the last noLegal debug APK for the canon's `build-deliver`.
- `export-anywhere-descriptor-vectors.ps1` - generates deterministic `ANYWHERE-ACCESS` `descriptor-v2` conformance vectors for the test resource and shared contracts catalog.
- `restore-sza-core-diagnostics.ps1` - restores and verifies SHA-256 pinned `com.sza.core:core-diagnostics` Maven artifacts in `gradle/maven-repo`.
