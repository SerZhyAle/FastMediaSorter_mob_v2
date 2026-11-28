<sub class="doc-stamp">26.11.27 19:14</sub>

# Pointer - `ABOUT-PAGE`

| | |
| --- | --- |
| **Id** | `ABOUT-PAGE` |
| **Version** | 1.1, active. Owner: shared |
| **Home** | `about-page/README.md` in the shared contracts catalog |
| **Role here** | consumer - the phone About group and the watch About screen |

## What this repository must do to stay conformant

- Both About surfaces carry the description, the running version, the author credit (rule 3), this product's own page
  (rule 5) and the help links, in every shipped locale.
- The credit carries no e-mail, GitHub profile, phone number or social profile. The support address on the version
  line at the foot of General is a support entry and no part of the credit.
- Opening About contacts nothing (rule 4); the watch shows addresses as text (rule 6).
- Rule 7: the phone About names the watch app and the watch face, each line a link; the watch About names the phone
  app and the watch face, each with its address as text. A build Google Play installed gives the companion's Play
  listing, any other install its own page: the watch app - the watch portal; the watch face - the `#watch-face`
  section of that portal; the phone app - the product site. The complication data sources are no watch face.
- Section 4 evidence (a capture per About surface and locale, and each link opened) is not produced yet.

## Where it lives here

- Phone: `app_v2/src/main/res/layout*/fragment_settings_general.xml` (group "All about this application"),
  `ui/settings/helpers/GeneralSettingsLinkButtonsSetupHelper.kt`, addresses in `ui/common/support/SupportIntentFactory.kt`.
- Watch: `wear/.../ui/settings/AboutSettingsScreen.kt`, addresses in `wear/.../domain/model/WearPortalLinks.kt`, the
  install source in `wear/.../data/onboarding/WearInstallInfoReader.kt`.
- The `watch-face` anchor element on `docs/wear/index*.md` marks the watch face's own page and stays on all three pages.
