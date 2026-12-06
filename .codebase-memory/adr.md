# ADR: Widget figure strokes are clipped to the figure silhouette

Date: 2026-11-17 (FB28)

## Context
`OctoWidgetRenderer.render` draws the octopus-man offscreen to a transparent Bitmap that ships to (a) the Octo home widget and (b) Tail's combined scene widget via `FigureSnapshotProvider` (content://com.example.octo.figure). When a region is "stretched", the render draws 3 expanding glow strokes (widths 4–14u) plus a White@55% edge stroke around the region path. Strokes extend ~7u beyond the path edge; over the widget's transparent background this bleed filled the gap between the legs with a whitish film. The in-app dashboard never showed the problem because its canvas background is dark.

## Decision
1. In `OctoWidgetRenderer.render`, all per-region glow + fill + edge passes are wrapped in `clipPath(figureClip)`, where `figureClip` is the union of all region paths for the side. The NECK glow re-trace over the PPQ head art intentionally remains OUTSIDE the clip (it must halo over the art).
2. Head-tentacle on-body opacity: `TENTACLE_ALPHA` raised 0.40 → 0.70 in both art scripts (`scripts/make_icon_art.py`, `scripts/make_head_back_cutout.py`); the on-body PNGs (`octo_head_ppq.png`, `octo_head_ppq_back.png`) are regenerated from the archived cutouts (local deterministic reprocess — no API call).

## Consequences
- Widget/scene figure gaps (between legs, between arm and torso) stay fully transparent regardless of tier colors.
- Glow halos no longer extend past the silhouette on the widget; the dashboard's `OctopusBodyView` keeps its unclipped glow (dark canvas, intended look) — the two renderers now intentionally differ in this one detail; keep them in sync consciously.
- If head art is ever regenerated, re-run both scripts; dome geometry is untouched (verified byte-identical), only the below-dome alpha ramp changes.
