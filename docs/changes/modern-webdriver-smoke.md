# First `/modern` Selenium smoke for React UI webdriver migration

## What

Adds `ModernBasicSmokeIT` that drives the React UI under `/modern`, and teaches
`App` an optional `/modern` URL prefix controlled by
`glowroot.internal.webdriver.useModern` (default `false`).

## Why

[#1242](https://github.com/glowroot/glowroot/issues/1242) next step after route
parity is webdriver migration. The existing Selenium suite still opens classic
Angular paths and locators (`gt-display`, `ng-*`). Prefixing alone cannot make
`BasicSmokeIT` green on React; this PR starts a dedicated modern smoke instead of
rewriting every page object at once.

## How

- `webdriver-tests/.../WebDriverSetup.java`: `useModern` system property.
- `webdriver-tests/.../App.java`: when modern, `getBaseUrl()` returns
  `baseUrl + "/modern"` and never appends classic `/#!`; `open()` lands on
  `/transaction/average`.
- `webdriver-tests/.../ModernBasicSmokeIT.java`: always constructs `App(..., true)`;
  seeds traffic like `BasicSmokeIT`; asserts transaction sort sidebar
  (`#gtSidebarSortBy`), navbar, JVM sidebar, gears Configuration/Administration,
  and config/admin deep links. Load wait requires React `PageSpinner`
  (`main svg.animate-spin`) to disappear (classic `Loading...` text is not used).

## Choices

- New IT instead of flipping classic suite to `/modern` — Angular locators would
  fail immediately; default CI stays classic.
- `ModernBasicSmokeIT` forces modern even when the system property is false, so
  the smoke always runs without enabling the flag for every IT.
- Smaller than full `BasicSmokeIT` (no heap dump / mbean expand / report chart
  waits) — first slice only.

## Verification

- `mvn -pl :glowroot-webdriver-tests test-compile`
- Full `ModernBasicSmokeIT` needs Docker/Testcontainers (same central harness as
  the rest of webdriver-tests); not exercised on a machine without Docker.

## Follow-ups

- Port remaining classic page objects / ITs to React selectors.
- Optionally wire CI to assert `ModernBasicSmokeIT` explicitly once green in the
  shared webdriver job.
