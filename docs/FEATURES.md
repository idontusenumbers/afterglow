# Fireworks feature audit

Every feature the *Using Adobe Fireworks CS3* user guide (Adobe's archive copy, chapters 5 to 13) describes
that changes how a document looks, checked against this converter. CS4 to CS6 add little to the drawing
model (CSS export and more blend codes, mostly), and the CS6 files we tested follow the same structure.

The Notes column here is technical. The app's Features window also shows each format's support and a plain-language
note per row, for designers, from [features.tsv](features.tsv); the build adds a row there for every new row here, and
fails until its format columns and note are filled in.

Status:

| Mark | Meaning |
|---|---|
| ✔ | Converted, and checked against Fireworks' own render (test files or the 248-file corpus) |
| ≈ | Approximated: close, but not exact; reported in the app's grid |
| ✘ | Not converted: dropped, drawn plainly, or Fireworks' cached bitmap is used instead (hybrid mode) |
| ? | Untested: the converter has no specific handling and no test file shows how Fireworks stores it. `test-scripts/fireworks/feature-audit.jsf` makes test files for these |

In hybrid mode (the default) anything marked ≈ or ✘ falls back to Fireworks' cached render of that object
when the file has one, so it still looks right; the vector stays alongside it, hidden.

## Vector objects (manual ch. 5)

| Feature | Status | Notes |
|---|---|---|
| Paths: lines, curves, open and closed, compound paths | ✔ | Bézier handles, even-odd fill |
| Rectangle, rounded rectangle, ellipse, polygon, star | ✔ | stored as plain paths in the file |
| Auto Shapes (arrows, doughnut, pie, spiral, smart polygon...) | ✔ | converted from their stored geometry; their live handles are not kept. Shapes that are exactly a rect (even corner radius), circle, ellipse, polygon, polyline or line are written as those SVG elements (also for ordinary paths); pies, doughnuts, spirals, chamfers and edited corners stay paths |
| Path operations (union, punch, intersect, crop, split...) | ✔ | the result is stored as ordinary paths |
| Vector Path tool / freeform painted paths | ✔ | path plus a brush stroke, see strokes |

## Text (ch. 6)

| Feature | Status | Notes |
|---|---|---|
| Font, size, bold, italic, underline, colour | ✔ | font substitution when not installed; the app lists fonts |
| Multiple styles in one text block | ✔ | |
| Auto-sizing and fixed-width blocks, word wrap | ✔ | wrap measured with installed fonts, else estimated |
| Leading (percent and pixels) | ✔ | |
| Kerning / tracking (range kerning) | ✔ | letter-spacing |
| Horizontal scale | ✔ | |
| Baseline shift | ✔ | |
| Alignment: left, centre, right | ✔ | per paragraph |
| Alignment: justify | ✔ | every line of a fixed-width block, the last one too, is spread by widening its spaces; matches CS6 |
| Alignment: stretch | ? | CS3 only: CS6 has no stretch button. No specific handling |
| Paragraph indent, space before/after | ✔ | matches CS6 (PIN, PSB, PSA) |
| Orientation: vertical right-to-left | ✔ | upright characters in columns; matches CS6 (wrapping depends on the font being installed) |
| Orientation: vertical left-to-right | ✔ | CS6 lays ORI 3 out right-to-left like ORI 1 (test file) |
| Orientation: horizontal right-to-left | ✔ | Fireworks draws Latin text the same as left-to-right (CS6 test) |
| Anti-alias: none | ✔ | fill edge FET 0: text alpha thresholded at 50%, paths crispEdges |
| Anti-alias modes crisp, strong, smooth, custom | ≈ | TAA 1/2/0; SVG viewers smooth text their own way |
| Text on a path (rotate), text offset | ✔ | TAP holds the path, CHO the offset; SVG textPath (CS6 test 2.00/255) |
| Text on a path: vertical / skew orientation | ✔ | TAM 1/2/3: glyphs placed one by one (upright, x along path, y along normal); a path text's ORI is ignored, as in CS6 |
| Fills and filters on text | ✔ | |
| Strokes on text | ✔ | outside: double-width stroke under the fill; inside: double-width stroke clipped to the glyphs (CS6 placement test) |
| Fill texture on text | ✔ | Fireworks CS6 does not draw it either (texture-fill), so it is left out |

## Strokes and fills (ch. 7)

| Feature | Status | Notes |
|---|---|---|
| Solid fill, Web Dither fill | ✔ | dither drawn as a solid colour |
| Linear, radial (circular), elliptical gradients | ✔ | separate colour and opacity ramps |
| Bars gradient | ✔ | mirrored linear gradient; matches CS6 (mean diff 3/255) |
| Rectangle gradient | ✔ | four ramps in a pattern; matches CS6 |
| Cone gradient | ✔ | 1-degree wedges; t = angle from S->E / 180; matches CS6 |
| Starburst (Pinch) gradient | ✔ | t = abs(u x v), reflected; drawn as an image fill in the handle frame; matches CS6 |
| Ripples gradient | ✔ | elliptical gradient reflected past its edge; matches CS6 |
| Contour gradient | ≈ | follows the object's outline (t = 1 − distance / inradius, measured on ellipses, circles, rounded rectangles); drawn as a rectangle gradient, exact only for rectangles with default handles; cached render preferred in hybrid mode |
| Waves, satin, folds gradients | ≈ | procedural patterns, drawn as radial; cached render in hybrid mode when the file has one |
| All gradients: pixel alignment | ✔ | Fireworks samples at pixel corners; handles are shifted half a pixel to match (linear went from 2.0 to 0.3 mean difference) |
| Pattern fills | ✔ | placed by the gradient handles |
| Fill texture (Chiffon, Oilslick... and custom) | ✔ | white overlay at amount x (1 - texture grey), tiled from the canvas origin; measured exactly on CS6 (texture-fill, 0.3/255) |
| Fill edge: anti-alias, hard, feather | ✔ | feather fades only the edge (textures stay sharp inside) |
| Stroke colour, size, placement inside / centre / outside | ✔ | double width clipped inside or masked outside; open paths always centred; square tips of 3 px and up are stamped upright, so corners come out boxy as in CS6 (placement test 1.83/255) |
| Fill over stroke | ✔ | |
| Basic, Pencil strokes | ✔ | |
| Dashed strokes (1 to 3 dashes, any brush) | ✔ | dash = on + diameter - 2, period = on + off + diameter; matches CS6 |
| Dotted strokes | ≈ | round dots every 2 x spacing x diameter (measured on CS6); Fireworks' dots are soft-edged |
| Brush strokes: Air Brush, Calligraphy, Charcoal, Crayon, Felt Tip, Oil, Watercolor, Random, Unnatural | ≈ | vector look-alike (NaturalBrush): soft edge as a linear fade, ink² x flow, several tips side by side, scatter and random size as separate stamps, Outline/Toxic Waste rims. Fireworks' random stamping can't be copied exactly; cached render in hybrid mode. 54 CS6 presets in vector mode 19.1 → 11.5/255; single settings measured on brush-params |
| Stroke texture | ≈ | the brush's texture (TXB) as a mask anchored at the canvas origin, ink x (1 - t + t x texture), t = 0.76 x amount^2.5 (brush-params; 0.97 correlation on CS6) |
| Edge softness | ≈ | tip shrunk 35% x softness and blurred; CS6 test |
| Tip roundness and angle | ✔ | oval or turned tip swept along the path (convex hull per segment); CS6 test |
| Tip shape: round / square (Hard Line, Highlighter, Pencil) | ✔ | BSH 0 = square tip; pencil always square |
| Ink amount (Highlighter) | ✔ | BCN per mille scales opacity |
| Pressure and speed sensitivity (Path Scrubber, tablet strokes) | ≈ | sampled points (PCL/PPT) drawn as a tapered outline with an opacity mask; size and opacity = 1 - pressure% x (1 - pressure) - speed% x speed, fitted on CS6. Textured brushes fade faster in Fireworks |

## Live Filters (ch. 8)

| Filter | Status | Notes |
|---|---|---|
| Drop Shadow, Inner Shadow | ✔ | |
| Glow, Inner Glow | ✔ | |
| Inner Bevel, Outer Bevel (flat), Inset / Raised Emboss | ≈ | measured on CS6; other bevel slopes approximated as flat |
| Brightness/Contrast, Hue/Saturation, Levels, Curves, Invert, Color Fill | ≈ | measured on CS6: Levels, Curves (spline), Invert, Color Fill and Brightness/Contrast as SVG filters within 1/255; Hue/Saturation is HSL, exact when baked into images (Sketch, Affinity) but approximated by SVG filters, so the cached render is preferred; colorize only in baked images |
| Auto Levels | ✘ | |
| Blur, Blur More, Gaussian Blur | ✔ | |
| Motion Blur | ≈ | line convolution at the angle and distance; cached render preferred in hybrid mode |
| Radial Blur, Zoom Blur | ✘ | cached render |
| Add Noise | ≈ | uniform noise of the same strength (measured on CS6), but never the same pixels; cached render preferred in hybrid mode |
| Sharpen, Sharpen More, Unsharp Mask | ≈ | convolution / blur difference; threshold ignored; cached render preferred in hybrid mode |
| Convert to Alpha | ✔ | |
| Find Edges | ≈ | bright edges on black like CS6; edge strength differs; cached render preferred in hybrid mode |
| Photoshop Live Effects: drop shadow, outer glow, stroke, inner shadow, inner glow | ✔ | SVG filters measured on CS6 (0.1-0.4/255); drawn as filters in hybrid mode too unless another Photoshop effect is on |
| Photoshop Live Effects: bevel, satin, overlays | ✘ | cached render |
| Third-party plug-ins (Eye Candy, Alien Skin Splat...) | ✘ | cached render |

## Pages, layers, masks, blending (ch. 9)

| Feature | Status | Notes |
|---|---|---|
| Pages | ✔ | one SVG per page |
| Master page | ✔ | MPL entry in a page = the master page's layers (without its Web Layer) at that point |
| Layers, sub-layers, hidden layers | ✔ | Inkscape layers |
| Layers shared across frames / pages | ✔ | LSA entry -> the layer stored once in the document's LSM/LSE |
| Web Layer (slices, hotspots) | ✔ | hidden layer of labelled rectangles |
| Vector mask, path outline | ✔ | bare path shape, no stroke (MNA 1) |
| Vector mask, Show Fill and Stroke | ✔ | fill luminance masks; the mask path's stroke is drawn on top (MNA 0) |
| Bitmap mask | ✔ | Fireworks shows the masked object where the mask bitmap is dark (inverted luminance, transparent hides); matches two CS6 test files and improves four real files |
| Opacity | ✔ | |
| Blend: normal, multiply, screen, darken, lighten, difference, hue, saturation, color, luminosity, overlay, exclusion, hard light, colour dodge | ✔ | codes measured on CS6 |
| Blend: invert | ≈ | difference with white |
| Blend: average | ≈ | normal at half opacity |
| Blend: tint, erase, inverse colour dodge / burn | ≈ | need the backdrop as an operand: hybrid shows the flattened page image through the object (exact on the page Fireworks flattened); vector draws Normal. Measured: tint = lerp(s, b, Rec.709 luma of b), inverse dodge = s/(1-b), inverse burn = 1-(1-s)/b, erase cuts to transparent |
| Blend: colour burn, soft light | ✔ | codes 37 and 34; match CS6 over a backdrop (over transparency Fireworks shows a different colour) |
| Blend: linear burn, linear dodge, vivid light, linear light, pin light, hard mix | ✔ | built from CSS blend modes (plus-lighter, inversion, dodge/burn on recoloured copies); match CS6 exactly for opaque objects |
| Blend: additive, subtract, subtractive, negation, stamp, red, green, blue | ✔ | codes 46, 54, 47, 31, 49, 51-53 measured on CS6 (blend-all); built from CSS blend modes on recoloured copies |
| Blend: reflect, glow, freeze, heat, soft dodge, soft burn, fuzzy light, interpolation, XOR | ≈ | codes 42, 43, 44, 45, 40, 41, 35, 48, 50; formulas measured (README) but CSS cannot do them: hybrid shows the flattened image through the object, vector draws the nearest CSS mode. 42 (Reflect) is drawn as overlay, which matches the real files using it better |
| Blend: dissolve | ✔ | identical to normal at full opacity; with opacity it is drawn smooth instead of scattered |
| Group blend overrides member blends | ≈ | converter applies both; CS6 test 1.01/255 |

## Symbols, buttons, animation (ch. 10, 12, 13)

| Feature | Status | Notes |
|---|---|---|
| Graphic symbols and instances | ✔ | `<symbol>`/`<use>` |
| Instance transforms, filters on instances | ✔ | |
| 9-slice scaling | ✔ | nine clipped copies; matches CS6 (scaled instances without rotation) |
| Rich symbol properties | ✔ | the stored geometry is used |
| Button symbols (Up / Over / Down / Over While Down states) | ✔ | all states kept in the instance; CSS shows Over on hover and Down while pressed (in a browser, when the SVG is inline or opened directly); Over While Down kept hidden; the slice link wraps the button in <a>; the hotspot layer is not drawn |
| Animation symbols, frames | ≈ | document frames can be animated (`--animate`, app "Animate frames"); animation symbols play their steps with `--animate`, and `--frame N` draws the step for frame N (matches CS6 frame exports) |
| Tweening | ✔ | tweened frames are stored as ordinary objects |
| Frame delays, looping | ✔ | with `--animate`: EXP FNL/FNM FND delays (1/100 s), FLP loops; SMIL display animation |

## Bitmaps (ch. 4)

| Feature | Status | Notes |
|---|---|---|
| Bitmap objects | ✔ | embedded PNG |
| Bitmap with Live Filters | see Live Filters | |
| Transformed / distorted bitmaps | ✔ | matrix transform |

## How to test the "?" rows

Run `test-scripts/fireworks/feature-audit.jsf` in Fireworks (Commands > Run Script). It asks for a folder and writes these to it:
`blend-photoshop-modes.png`, `gradient-types.png`, `brush-types.png`, `text-paragraph.png`,
`textpath-modes-early.png`, `nine-slice-early.png`, `masks-early.png`, then shows a log of what worked.
Upload the PNGs and the log, and the converter can be checked against each one.
