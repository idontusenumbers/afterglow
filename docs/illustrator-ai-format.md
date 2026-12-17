# Illustrator .ai format (as written by the converter)

Adobe has not published the modern .ai format. This document describes what the converter's native writer
(`net.obive.afterglow.ai.AiNative` and `AiFile`) produces, and what was learned along the way. The sources are:

* Adobe's *Illustrator File Format Specification* (version 7, 1998), which modern files still extend.
* Two MIT-licensed open source projects that worked out the modern form: npm `ai-file` 0.1.0 (Lucas
  Goncalves) and pub.dev IllustratorKit (Hugo Delaunay). No code was copied.
* About 45 .ai files saved by Illustrator CS3 to CS6, read to check layers, groups and clipping.

**Status:** the files open natively in Illustrator CS6 (section 9 lists what that took). Before that, they
were checked by reading the native stream back with an independent reader and drawing it. The mean difference from Fireworks
is 2.8/255 on the 50 generated test files. That reader matches poppler's render of Illustrator CS6 files.

Affinity can't produce native .ai data. Affinity 3's export presets offer no Illustrator format (PDF,
EPS and SVG only), so a ".ai" file from Affinity is a PDF with a different extension.

## 1. Container

A PDF-compatible .ai file is a PDF whose pages show the art. Programs other than Illustrator (Affinity,
Preview, Inkscape) read only those pages. Illustrator reads the native PostScript-like **art stream**
stored privately in the PDF:

```
page /PieceInfo << /Illustrator << /LastModified (D:...) /Private << ... >> >> >>
```

The same Illustrator dictionary is attached to every page. `/Private` holds:

| Key | Illustrator 2020+ (written by the converter) | Illustrator CS6 (seen in real files) |
|---|---|---|
| `AIMetaData` | stream: the art stream's header comments up to `%%EndComments` | same |
| `AIPrivateData1..N` | the payload split into 64 KiB blocks | same |
| payload | `%AI24_ZStandard_Data` + zstd of the art stream | `%%BoundingBox` line, `%AI7_Thumbnail` block, then `%AI12_CompressedData` + zlib of the art stream |
| `ContainerVersion` | 12 | 11 |
| `CreatorVersion` | 24 | 16 |
| `RoundtripStreamType` | 2 | 1 |
| `RoundtripVersion` | 24 | 16 |
| `NumBlock` | N | N |

Older files (Illustrator 8 and before) are plain PostScript (`%!PS-Adobe-3.0`) with no PDF wrapper.
Some old files say "Exported from CorelDRAW".

## 2. Art stream basics

