<sub class="doc-stamp">26.12.25 07:25</sub>

# EXCHANGE-MARK - places of the mark in FastMediaSorter Android

The product's own list for `EXCHANGE-MARK` conformance rung 3: every surface of rules 8 to 13 this product has, the file that draws it, and the capture that shows it in the light and the dark theme. Rung 4 is the scan `scripts/quality/assert-exchange-mark-pages.ps1` over the help pages of rules 10 and 11.

Captures are taken by `scripts/devtest/capture-exchange-mark.ps1` into `temp/release-captures/exchange-mark/<place>-<light|dark>.png` (with `manifest.json` and `report.md`); a place whose capture is missing at the release is a finding of that sweep.

## Rule 8 - beside the name in the app

- `my-devices-header` - `app_v2/src/main/res/layout/activity_my_devices.xml` (`ic_exchange_mono` in the toolbar, `ic_exchange_mark` beside the server section).
- `server-card` - `app_v2/src/main/res/layout/item_exchange_server_card.xml` (`ic_exchange_mark` beside the server name).
- `server-admin` - `app_v2/src/main/res/layout/activity_exchange_server_admin.xml` and its `layout-land` twin (`ic_exchange_mono`, `ic_exchange_mark`).
- `failure-panel` - `app_v2/src/main/res/layout/view_exchange_failure_panel.xml` (`ic_exchange_mark`).
- `settings-rows` - `app_v2/src/main/res/layout/fragment_settings_general.xml` and its `layout-land` twin (three `ic_exchange_mono` rows).
- `external-control` - `app_v2/src/main/res/layout/external_control_content.xml` (`ic_exchange_mono`).
- `my-devices-dialog` - `MyDevicesDialogManager.kt` (`ic_exchange_mark_small`).
- `stream-marks-accounts` - `app_v2/src/main/java/com/sza/fastmediasorter/ui/settings/helpers/StreamMarksSettingsManager.kt` (`ic_exchange_mono` on exchange server rows in Settings > Streams).

## Rule 10 - pages about the exchange server

- `help-my-devices` - `my-devices` help page in en, ru, uk: the full form at 128 px as the head (`exchange-head`). The server's own admin and sign-in surfaces inherit this page (`help-map.json`).

## Rule 11 - help of a surface that shows the mark

- `help-settings-general` - `settings-general` help page in en, ru, uk: the 24 px mark inline beside the title (`exchange-inline`).

## Rules 12 and 13

- Rule 12: the Play listing does not feature the exchange server in a section of its own; no place.
- Rule 13: the server's own pages are the server's product, not this one; no place.
