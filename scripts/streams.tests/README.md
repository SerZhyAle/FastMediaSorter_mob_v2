<sub class="doc-stamp">26.12.14 06:25</sub>

# Stream publisher tests

Run the deterministic publisher suite from the repository root with PowerShell 7 and the installed Pester 3 command:

```powershell
Invoke-Pester -Path scripts/streams.tests -PassThru
```

The suite covers schema and URL rules, comma-separated `-Axis` normalization, prune/probe seams (including `unknown` retry helpers), atlas and 48 MiB frame-direct preview tile-pack budgets, the whole-index discovery axis (FMSAND-5618: no row cap, one playing address per channel), `-RefreshCatalog` plan and maintenance `-SkipUrls` guards, favicon-index pairing, ZIP entry contracts, the curated-collections builder (S2669: rule+overlay composition, member refusal gates) and the browser route (S5088: parentless commit, CORS and digest refusals, publication wiring). It writes only to Pester's temporary test directory and does not call network services, ffmpeg, GDI+ or GitHub upload.

The production entry point remains `scripts/streams/collect-stream-candidates.ps1`. The tests dot-source the implementation modules directly so contract failures can be diagnosed without running a full catalog collection.
