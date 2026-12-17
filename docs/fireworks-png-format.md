# Fireworks PNG format

Adobe Fireworks (MX to CS6) saves its editable documents as PNG files with private chunks. Adobe never
published the format. Everything here was worked out from about 270 real Fireworks files (MX to CS6) and
from test files made in Fireworks CS6 by the scripts in `test-scripts/fireworks/` (the files are in
`test-files/fireworks/generated/`). Facts marked *measured* were checked by comparing the converter's output with
Fireworks' own render. Facts marked *guess* have not been checked.

Conventions: tags are 3 ASCII letters. "Per mille" means the stored integer divided by 1000. Coordinates
are pixels in document space, x right and y down, unless stated otherwise.

## 1. File structure

The file is a normal PNG. IHDR/IDAT hold the flattened image of the current page, which is what any image
viewer shows. Fireworks adds these chunks:

| Chunk | Content |
|---|---|
| `prVW` | zlib: a small preview |
| `mkBF` | 72 bytes: magic `FA DE CA FE`, version |
| `mkTS` | zlib: the whole document as a tagged tree (section 2) |
| `mkBS` | zlib: the same tree format, holding stroke (brush) defaults |
| `mkBT` | one bitmap tile per chunk (section 6) |

A PNG with no `mkTS` chunk is a plain export, not an editable document.

Files that pass through some tools gain a `caBX` (content credentials) chunk. Fireworks ignores it, and
it can be removed.

## 2. Tagged tree

Each node is `TAG` (3 letters), then a type letter, then `{value}`:

| Type | Value |
|---|---|
| `v` | container: child nodes |
| `i` | integer in hex (colours are ARGB) |
| `f` | decimal float |
| `b` | boolean |
| `s` | string: 2-byte big-endian length, then UTF-16BE characters |

Strings can contain `}`, so they must be read by length, not by scanning for the closing brace.

## 3. Document, pages, layers

* `MKB` is the document root. It holds the **current page**, which is the page flattened into the PNG
  image. `WID`/`HIT` give the size, `BGC` the canvas colour, `RES` the resolution in dpi (72 by default;
  144 or 160 are seen on Retina-era files), `MSL` the symbol library (`MST` symbols keyed by `MSN`), and
  `LYL` the layer list.
* `PDC`: one per page. A file with no `PDC` has a single page, which is `MKB` itself.
* The **master page** is the `PDC` with `IMP 1`. Other pages' `LYL` hold `MPL {PID, LNM, VIF}`
  records, which draw the master page's layers at that point (at the bottom).
* **Shared layers**: `LSM`/`LSE {UID, LAY}` in `MKB`. A page's `LYL` refers to one with `LSA {UID}`.
* `LAY` layer: `LNM` name, `VIF{VIS}` visibility (one `VIS` per frame), `URL=1` marks the Web Layer.
  `CLL` holds one `CEL` per frame, and each `CEL` holds an `ELM` object list.
* **Order**: layers are stored bottom to top, while objects inside an `ELM` are stored top to bottom.
  `LSL` is a sub-layer inside an object list.

## 4. Objects

| Tag | Object |
|---|---|
| `PTH` | path |
| `TXT` | text |
| `IMG` | bitmap |
| `GRP` | group. `GRT` ≠ 0 makes it a mask group, whose first child is the mask |
| `ALS` | symbol instance (`MSN` symbol, `MTX` matrix, `INM` slice link for buttons) |
| `URL` | slice or hotspot |

Common keys: `OBN` name, `VIS` visible, `OPA` opacity (per mille), `BLD` blend code (section 9), `EFL`
effects (section 10).

Most objects also have an `IMG` child holding **Fireworks' cached render** of the object, with its effects
and brushes applied, in document coordinates. CS3 and later write one for every object with effects or
natural brushes. Files from MX and older often have none. Re-saving an old file in CS6 adds them, except
for pressure-only basic strokes.

### Paths

* `PBL` → `PBP` contours (`ISC` closed) → `PBT` points. Each point has its anchor `XLC/YLC`, incoming
  handle `XPC/YPC` and outgoing handle `XSC/YSC`. A missing handle coordinate equals the anchor.
* Even-odd fill is used for compound paths.
* Rectangles, ellipses, polygons and stars are stored as plain paths. Rounded corners use a handle ratio
  of 0.548-0.557 of the radius. Auto Shapes edited by their handles use about 0.51.
* **Auto Shapes** are groups (`isSmartShape`) whose `DTA` holds the tool's settings (`shapeName`, corner
  radii, sides...), next to the already-drawn child paths.

### Bitmaps (`IMG`)