* Lines end with `\r`. Text is Latin-1. Strings are PostScript strings `( )`, with `\` escapes.
* Art space has **y pointing up**. The converter puts artboard *k* at x ≥ 0 and y from 0 down to −H, so a
  document point (x, y) is written as (x, −y).
* Header comments: `%!PS-Adobe-3.0`, `%%Creator: Adobe Illustrator(R) 24.0`, `%%AI8_CreatorVersion`,
  `%%BoundingBox`, `%%HiResBoundingBox`, `%AI5_FileFormat 14.0`, `%AI3_Cropmarks`, `%AI5_ArtSize 14400
  14400`, `%AI5_RulerUnits: 6` (pixels), `%AI9_ColorModel: 1` (RGB), `%AI5_NumLayers`,
  `%AI9_OpenToView`, `%%EndComments`. Then `%%BeginProlog` / `%%EndProlog` (empty) and `%%BeginSetup`.
* Setup holds gradient definitions (section 5) and **document data**: a `%_`-prefixed dictionary
  serialisation with an `ArtboardArray`. Each artboard has `Name`, `PositionPoint1` and `PositionPoint2`
  (top-left and bottom-right, RelToROrigin), `RulerOrigin`, `ArtboardUUID`, `IsArtboardSelected`,
  `PAR` 1, and `DisplayMark` 0. Then `LastArtboardID`. Real CS6 files sometimes split a PositionPoint
  over two lines.
* After `%%EndSetup`, one line sets the whole graphics state explicitly:
  `0 A 0 Xw 0 Ap 0 D 0 XR 0 O 0 R 0 g 0 G 0 J 0 j 1 w 10 M [] 0 d 0 1 0 0 0 Xy`.
* The file ends with `%%PageTrailer`, `gsave annotatepage grestore showpage`, `%%Trailer` and `%%EOF`.

## 3. Layers

```
%AI5_BeginLayer
1 1 1 1 0 0 1 0 79 128 255 0 50 0 Lb
(Page 1) Ln
0 AE
... objects ...
LB
%AI5_EndLayer--
```

`Lb` takes 14 numbers (as Illustrator CS6 writes them): visible, preview, enabled, printing, dimmed,
multi-layer masks, 1, colour index, r g b of the layer colour, 0, 50, 0. Layer colours in order are
79 128 255, 255 79 79, 79 255 79, and so on. The converter writes one layer per artboard: Fireworks
pages first, then frames and symbol masters.

## 4. Objects and graphics state

Every object starts with `0 A` (unlocked), `0|1 Xw` (hidden) and `0 Ap`. The converter then writes the
full state each time and never relies on it carrying over:

| Operator | Meaning |
|---|---|
| `r XR` | fill rule: 0 non-zero, 1 even-odd |
| `mode opacity 0 0 0 Xy` | blend mode and opacity (below) |
| `0 O`, `0 R` | fill / stroke overprint off |
| `c m y k r g b Xa` / `XA` | fill / stroke colour (RGB, CMYK left at 0) |
| `w w`, `J`, `j`, `M`, `[..] o d` | stroke width, cap, join, miter limit, dash |
| `0 D` | path direction |
| `x y m`, `x y L`, `x1 y1 x2 y2 x3 y3 C` | path construction |
| `f`, `s`, `b`, `n` | paint: fill, stroke, fill+stroke, none. Capitals close the path first |
| `*u` … `*U` | compound path |

**Blend modes** in `Xy` use Illustrator's own numbering: 0 normal, 1 multiply, 2 screen, 3 overlay,
4 soft light, 5 hard light, 6 colour dodge, 7 colour burn, 8 darken, 9 lighten, 10 difference,
11 exclusion, 12 hue, 13 saturation, 14 colour, 15 luminosity. Fireworks' colour burn differs, so the
converter shows Fireworks' render for it instead (11.3 → 0.7/255 on the test file).

**Groups**: `u` … `U`, then `9 () XW`. Illustrator writes this record after **every** group. A group's own
opacity and blend go in an `Xy` line just before it (`mode op 0 0 0 Xy`, `9 () XW`, `0 1 0 0 0 Xy`).
Text objects use `6 () XW` instead.

**Clipping groups** (Fireworks masks): `q`, the content, then the clipping path written last with
`h`, `W`, `n` (close, clip, no paint), then `Q` and `9 () XW`. An inverted (outside) clip is a compound
path: a large rectangle with the shape cut out (even-odd).

**Strokes**: Illustrator strokes are always centred. Fireworks inside and outside strokes become a
double-width stroke clipped to the shape (inside), or to everything except the shape (outside).

## 5. Gradients

Defined once in setup, then referenced by name:

```
%AI5_BeginGradient: (Fireworks Gradient 1)
(Fireworks Gradient 1) 0 3 Bd        % name, type 0 linear / 1 radial, stop count
[
0 1 1 0 1 0 0 2 50 0 Bs              % c m y k r g b, 2 = RGB stop, midpoint 50, position %
0 0 1 0 1 1 0 2 0.5 6 50 50 Bs       % with opacity: "... 2 opacity 6 50 pos Bs"
BD
%AI5_EndGradient
```

Use on a path: `Bb` before the paint operator, then `1 (name) x y angle length a b c d tx ty Bg`, then
the paint, then `0 BB`. Fireworks' angular (conical) gradients are drawn as radial. Other Fireworks
gradient kinds become clipped images.

## 6. Images

```
%AI5_File:
%AI5_BeginRaster
(name) 0 XG
/DeviceRGB XN
[ a b c d tx ty ] w h 0 Xh
[ a b c d tx ty ] 0 0 w h w h 8 3 1 17 1 0 4 4 0 0
%%BeginData: <bytes + 3>
XI
<w·h·3 RGB bytes><w·h alpha bytes>
%%EndData
XH
%AI5_EndRaster
N
```

The matrix maps pixel (u, v), with v down, into art space: (tx + a·u − c·v, ty + b·u − d·v).

## 7. Text

Text is written as editable Illustrator text (tested in CS6, December 2026). Illustrator keeps it in a
text-engine document next to the art: a dictionary with numbered keys, ASCII85-encoded in the setup
between `%AI11_BeginTextDocument` and `%AI11_EndTextDocument`. The art stream refers to a story by index:
`/AI11Text : 0 /FreeUndo , 0 /FrameIndex , N /StoryIndex , 2 /TextAntialiasing , ;`. What CS6 needs:

* The engine is typed. Reals must be written with a decimal point (`12.0`, `.5`, `-.25`) and integers
  without one. An integer where a real belongs makes CS6 report "the illustration ended unexpectedly".
* `/RulerOrigin` follows the main `/AI11TextDocument` only, not `/AI11UndoFreeTextDocument`.
* One paragraph run per paragraph (each ending in `\r`). One run over several paragraphs puts them all
  on one line.
* Point text frame: origin `[X Y]` and a matrix `a b c d tx ty` on the canvas (y down). CS6 applies the
  matrix's linear part to the ruler origin as well, so tx, ty compensate for it.
* Fixed-width Fireworks boxes become area text: the frame holds the box as a closed path of 4 curve
  segments in canvas coordinates (`/0 1` = area type, `/7 /8` = 18 pt gutters). CS6 places the first
  baseline a "d" height below the box top, and wraps the text itself. Its line breaks matched Fireworks'
  on the test files.
* Paragraph justification: 0 left, 1 right, 2 centre, 3 justify with the last line left, 6 justify all
  lines (Fireworks' justified text). Character key 6 = horizontal scale (Fireworks' horizontal stretch).

* Character keys (checked against a text test file saved by Illustrator CS6): 9 baseline shift (up), 54 stroke paint,
  57 stroke on, 58 fill first (false: the stroke is painted under the fill, CS6 honours it), 62 line join,
  63 stroke width, 35 = 2 rotated Roman glyphs in vertical type (1, the default, upright). Paragraph keys:
  1 first-line indent, 2 left indent, 3 right indent, 4 space before, 5 space after, 9 hyphenation (written
  false: Fireworks never hyphenates). Fireworks adds no space before the first paragraph or after the last.
* Text strokes: centre strokes as they are; an outside stroke becomes a double-width stroke under the fill;
  an inside stroke is approximated by a centre stroke of the same width (the glyphs look a little bolder).
* Vertical type: frame key `/2 /1 2`. Point type's anchor is the first column's centre line at the top of the
  em box; columns run right to left. Fireworks' columns (paragraphs, and words wrapped at the box bottom) are
  written as paragraphs, the column pitch as leading. Fireworks' left-to-right vertical text is drawn right to
  left by Fireworks CS6 itself, so it is written the same way.
* Skewed or stretched text keeps its full matrix in the point-text frame.
* Type on a path (Fireworks' rotate orientation; checked against a type-on-a-path test file saved by Illustrator CS6): the frame is
  `/0 << /1 << /0 [8 reals per cubic segment: start, control, control, end, canvas coordinates] >> /2 << /0 2
  /6 [start end] /11 << /4 15 (open) or 13 (closed) /6 false /7 false >> >> >>`, start and end as segment
  parameters (Fireworks' offset is converted from a length). The art stream gives the path inside the text
  object: `/Art : X= <state> path ops N|n 1 An X+ ; /ConfiningPath ,`. Straight segments get their handles a
  third of the way along. The skew and vertical orientations stay Fireworks pictures with a hidden copy.
* CS6 refuses type on a path ("not enough memory") unless the document settings hold the special-character
  table (`/1 /0 /0`) and the quote-mark table (`/1 /0 /9`); point and area text open without them. Both are
  always written, as CS6 writes them.
* Fonts go by PostScript name. A family name from a Fireworks file whose font isn't installed ("Comic Sans
  MS") makes CS6 substitute a font: it is written without spaces, the style after a "-" (`ComicSansMS-Bold`),
  with the Monotype names (`ArialMT`, `TimesNewRomanPSMT` ...) from a small table.
* An empty first paragraph is kept (ad.ai starts with one), and each run carries its paragraph's own leading.
* Type on a path effects: frame key `/11 /1` = 1 Skew, 2 3D Ribbon, 3 Stair Step, 4 Gravity (none: Rainbow), from
  a path-effects test file saved by Illustrator CS6. Fireworks' upright mode becomes Stair Step, skew vertical Skew, skew horizontal 3D Ribbon.
* Paragraphs aligned differently in one text object become area text (point text has one anchor), each paragraph
  with its own justification. Justified paragraphs use word spacing 100-133% and letter spacing up to 50%, like
  Fireworks' letter spreading.
* A text object is preceded by `0 A` and `0 Xw` (`1 Xw` hides it, used for the editable copy under a picture).

No composed glyph layout is written: Illustrator lays the text out when it opens the file. Fonts are found by PostScript name, also with spaces and hyphens
removed, because Java reports the full name as the PostScript name for `.ttc` fonts.
`-Dfw.ai.text=outline` writes all text as outlines.

## 8. What the converter does where Illustrator has no equivalent

Fireworks bitmap masks become Illustrator opacity masks: after the masked group, `%_/ArtDictionary : %_/Mask :
%_X= %_u` + the mask as a `/DeviceGray` raster (Fireworks' inverted brightness times alpha: white shows) +
`%_U %_9 () XW %_X+` and the mask flags (Linked 1, Inverted 0, Clipping 1, Disabled 0) `; (AI9_Mask) ,`;
the group's style record then ends `mode opacity 0 2 1 Xy`. Photoshop Live Effects holding only a drop
shadow, outer glow, inner glow or inner shadow become the matching Illustrator live effects.

Blend modes Illustrator lacks use the nearest Illustrator mode (editability first; Average is Normal at half the
opacity); only Erase and the single-channel modes stay pictures.

In hybrid mode, other live effects are drawn with
Fireworks' own cached render of the object. Where there is no cached render, the matching crop of the
page's flattened image is used (padded by 1 px). The editable object is kept next to it as a hidden
object.

## 9. What Illustrator CS6 requires (tested in CS6, December 2026)

The writer now produces CS6-style files by default (`-Dfw.ai.version=24` gives the 2020 layout). Illustrator
CS6 opens them natively, with no "newer version" dialog, after these fixes. Each fix was checked by opening the
file in CS6 and exporting PNGs:

* Header Creator 16.0, `%AI5_FileFormat 12.0`, private data `%AI12_CompressedData` + zlib (ContainerVersion 11).
* No `AE` after `Ln`: CS6 stops with "illegal or misplaced operator".
* Art in page coordinates: y up from the bottom of the lowest artboard. Each artboard's `RulerOrigin` is its
  bottom left on the 16383 pt canvas, with the artboards centred.
* Gradient definitions as CS6 writes them: `N Bn` first; `Bd`, `[`, a sampled colour ramp per segment
  (7 channels, each a constant or `<hex>`, then `4 %_Br`), `[`, each stop as `... 2 opacity 6 mid pos %_BS`
  plus `%_... Bs`, then `BD`. Linear stops are listed from the end back to the start (in ascending order they
  draw reversed); radial stops run from the centre out.
* Gradient placement: CS6 ignores `Bg`'s origin, angle and length (it always writes `0 0 0 1`). It places
  the gradient by `Bg`'s matrix applied to its default fit (linear: bounding box left middle to right middle;
  radial: box centre, radius half the width). That matrix is in canvas space with y down:
  X = Ox + x, Y = K - y (K = the document ruler origin's top). `Bg` ends with an extra `1`. `Xm` (linear) or
  `Bh` + `Bm` (radial) follow as art-space hints.
* Closed paths repeat their first point (CS6 drew a 4-point rectangle with a curved closing edge).
* A group with its own opacity or blend ends with `mode opacity 0 2 0 Xy`, `0 0 Xd`, `6 () XW`.

Scores against Fireworks in CS6 (0-255 mean difference over white): gradients 0.49, all 46 blend modes 2.4,
colour filters 0.00, masks 0.07, bitmap mask 0.00, strokes 0.29, textures 0.51, bevels 2.1, group blends 5.2,
ls2 page 1 2.3 (text differences only).

### Live effects (art styles)

Drop Shadow, Inner Shadow, Outer Glow, Inner Glow, Gaussian Blur and Feather are written as Illustrator live
effects on any object, laid out like CS6's own files:

* A solid-filled, unstroked path is written twice: first a group with its saved appearance (`u ... U`,
  `0 0 Xd`, `6 () XW`), then the live path with `%_` in front of each line, ending `%_n`, and `1 (Anon N) XW`
  naming its art style, which holds the fill colour.
* Anything else (text outlines, groups, symbol instances, bitmaps, stroked or gradient paths) gets the effects
  on a group, as CS6 writes an effect applied to a group or text: the saved appearance group (`u ... U`,
  `0 1 0 0 0 Xy`, `0 0 Xd`, `6 () XW`), then the live group `%_u ... %_U` (its contents keep their own paint,
  every line prefixed `%_`; inside it raster data ends `%_%%EndData`, with `XI` bare), then `1 (Anon N) XW`.
  Its art style's Stroke and Fill Style have no paint (`0 1 0 0 0 Xy`, `0 J 0 j 1 w 10 M []0 d`, `0 XR`,
  `0 0 Xd`).
* Art styles go in the setup, in `%AI5_Begin_NonPrinting` / `Np` / `%AI9_BeginArtStyles` ... `%AI9_EndArtStyles`.
  A style is a Chain Style Filter holding a Stack (Stroke Style, Conduit, Fill Style), then the effects
  (`Adobe Drop Shadow`, `Adobe Outer Glow`, `Adobe Inner Glow`, `Adobe PSL Gaussian Blur`, `Adobe Fuzzy Mask`
  for feather), then the Blend Style (opacity and blend mode).
* CS6 does not re-run live effects when it opens a file: it shows the saved appearance until the object is
  edited. So the saved appearance is Fireworks' own render of the object, or a crop of the flattened page when
  the file has none. An object with its own opacity or blend (which the style applies on top, so a page crop
  would show them twice), or one with neither a render nor a crop, gets the object drawn alone, with its effects
  and without its opacity and blend, by the SVG converter (`SvgConverter.solo`). CS6 shows those right after
  opening (round 25). Colour adjustments around a page crop are not applied
  to it again (the crop already shows them).
* Sizes, fitted against CS6's own rendering: shadow blur 0.55 x Fireworks' softness, Gaussian blur 2.8 x
  Fireworks' radius, feather 1:1, outer glow blur 0.4 x softness + 0.5 x width, inner glow width + softness.
  Illustrator's glows have no solid width, so wide hard glows stay approximate. Effects are written in reverse
  of Fireworks' list (feather first), so a glow listed after a shadow in Fireworks is shadowed in Illustrator too.
* Inner Shadow has no Illustrator equivalent: it becomes a dark Inner Glow (`blnd` 1, Multiply) from the edges,
  without the offset. The saved appearance is exact; edited objects show the glow all round.
* Colour adjustments (Hue/Saturation, Brightness/Contrast, Levels, Curves, Invert) leading an object's effect
  list are applied to every colour inside it: fills, strokes, gradient stops (with extra stops every 1/16 of a
  segment, since the adjustment bends the ramp), effect colours and bitmap pixels. The colours stay editable; the
  adjustment itself is not kept. Color Fill and adjustments after other effects make the object a picture.
* CS6 round 14-18 (cs6-layout-shaded-2, 1600 x 1600): editable share 58% -> 89%; saved appearance 2.52/255 from
  Fireworks (container fonts), live after editing 3.58; adjust-filters 0.78; fx-sweep saved 0.00.

## 10. Open questions

* Txt2 editable text, symbols (`%AI10_` symbol records), spot colours, and the `v`/`y` curve shortcuts
  (read but not written).
