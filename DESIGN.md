---
version: alpha
name: Emerald Minimal Utility
description: Calm, luminous, precision-utility Android proxy client design system for v2rayNG. Airy pure-white cards float on a whisper-soft cool slate-mint canvas, reserving emerald green strictly for active connection state, primary confirmation actions, and healthy latency.
colors:
  primary: "#047857"
  primary-accent: "#059669"
  primary-glow: "#10B981"
  primary-soft: "#ECFDF5"
  primary-border: "#A7F3D0"
  primary-pill: "#D1FAE5"
  secondary: "#0F172A"
  secondary-text: "#64748B"
  muted: "#94A3B8"
  canvas: "#F4F7F6"
  surface: "#FFFFFF"
  surface-inset: "#EEF3F1"
  border: "#E5EBE8"
  divider: "#EEF3F1"
  warn-soft: "#FEF3C7"
  warn-text: "#B45309"
  danger-soft: "#FFF1F2"
  danger-text: "#BE123C"
  dark-pill: "#0F172A"
  dark-canvas: "#0E1412"
  dark-surface: "#17201C"
  dark-inset: "#202C27"
  dark-border: "#273530"
  dark-primary: "#34D399"
  dark-text: "#ECF2EF"
typography:
  display-status:
    fontFamily: Inter
    fontSize: 26px
    fontWeight: 700
    lineHeight: 1.2
    letterSpacing: "-0.01em"
  page-title:
    fontFamily: Inter
    fontSize: 26px
    fontWeight: 700
    lineHeight: 1.2
    letterSpacing: "-0.01em"
  card-title:
    fontFamily: Inter
    fontSize: 16px
    fontWeight: 700
    lineHeight: 1.35
  row-title:
    fontFamily: Inter
    fontSize: 15px
    fontWeight: 500
    lineHeight: 1.35
  body-md:
    fontFamily: Inter
    fontSize: 14px
    fontWeight: 400
    lineHeight: 1.45
  body-sm:
    fontFamily: Inter
    fontSize: 13px
    fontWeight: 400
    lineHeight: 1.4
  label-xs:
    fontFamily: Inter
    fontSize: 12px
    fontWeight: 700
    lineHeight: 1.2
    letterSpacing: "0.03em"
  pill-xs:
    fontFamily: Inter
    fontSize: 11px
    fontWeight: 700
    lineHeight: 1.2
  mono-metric:
    fontFamily: Inter
    fontSize: 13px
    fontWeight: 700
    lineHeight: 1.2
    fontFeature: "tnum"
rounded:
  tile: 11px
  input: 14px
  nav-pill: 16px
  card-sm: 18px
  card: 20px
  pill: 999px
spacing:
  xs: 4px
  sm: 8px
  md: 12px
  lg: 16px
  xl: 20px
  xxl: 24px
components:
  card-surface:
    backgroundColor: "{colors.surface}"
    textColor: "{colors.secondary}"
    rounded: "{rounded.card}"
    padding: 16px
  card-selected:
    backgroundColor: "{colors.primary-soft}"
    textColor: "{colors.secondary}"
    rounded: "{rounded.card}"
    padding: 16px
  input-inset:
    backgroundColor: "{colors.surface-inset}"
    textColor: "{colors.secondary}"
    rounded: "{rounded.input}"
    padding: 14px
  button-primary:
    backgroundColor: "{colors.primary}"
    textColor: "#FFFFFF"
    rounded: "{rounded.pill}"
    padding: 12px
  pill-emerald:
    backgroundColor: "{colors.primary-pill}"
    textColor: "#065F46"
    rounded: "{rounded.pill}"
    padding: 8px
  pill-neutral:
    backgroundColor: "{colors.surface-inset}"
    textColor: "#334155"
    rounded: "{rounded.pill}"
    padding: 8px
  pill-warn:
    backgroundColor: "{colors.warn-soft}"
    textColor: "{colors.warn-text}"
    rounded: "{rounded.pill}"
    padding: 8px
  pill-danger:
    backgroundColor: "{colors.danger-soft}"
    textColor: "{colors.danger-text}"
    rounded: "{rounded.pill}"
    padding: 8px
  nav-item-active:
    backgroundColor: "{colors.primary-pill}"
    textColor: "#065F46"
    rounded: "{rounded.nav-pill}"
    height: 56px
