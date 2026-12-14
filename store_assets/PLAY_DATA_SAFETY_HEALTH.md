<sub class="doc-stamp">26.12.13 17:10</sub>

# Play Console - Data safety & Health apps section (S2995)

Source of truth for the **Health apps and health data declarations** in Play Console
(`App content -> Health apps` and `App content -> Data safety -> Data types -> Health info`), for both form factors.

---

## 1. Play Console Declaration

- **Current declaration (`App content -> Health apps`, updated 2026-12-07 under FMSAND-1614):** unticked `"My app does not have any health features"` and ticked **`Health and fitness -> Activity and fitness`** only (for the optional launcher steps counter widget). Step 2 (`Regional requirements`) read `"Currently, you're not required to provide any regional requirements."`
- **Submission state (read-only Console check 2026-12-13):** submitted with release 51 (`2.61.2111.238`, Submission activity `#131`, 2026-12-11 20:58, covering Production, Production (Wear OS), Store Listing and App Content) - status **In review**; `Publishing overview` lists `"Health apps - Complete Health apps declaration"` under `Changes in review`.
- **Previous declaration (S2995, prior to 2026-12-07):** `"You told us that your app does not have any health features"`.
- **Current shipped `standard` build (pending Google's acceptance):** no manifest or code change has landed yet (FMSAND-1614 ADR-3). The `standard` store flavor still declares no health or body-sensor permissions (`ACTIVITY_RECOGNITION` stays in `src/noLegal/AndroidManifest.xml` only), and every other health surface remains withheld from `standard` on both Phone and Wear OS. Only after Google accepts the Health apps declaration will FMSAND-1614 Phase 01 restore `ACTIVITY_RECOGNITION` (and the launcher Steps Gadget) to `app_v2/src/launcherEnabled/AndroidManifest.xml`.
- **Data safety (`App content -> Data safety -> Data types -> Health info`):** `StepsGadget` reads `Sensor.TYPE_STEP_COUNTER` on-device only while visible and sends nothing off the device, so under Google Play's definition of "Collect" (off-device transmission) step counts are not collected data; live Data safety form reconciliation remains tracked in FMSAND-1614 strategic section 6 item 2.

---

## 2. Health Capabilities Matrix

| Feature / Surface | Module / Flavor | Available in `standard` (Play Store) | Available in `noLegal` (Sideload) | Notes |
| --- | --- | --- | --- | --- |
| **Blood Pressure Journal** (`BLOOD_PRESSURE`) | `wear` | **No** (withheld via `WearRestrictedCapabilities`) | Yes | Manual entry & history UI |
| **Motion Monitor** (`MOTION_MONITOR`) | `wear` | **No** (withheld via `WearRestrictedCapabilities`) | Yes | Sensor motion tracking |
| **Body Sensor / Heart Rate** (`BODY_SENSOR`) | `wear` | **No** (withheld via `WearRestrictedCapabilities`) | Yes | Heart rate sensor diagnostics |
| **Steps Gadget** (`StepsGadget`) | `app_v2` | **No** (withheld via `isAvailable()`; pending FMSAND-1614 Phase 01 after Health apps review) | Yes | Desktop step counter widget |
| **Tourist Dashboard Steps** | `app_v2` | **No** (disabled in `ObserveTouristDashboardUseCase`) | Yes | Steps tile & telemetry |
| **Tourist watch heart rate / body temperature tiles** | `app_v2` + `wear` | **No** (no `CAP_WATCH_HEALTH` outside noLegal; the watch sender checks `offersHealthFeatures`) | Yes | Readings the watch Tourist sends to the phone (S4150) |

---

## 3. Merged Manifest Declarations

Neither `app_v2/src/main/AndroidManifest.xml` nor `wear/src/main/AndroidManifest.xml` declares any health or body sensor permissions.

Currently all health permissions (`BODY_SENSORS`, `health.READ_HEART_RATE`, `ACTIVITY_RECOGNITION`) are declared exclusively in `src/noLegal/AndroidManifest.xml` for both modules and do not leak into the `standard` store build. Under FMSAND-1614 Phase 01, `ACTIVITY_RECOGNITION` will move back to `app_v2/src/launcherEnabled/AndroidManifest.xml` only after Google accepts submission `#131`.

---

## 4. Verification

- `StandardWearRestrictedCapabilities`: `offersHealthFeatures = false`, `offersBodySensorDiagnostics = false`.
- `NoLegalWearRestrictedCapabilities`: `offersHealthFeatures = true`, `offersBodySensorDiagnostics = true`.
- `WearAppCatalog`: filters out health apps in `standard`.
- `ResolveWearLaunchAddressUseCase`: refuses destination resolution for health targets in `standard`.
- `NoLegalCapabilityModule`: alone contributes `CAP_WATCH_HEALTH`, so the phone Tourist watch tiles are absent in `standard`.
- `PublishTouristHealthUseCase`: sends nothing when `offersHealthFeatures = false`.
- `MainActivity`: omits health screen routes from the navigation graph in `standard`.
- `StepsGadget`: `isAvailable() = false` in `standard`.
- `ObserveTouristDashboardUseCase`: step telemetry collection skipped in `standard`.