* Pixels come from tiles (section 6). The image is placed at `XLC/YLC`.
* `XOF/YOF` is the offset of the pixels **inside the tile buffer**, not an extra offset on the canvas.
  Adding it to the position shifts the image (*measured*: this was the cause of a 25/255 error on a
  real file).

## 5. Paint: fills, strokes, brushes

`PAT` holds the paint: `FCL` fill colour, `BCL` stroke colour, `FPL` fill, `BPL` brush (stroke).

### Fills (`FPL`)

* `CAT` gives the kind: `fc_Solid`, `fc_Linear`, `fc_Radial`, `fc_Elliptical`, `fc_Rectangle`,
  `fc_Conical`, `fc_Bars`, `fc_Pinch` (starburst), `fc_Ripple`, `fc_ContourGrad`, `fc_Waves`,
  `fc_Satin`, `fc_Folds`, `fc_WebDither`, or a pattern.
* Gradient: `FGL` with `FGY/FG0` colour stops and `FGY/FG1` opacity stops (in the alpha byte). The
  handles are on the object: `PSX/PSY` start, `PEX/PEY` end, `PFX/PFY` second axis.
* *Measured* gradient rules:
  * Gradients are sampled at pixel corners, with the handles shifted by +0.5 px.
  * Conical: t = |angle to S→E| / 180.
  * Pinch: t = reflect(|u·v|).
  * Ripple: elliptical, reflected.
  * Bars and Rectangle were measured on CS6.
  * Contour follows the outline. With default handles, t = 1 − d / dmax, where d is the distance to the
    outline and dmax is the largest such distance (the inradius): blue edge to red centre on ellipses,
    circles and rounded rectangles (*measured*, `contour-dotted.png`). With moved handles the ramp
    gets shorter and starts inside the shape (about t = 1 − (d − 20) / 44 for the test's handles). That
    rule isn't solved yet.
  * Waves, Satin and Folds are procedural and not reverse engineered.
* **Pattern fill**: `FPL/FPT/IMG` is the pattern bitmap. `PS` is its origin, `PS→PE` its x axis
  (length = bitmap width), and `PS→PF` its y axis, reversed.
* **Fill texture**: `TXF` is a tiled 8-bit `MSK` and `FTB` the amount (per mille). *Measured*:
  out = F + (255 − F) · a · (1 − g/255), with a = FTB/1000. This is a **white** overlay: it lightens, and
  white fills stay unchanged. The texture is anchored at canvas 0,0. `FSM` 1 = "Transparent", 2 =
  opaque. CS6 does not draw a texture on text.
* **Fill edge**: `FET` 0 hard (anti-alias None for text), 1 anti-aliased, 2 feather. `FEF` is the
  feather amount. CS6 stored a feathered fill as `FET 1` + `FEF 10`, so feather when `FET ≠ 0` and
  `FEF > 0`. Only the edge fades; the texture stays sharp.

### Strokes (`BPL`)

* `BDI` size. `BRP` placement: 0 inside, 1 centre, 2 outside. *Measured*: inside and outside are a
  double-width stroke clipped (or masked) to the shape.
* Tip: `BSH 0` = square tip (Pencil is always square; square tips are stamped upright, so curves look
  boxy). `BAS` roundness (per mille), `BAN` angle in degrees (the converter uses sign −1), `BSE` softness
  (per mille: the tip shrinks by about 35% × softness, then blurs).
* `BCN` ink amount, `BFR` flow, `BSP` tip spacing (per mille), `NDI` dash count for any brush
  (dash = on + d − 2, period = on + off + d). With no dashes (`bc_Dashed`, Dotted preset), one dot is
  stamped every 2 × BSP/1000 × diameter (*measured*: BSP 2500 gives a dot every 5 diameters at 2, 4 and
  8 px).
* Sensitivity keys `SP?` / `SS?` / `SR?` = pressure / speed / random. `?` is the property: `Z` size,
  `O` opacity, `B` blackness, `H` hue, `S` saturation, `R` scatter, `A` angle. Values are per mille.
  Size and opacity = 1 − P% · (1 − pressure) − S% · speed.
* Path points for sensitive strokes: `PCL`/`PPL` lists of `PPT {XLC, YLC, PRS 0..1, VEL}`. Brushes with
  no `SP?` keys (Basic, Pencil, Dashed, Felt Tip...) ignore pressure.
* Natural-media brushes (*measured* on all 54 CS6 presets, `strokes.png`):
  * A soft edge is a linear fade from R(1 − s) to R.
  * Peak opacity is about BCN² × BFR.
  * The brush texture `TXB` (Grain, 128×128) is anchored at canvas 0,0: ink × (1 − t + t·g) with
    t ≈ 0.76 · amount^2.5. A brighter texture gives more ink.
  * `BNT` tips are placed side by side.
  * `BEF` edge effect: 4 Toxic Waste, 5 Outline (rim only). 1-3 are unknown.
  * `RND` is the per-object random seed. Stamp placement is random, so it can't be reproduced exactly.

## 6. Bitmap tiles (`mkBT`)

Magic `FA CE CA FE`, 4-byte tile id, 4-byte flag (0 = 32-bit ARGB, 1 = 8-bit grey), 64 zero bytes, then a
zlib stream of tileSize × tileSize pixels. ARGB is **not** premultiplied.

## 7. Text (`TXT`)

* `LFT/TOP/RIT/BOT` is the box in local units. `MTX` is a 3×3 matrix in row-vector form (`M20/M21` are
  the translation).
* `ATE 0` = fixed-width box that wraps. Box height = lines × pitch.
* `TFS` is a sequence of style attributes, each followed by the `TRN` text it applies to. Styles carry
  over to later runs.
* Style keys:
  * `FON` family, `PTS` size.
  * `JST` alignment: 0 left, 1 centre, 2 right, 3 justify. Alignment is per paragraph inside the runs;
    the element-level value is 4 when paragraphs differ.
  * `RKN` tracking in tenths of an em (measured: RKN 1 at 20 px adds 2 px per letter; the Properties panel shows RKN × 100 as a percentage, so its "%" is not of the em). `LED` leading (line pitch = size × LED). `PIN` indent. `PSB`/`PSA` space
    before/after, included in the box height.
  * `ORI` orientation: 1 vertical right-to-left; 3 (vertical left-to-right) is drawn like 1 by CS6.
  * `TAA` anti-alias: 0/1/2 = smooth/crisp/strong. None is `FET 0`.
* **First baseline**: newer files store it in `TOA`, with its x anchor in `LFA`. *Measured*: for example
  `TOP` 163 + 0.9 × 20 = `TOA` 181. Files without `TOA` fit TOP + 0.8 × size. Text boxes created by script
  (`addNewText`) instead put the tallest glyph's top at `TOP`, so scripted text is not representative.
* **Justify** spreads every line, including the last, using word spacing.
* CS3 had a "stretch" alignment that CS6 doesn't have. It has not been seen in any file.
* **Text on a path**: `TXT/TAP {TAM, CHO, PTH}`. `TAM` 0 rotate, 1 upright, 2 skew vertical (glyph x
  along the path, y vertical), 3 skew horizontal. `CHO` is the start offset. `ORI` is ignored on a path.
* **Text strokes**: outside = 2× width painted under the fill; inside = 2× width clipped to the glyphs.

## 8. Masks, symbols, buttons, animation

* **Masks**: `GRT 1` bitmap mask uses **inverted** luminance (dark shows; *measured* on 2 tests and 4
  real files). `GRT 2` vector mask: `MNA 1` = path outline only; `MNA 0` "Show fill and stroke" = the
  fill as a luminance mask, plus the mask path's stroke drawn on top.
* **Symbols**: `MST` with `MSY` 1 = button, 2 = animation. There is one `CEL` per state or frame. Button
  states: Up, Over, Down, Over While Down. A button's Web Layer (hotspot) is not drawn.
* **9-slice guides**: `NGS` in `MST`.
* **Animation symbols**: `ANN` states, `ANX/ANY` total move, `ANR` rotation in degrees, `ASC` scale %,
  `AEO` end opacity (per mille). A static frame k draws instances from earlier frames at step k − i
  (*measured* against `generated/anim-symbol-frames/anim-symbol-frame1..5.png`, within 0.13/255).
* **Document animation**: `EXP` → `FNL/FNM`, `FND` frame delays in 1/100 s, `FLP` loop count.

## 9. Blend modes (`BLD`)

Codes are hex. *Measured* on CS6 in `blend-all.png` and `blend-burn-soft.png`. s = the object
(source) and b = the backdrop, both 0..1.

| Code | Mode | Formula / note |
|---|---|---|
| 0 | normal | |
| 2 | multiply | |
| 3 | difference | |
| 4 | overlay | |
| 5 | screen | |
| 7 | dissolve | |
| 8 | linear burn | |
| 9 | darken | |
| 0xa | lighten | |
| 0xb | hue | |
| 0xc | saturation | |
| 0xd | color | |
| 0xe | luminosity | |
| 0x11 | invert | difference with white |
| 0x12 | linear dodge | |
| 0x13 | vivid light | |
| 0x14 | linear light | |
| 0x15 | pin light | |
| 0x16 | hard mix | |
| 0x19 | erase | cuts to transparent |
| 0x1d | tint | lerp(s, b, Rec.709 luma of b) |
| 0x1e | average | |
| 0x1f | negation | |
| 0x20 | exclusion | |
| 0x21 | hard light | |
| 0x22 | soft light | |
| 0x23 | fuzzy light | 2sb + b²(1 − 2s) |
| 0x24 | color dodge | |
| 0x25 | color burn | differs from the CSS / Illustrator colour burn |
| 0x26 | inverse color dodge | s / (1 − b) |
| 0x27 | inverse color burn | 1 − (1 − s) / b |
| 0x28 | soft dodge | |
| 0x29 | soft burn | |
| 0x2a | reflect | b² / (1 − s). In MX-era files 0x2a matches overlay best. SVG draws it as overlay (CSS has no reflect); Affinity uses its native Reflect, which matches (cs6-layout-shaded-2 title banner) |
| 0x2b | glow | s² / (1 − b) |
| 0x2c | freeze | 1 − (1 − b)² / s |
| 0x2d | heat | 1 − (1 − s)² / b |
| 0x2e | additive | |
| 0x2f | subtractive | |
| 0x30 | interpolation | ½ − ¼ cos πs − ¼ cos πb |
| 0x31 | stamp | |
| 0x32 | XOR | XOR of the 8-bit values |
| 0x33-0x35 | red, green, blue | |
| 0x36 | subtract | |

A group's blend mode applies on top of its members' own modes.

## 10. Effects (Live Filters)

`EFL` → `EPS` → `DCE` key/value pairs (`DCK`/`DCV`). `EffectMoaID` identifies the effect:

| Moa ID | Effect | Keys |
|---|---|---|
| `{a7944db8-6ce2-11d1-8c76000502701850}` | Drop Shadow | ShadowAngle, ShadowBlur, ShadowColor, ShadowDistance, ShadowType |
| `{5600f702-774c-11d3-baad0000861f4d01}` | Inner Shadow | |
| `{7fe61102-6ce2-11d1-8c76000502701850}` | Bevel / emboss / glow family | |
| `{2ba87123-8220-11d3-baad0000861f4d01}` | Inner Glow | |
| `{3439b08d-1922-11d3-9bde00e02910d580}` | Hue/Saturation | hue_amount, saturation_amount, lightness_amount, hls_colorize |
| `{3439b08c-1921-11d3-9bde00e02910d580}` | Brightness/Contrast | brightness_amount, contrast_amount |
| `{3439b08e-1923-11d3-9bde00e02910d580}` | Curves | rgb_points, red_points, green_points, blue_points (each a `GPL` list of `GPT` points with XLC/YLC, 0-255) |
| `{d04ef8c2-71b5-11d1-8c8200a024cdc039}` | Levels | source_low_/source_high_/gamma_/dest_low_/dest_high_ + rgb, red, green, blue (CS6 needs all 20 keys, or it renders black) |
| `{d2541291-70d6-11d1-8c8000a024cdc039}` | Invert | |
| `{d04ef8c0-71b3-11d1-8c8200a024cdc039}` | Gaussian Blur | gaussian_blur_radius |
| `{f1cfce41-718e-11d1-8c8200a024cdc039}` | Blur | |
| `{f1cfce42-718e-11d1-8c8200a024cdc039}` | Blur More | |
| `{dd54adc0-a279-11d3-b92a000502f3fdbe}` | Color Fill | Color, Opacity, Blendmode |
| `{c20952b1-fc76-11d0-8be700a024cdc039}` | Sharpen | |
| `{1f2f2591-9db7-11d1-8cad00a024cdc039}` | Sharpen More | |
| `{f1cfce44-718e-11d1-8c8200a024cdc039}` | Unsharp Mask | unsharp_mask_radius, _amount, _threshold |
| `{fc7093f1-f95c-11d0-8be200a024cdc039}` | Find Edges | bright edges on black |
| `{538016b6-ffd6-418f-a10c590e6ee841ae}` | Motion Blur | motion_blur_angle, motion_blur_distance |
| `{d1c33142-2ad8-4215-a39fc5d934c8fc0c}` | Radial Blur | radial_blur_amount, radial_blur_quality |
| `{94dbd663-9b2e-44bf-8064ab6efdd2d327}` | Zoom Blur | zoom_blur_amount, zoom_blur_quality |
| `{e4c0f4bc-c0a3-4cb3-b3513822027e4d9f}` | Add Noise | add_noise_amount, add_noise_use_color. Uniform ± amount % |
| `{d04ef8c1-71b4-11d1-8c8200a024cdc039}` | Auto Levels | |
| `{2932d5a2-ca48-11d1-8561000502701850}` | Convert to Alpha | |
| `{8eeadf50-9efe-11da-a7460800200c9a66}` | Photoshop Live Effects (CS3+) | one `&`-separated string per effect, below |

Fitted rule: glow blur standard deviation = size / 2.2, with alpha × 2.

**Colour adjustments** (*measured* on CS6, `adjust-filters.png`; channels 0-255):

* Hue/Saturation works in HSL. Hue turns H by hue_amount degrees. Saturation scales S toward grey
  (s < 0: S × (1 + s/100)) or toward full (s > 0: S + (1 − S) × s/100). Lightness is kept. lightness_amount
  then blends toward white (l > 0) or black (l < 0) by |l|%. **Colorize** sets every pixel to H = hue,
  S = saturation/100 and keeps its lightness.
  `hls_colorize` (like other boolean effect parameters) is stored as "true"/"false" in some files and
  "1"/"0" in others (both seen in real files).
* Brightness/Contrast: brightness is added first (clipped to 0-255), then contrast scales around about
  148: v′ = 148 + k (v − 148), with k = 1 + c/50 for c ≥ 0 and 1 + c/100 for c < 0.
* Curves: a natural cubic spline through the points (the RGB curve first, then the per-channel curves).
* Levels: v′ = dest_low + (dest_high − dest_low) × clamp((v − source_low)/(source_high − source_low))^(1/gamma),
  the RGB set first, then the per-channel sets.
* Color Fill: `Blendmode` uses the layer blend codes (2 = multiply). The UI dropdown order (Normal,
  Average, Dissolve, Darken, Multiply…) is not the code order.

**Photoshop Live Effects strings** (fields separated by `&`, colours as `RGBColor;r;g;b`):

* `dropShadow` and `innerShadow`: on & opacity & global & angle & ? & distance & size & spread … &
  blend & colour. For innerShadow the colour is field 11 and the blend field 10.
* `outerGlow`: on & ? & blend & opacity:noise:size:spread:… & technique & colour.
* `innerGlow`: same as outerGlow, plus `edgeGlow|centerGlow`.
* `stroke`: on & opacity & size & blend & colour & outsetFrame.
* `bevelEmboss`:
  * 0 on, 5 highlight opacity, 6 shadow opacity, 7 angle, 8 altitude, 9 depth, 10 size, 11 soften.
  * 12/13 highlight blend and colour, 14/15 shadow blend and colour.
  * 16 technique: softMatte, preciseMatte (chisel hard) or slopeLimitMatte (chisel soft).
  * 17 style: innerBevel, outerBevel, emboss, pillowEmboss or strokeEmboss.
  * 18 direction: stampIn (up) or stampOut (down).

## 11. Open questions

* Contour gradients on shapes other than rectangles, and Waves/Satin/Folds.
* Brush edge effects `BEF` 1-3. Scatter in old Oil Splatter presets that have no `SRR`.
* Contrast pivot (148) comes from one test picture; it may depend on the image.
* Auto Levels, Radial/Zoom blur and Sharpen: their formulas. Files use the cached render.
* Third-party filter plug-ins (Eye Candy, Alien Skin): opaque data. Files use the cached render.

## 12. Making test files

Fireworks CS6 can be scripted with JSF (Commands > Run Script). Quirks that matter for building tests are
in the comments of `test-scripts/fireworks/*.jsf`. The main ones:

* No `addNewEllipse` (use `addNewOval`).
* A stroke's brush category can't be set from a made-up brush: pass one of the document's presets
  (`dom.brushes[i]`, as it is; copying some with `toSource` fails) to `setBrushNColor`, then change the
  stroked object's brush. Pattern fills and shared layers must still be set in the UI.
* Photoshop Live Effects can be applied from a literal effect object (`test-scripts/fireworks/ps-effects.jsf`).
* `dom.brushes` throws on a document that has just been saved; read it on a new one.
* `dom.setMasterPage(0)` makes page 1 the master page. Sharing a layer to pages has no script call.
* `fw.runScript` runs another script in the same global scope, and globals survive between runs.
* `prompt()` returns a number, not a string, when the answer is a plain number.
* Fill texture amount is set with `pathAttributes.fill.textureBlend`.
* Path point pressure is writable through `contours[0].nodes[k].dynamicInfo[0]`.
* Text boxes made by script are placed differently from typed ones (see Text).