---

## Overview

**Emerald Minimal Utility** is the locked design system for v2rayNG (Android). It replaces legacy flat white/black/orange/magenta developer lists with a calm, luminous, precision-utility aesthetic anchored by a single clear hero connection control on the Home tab.

- **Stitch Project**: `v2rayNG Redesign — Emerald Minimal` (ID: `10274296790924876283`)
- **Locked Stitch Design System Asset**: `assets/4c8a09e4166241ddbd6ef7ed7d16e5da` (synced from this `DESIGN.md`)
- **Primary Source of Truth**: This file (`DESIGN.md`) + Android resources under `V2rayNG/app/src/main/res/values/`
- **Information Architecture**: 4-tab bottom navigation (`连接` Connect, `节点` Nodes, `订阅` Subs, `设置` Settings). No hamburger drawer.

## Colors

Use semantic `@color/em_*` tokens everywhere instead of hardcoded hex values. Light/Dark mode swap automatically via `values/` and `values-night/`.

| Token | Light | Dark | Usage / Android Resource |
| --- | --- | --- | --- |
| `canvas` | `#F4F7F6` | `#0E1412` | Screen background (`@color/em_canvas`) |
| `surface` | `#FFFFFF` | `#17201C` | Elevated cards, bottom nav (`@color/em_surface`) |
| `surface-inset` | `#EEF3F1` | `#202C27` | Inputs, neutral pills, icon tiles (`@color/em_surface_inset`) |
| `border` | `#E5EBE8` | `#273530` | Hairline card stroke (`@color/em_border`) |
| `divider` | `#EEF3F1` | `#222F2A` | In-card horizontal divider (`@color/em_divider`) |
| `primary` | `#047857` (solid CTA, WCAG AA 5.5:1) / `#059669` (icon/text) | `#34D399` | Connected state, primary CTA, healthy ping (`@color/em_primary_solid` / `@color/em_primary`) |
| `primary-glow` | `#10B981` | `#10B981` | Orbital ring halo, selected card stroke (`@color/em_primary_glow`) |
| `primary-soft` | `#ECFDF5` | `#133025` | Active card fill, mint status banner (`@color/em_primary_soft`) |
| `primary-pill` | `#D1FAE5` | `#174031` | Active nav pill, action pills, healthy ping pill (`@color/em_primary_pill_bg`) |
| `secondary` | `#0F172A` | `#ECF2EF` | Primary text & titles (`@color/em_text_primary`) |
| `secondary-text` | `#64748B` | `#94A39D` | Subtitles, section labels (`@color/em_text_secondary`) |
| `muted` | `#94A3B8` | `#667670` | Hints, idle icons, metadata (`@color/em_text_muted`) |
| `warn-soft` / `warn-text` | `#FEF3C7` / `#B45309` | `#3B2C11` / `#FBBF24` | Medium latency (`>=150ms`), quota warning |
| `danger-soft` / `danger-text` | `#FFF1F2` / `#BE123C` (WCAG AA 6.0:1) | `#3B1620` / `#FB7185` | Timeout, `block` routing tag, destructive actions |

## Typography

- **UI Sans**: System sans-serif / `Inter` paired with CJK system font (`Noto Sans SC`).
- **Numeric Telemetry**: Always set `android:fontFeatureSettings="tnum"` on timers, latencies (`ms`), node counts, ports, and speeds so numbers never jitter.
- **Technical Strings**: Use `android:fontFamily="monospace"` for server addresses, ports, UUIDs, Short IDs, Public Keys, routing rules (`geosite:*`), and subscription URLs.
- **Hierarchy**:
  - Page title / Hero status: `26sp` bold
  - Card title: `16sp` bold
  - Row title: `15sp` regular/medium
  - Body / meta: `13sp–14sp`
  - Section labels: `12sp` bold (`@style/EmSectionLabel`)
  - Badges / pills / nav labels: `11sp` bold

## Layout

