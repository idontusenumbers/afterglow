# Affinity reference files

Used to reverse engineer the Affinity .af format for the direct .af writer (net.obive.afterglow.af).

- tpl2.af / tpl2.js: the document the writer's template (src/main/resources/net/obive/afterglow/af/template.af) was made from: artboard, group, curve with fills/stroke/effects, image, art text, frame text. The template is a later save, so the bytes differ.
- probe-c1.*: fills, strokes, image, shadow.  probe-c2.*: every blend mode (blend numbers).
- probe-b1.js: bitmap fills (the script behind ref-bitmap-fill-extend.af).
- probe-t1.*: text attributes (sizes, tracking, leading, alignment, text stroke).
- inj-slice.af: a document with a slice injected into doc.dat (slice format).
- The format notes are in docs/affinity-af-format.md.

The .js files are Affinity scripts. Affinity only lets scripts write to the Desktop, so they save there.

Reference files made by Affinity scripts (2026-12-15):
- ref-bitmap-fill-extend.af: four bitmap fills, extend Zero/Repeat/Wrap/Mirror (stored ExtT 1/3/4/5).
- ref-clip-children.af: a rectangle with a group clipped inside it (PCrv with Chld after "avin").
- ref-horizontal-line.af: a 2-point horizontal stroked line (zero-height curve bounds).
- ref-shadow-radius0.af: an outer shadow with radius 0 on a line.