- **Screen horizontal padding**: `16dp` for card lists & forms, `20dp` for the Connect hero screen.
- **Card spacing**: `10dp` vertical gap between stacked cards (`5dp` top + `5dp` bottom padding on RecyclerView items). Never use old horizontal `DividerItemDecoration` between cards.
- **Bottom navigation bar**: Fixed `68dp` height, white surface with `1dp` top hairline border (`@color/em_border`), 4 equal-width tabs using rounded pill indicator (`@drawable/bg_nav_pill`).
- **Scroll clearance**: RecyclerViews in tabs with floating bars (e.g., Nodes) reserve `84dp` bottom padding with `clipToPadding="false"`.
- **Two-column compact rows**: Pair short inputs with wide ones (e.g., Server Address `0.7` + Port `0.3`, Short ID `0.58` + SpiderX `0.42`).

## Elevation & Depth

- Use **tonal contrast + hairline border** (`1dp @color/em_border`) rather than heavy drop shadows.
- Exceptions with soft elevation:
  - `OrbitalConnectButtonView`: software shadow layer around the central floating circle.
  - Floating mini connected bar (`@drawable/bg_floating_bar`): `elevation="6dp"`.

## Shapes

| Element | Radius | Drawable |
| --- | --- | --- |
| Primary & list cards | `20dp` | `@drawable/bg_card_surface` / `@drawable/bg_card_selected` |
| Mint banner card | `18dp` | `@drawable/bg_card_mint` |
| Active nav item pill | `16dp` | `@drawable/bg_nav_pill` |
| Form inset input / spinner | `14dp` | `@drawable/bg_input_inset` |
| Settings row icon tile | `11dp` | `@drawable/bg_icon_tile` / `@drawable/bg_icon_tile_emerald` |
| Pills, chips, latency & tags | `999dp` | `@drawable/bg_pill_emerald`, `bg_pill_neutral`, `bg_pill_warn`, `bg_pill_danger`, `bg_pill_outline` |
| Region badges & icon buttons | `50%` | `@drawable/bg_circle_neutral`, `bg_circle_emerald`, `bg_circle_emerald_solid` |

## Components

When building new screens or features, reuse these Android styles and custom views:

- **Form cards & inputs**: `@style/EmSectionLabel`, `@style/EmCardContainer`, `@style/EmFieldLabel`, `@style/EmInputField`, `@style/EmSpinnerField`.
- **Hero connection control**: `com.v2ray.ang.ui.widget.OrbitalConnectButtonView` (`IDLE`, `CONNECTING`, `CONNECTED`).
- **Region badge**: `com.v2ray.ang.ui.widget.RegionBadgeHelper.extractBadge(remarks)`.
- **List item discipline**:
  - Node cards display only region badge, title, protocol pill, latency pill, and one `⋯` overflow menu.
  - Outbound routing tags map strictly: `block` -> `bg_pill_danger`, `direct` -> `bg_pill_neutral`, everything else (`proxy`) -> `bg_pill_emerald`.
  - Settings rows use `56dp` height, `34dp` icon tile, and `1dp` divider inset `60dp` from the start.
- **Switches**: Use `MaterialSwitch` for new screens; tint active track/control with `@color/em_primary`.

## Do's and Don'ts

**Do**
- Reuse `@color/em_*`, `@drawable/bg_*`, and `@style/Em*` for every new screen and dialog.
- Reserve emerald green strictly for active/connected states, healthy latency, and primary confirmation CTAs.
- Group settings and config fields into rounded tonal cards with collapsible advanced sections.
- Keep `tnum` enabled on numeric telemetry and `monospace` on technical strings.

**Don't**
- Don't add harsh orange (`#f97910`), hot magenta (`#FF0099`), or pure `#000000` primary accents.
- Don't flatten all `colorSurfaceContainer*` tokens to the same color.
- Don't cram 3–4 inline action icons (`share/edit/delete/more`) onto every list row.
- Don't use raw Android underlined `EditText` fields inside new configuration screens.
- Don't add new top-level features behind a hidden hamburger drawer; extend the relevant tab (`连接`, `节点`, `订阅`, `设置`) instead.
