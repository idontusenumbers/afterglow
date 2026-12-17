# Affinity .af format

Affinity (version 3, by Canva; also Designer, Photo and Publisher 2) saves documents as `.af` files.
The format is not published. This document was worked out from documents Affinity saved, either by its
scripting API or by hand. Small probe documents (empty, one rectangle, a moved rectangle, a triangle, a
Bézier curve, an open path, a slice) were compared byte for byte. The converter's writer is `net.obive.afterglow.af`
(`AfContainer`, `AfModel`, `AffinityDirect`, `AffinitySlices`). Affinity opens what it writes.

Conventions: integers are little-endian. "Tag" means a 4-character code stored **reversed** (the class
`Pers` appears as `sreP` in the bytes). This document writes tags the readable way round.

## 1. Container

| Offset | Content |
|---|---|
| 0 | magic `00 ff 4b 41` |
| 16 | u64 offset of the file table (`#FT4` marker) |
| 24 | u64 offset of the `ff ff ff ff` before `Thmb` (thumbnail) |
| 32 | u64 sum of the compressed file sizes (equals doc.dat's frame size only in single-file documents) |
| 60 | u32 file count + 1 |
| 72 | `#Fil` |
| 76 | zstd frame of `doc.dat` |

* Every further file is `ff ff ff ff` `#Fil` + a zstd frame. Then come `ff ff ff ff` `#FT4` and the file
  table, then the thumbnail (`Thmb`, PNG) and metadata (`XMPD`).
* **File table**:
  * Header: u32 0, u32 0, u32 stamp, u32 0, u64 thumbnail offset, u64 sum of compressed sizes, u64 0,
    u64 file count, u32 byte size of the entries (and directory record), 3 bytes (`01 00 00` when a `d/`
    directory exists).
  * Then one entry per file: u32 id, u8 0, u64 offset (of its `#Fil`), u64 size, u64 compressed size,
    u32 CRC-32 of the data, u8 flags (02 doc.dat, 42 others), u32 0x22, u32 CRC-32 of the compressed
    data, u16 name length, name.
  * Then, for the directory: u32 2, u64 number of files in it, `d/`.
* **Thumbnail block** (what Finder and Quick Look show): `ff ff ff ff` `Thmb`, u32 1, u32 length of the
  rest of the block, u32 29 (offset of the PNG in the block), u32 0, u32 PNG length, u8 1, then the PNG.
  Affinity stores the spread fitted in 1024 px; the converter stores Fireworks' flattened image the same
  way (the template's own 100 px thumbnail used to show through).
* File names: `doc.dat` (id 1), then `d/` + a hex counter written **reversed** (counter 16 = `d/01`),
  with id = counter + 1.
* **Editing in place** (as `AffinitySlices` does): doc.dat's frame ends at the next `ff ff ff ff #`. The
  converter's zstd output is much smaller than Affinity's, so the gap is padded with a zstd *skippable
  frame* (magic 0x184D2A50). Then only doc.dat's size and its two CRCs change in the table.

## 2. doc.dat stream

`00 ff 4b 53`, `02 00`, then the root object: class `Pers`, u16 version 1, u32, then its fields. The root
is not 0-terminated; the stream just ends.

A **field** is a type byte, a tag, then the value. An object's field list ends with a `00` byte.

### Value types

| Type | Size / layout |
|---|---|
| 01 | u8 |
| 02 | u16 |
| 03, 07, 2a, 09, 34, 2f, 38 | 4 bytes (int32, int32, enum, f32, …; 38 = colour bytes) |
| 04, 08, 0a, 15 | 8 bytes (u64, i64 date, f64, 2 × int32) |
| 17, 21, 24, 44 | 16 bytes (GUID or int4, 4 floats, vec2 of doubles, RGBA floats) |
| 48 | 20 bytes (CMYKA floats) |
| 26 | 32 bytes (rect: 4 doubles) |
| 28 | 48 bytes (affine a b c d e f: x′ = a·x + b·y + c, y′ = d·x + e·y + f) |
| 29 | bool (1 byte) |
| 2b | string: u32 length + UTF-8 |
| 2c | blob: u16 length + bytes |
| ab | string vector: u32 byte size, u32 count, data |
| 33 | file reference: 4-char tag (`DatI`) + u32-length string (`d/1` names a container file) |
| 0x80 \| T | vector of T: u32 count, then the values (exception: 0xaa holds count + 1 u16 values) |
| 30 | `Data` blob inside curves (section 3) |
| 31 | object (with id) |
| 32 | inline value object (no id): u8 kind (0 null), class header, fields, 00 |
| b1 | list of objects: u32 count, then that many object values |
| b2 | value list: u32 n, class tag + u16 version (always, even when n = 0), then n × (u8 kind, fields, 00) |

Tags can contain non-ASCII bytes, so never assume they are text.

### Objects (type 0x31)

u8 kind:

* 0: null.
* 2: reference to an object defined earlier (u32 id).
* 1: new object. u32 id, then u8 classKnown:
  * 1: the class tag follows (the class was declared earlier in the stream).
  * 0: a full class header follows: tag, u16 version, "prefields" (a normal field list, usually empty,
    ended by 00), then the base class: `02` = none, `00` = the base class's full header follows
    (recursively), `01` = the base class is already known and its tag follows.
  * Then the object's fields, ended by 00.

Rules learned the hard way:

* A class is declared in full **only at its first use** in stream order. Declaring it again, or using
  classKnown = 1 before the declaration, gives PARSE_FILE_ERROR.
* An object must be defined at its first appearance in stream order. A reference before the definition
  fails.
* Ids need not be sequential (an injected object with id 9999 loads fine).
* When copying subtrees, give each top-level copy its own id map, and deep-copy shared counted arrays.
  Sharing them made every text object 48 pt.

## 3. Document content

* **Child lists** (`Chld`) are stored **bottom first**.
* **Spread and artboards**: an artboard is a shape node with exactly **one** fill. A second fill makes the
  export blank.
* **Curves**: a PolyCurve node's `Crvs` (inline `PCvD` v1) has a `Data` field (type 0x30) laid out as
  u16 1, u8 3, u32 curveCount, then per curve:
  * 0x29 closed (u8), 0xac, u32 n, u16 18 (entry size), then n entries of [f64 x][f64 y][u16 kind].
    Kind 1 = anchor, 0x100 = out-handle of the previous anchor, 0x200 = in-handle of the next.
  * The order is P0, out, in, P1, out, in, P2, … A closed curve repeats P0 at the end. Line segments use
    handles equal to their anchors.
  * One tail byte follows the last curve. Then the node's `CvsB` bounds (x0, y0, x1, y1 doubles).
* **Transforms**: `Xfrm` is a 0x28 affine. Text has no `Xfrm`.
* **Fills**: `FDsc` fill descriptor. The colour is `RGBA` with `_col` = 4 floats. A solid fill is `FilS`,
  a gradient `FilG`, a bitmap fill `FilB` (`Bitm` DyBm; `ExtT` 3 = repeat, 1 = none; `FDeX` maps the
  image's −1..1 square into the shape).
* **Strokes**: `LDsc` line descriptor with `LSty` style (weight, cap, join). Draw order (`DrwO`) is a
  leading 0, then 0 per fill and 1 per stroke.
* **Blend modes**: `Blnd` (enum) and `PasT` go right after `SrPB`. Affinity's numbering:

  | Mode | Code | Mode | Code | Mode | Code |
  |---|---|---|---|---|---|
  | Normal | 0 | Darken | 1 | Multiply | 2 |
  | Colour Burn | 3 | Lighten | 4 | Screen | 5 |
  | Colour Dodge | 6 | Add | 7 | Overlay | 8 |
  | Soft Light | 9 | Hard Light | 10 | Vivid Light | 11 |
  | Pin Light | 12 | Hard Mix | 13 | Difference | 14 |
  | Exclusion | 15 | Subtract | 16 | Hue | 17 |
  | Saturation | 18 | Luminosity | 19 | Colour | 20 |
  | Average | 21 | Negation | 22 | Reflect | 23 |
  | Glow | 24 | Erase | 25 | Darker Colour | 65538 |
  | Lighter Colour | 65542 | Linear Light | 65551 | Contrast Negate | 131100 |
  | Linear Burn | 196613 | Divide | 262165 | Pigment | 393217 |

* **Images** (`ImgN` → `DyBm`):
  * Each channel (R, G, B, A) is a group of `TWiK`/`THiK`/`IdxK` (one `Blck` per 256 × 256 tile) and
    `StaK` (4 per tile).
  * A tile is a container file of exactly 65,536 bytes, **delta-coded as one run over the whole tile**:
    each byte minus the one before, with rows continuing from the previous row's end and the run starting
    from 0. Outside the image the plane is 0.
  * Mip levels (`MW`/`MH`/`MI`/`MT`) and the `Blck` `Rect` are optional.
* **Bitmap masks**: a mask raster `MRst` goes in the group's `AdCh` (after `Chld`). Its `DyBm` has
  `Frmt` 6 (one channel), `LInf`/`TInf` 0, and `BitR` = `BitI` = (0, 0, w, h).
* **Text**:
  * `Stry` → `Blok`: `StBl`, `Glyp`, `Utf8` (paragraph break U+2029, closing NUL).
  * Glyph attribute runs `GAtt` → `GlAR` (`Indx` = exclusive end index). Doubles (file index = enum + 3):
    0 size, 4 character spacing (in em: 0.01 = 1% of the size; the script API CharacterSpacing uses the same unit), 13 absolute leading. Objects: 0 fill (`FDsc`), 1 pen,
    2 stroke (`LDsc`). Fonts (`DFnt`): set `Post` (PostScript name), clear `Famy`/`Ribi`.
  * Paragraph runs `PAtt` → `PaAR`. Ints: 0 alignment (0 left, 1 centre, 2 right, 6 justify all),
    1 = 2 for exact leading. Doubles: 1 leading, 5 space before, 6 space after.
  * **Art text** (`TxtH`, `ArFr`): `FrmB` = x0, baseline − ascent, x1, baseline. `ArtV` ascent is
    about 0.72 × size.
  * **Frame text**: `CoFr` with `FrmB` and column width `ColW`.
* **Slices**: a document-level 0xb1 list `Slcs` of `Slic` objects (v1, no base). Fields: 0x29 `Edtb` 1,
  0x29 `MEtb` 1, 0x2b `ExFn` (slice name), 0x31 `XCfg` = reference to the document's export
  configuration object, 0x29 `ExIn` 1, 0x17 `Rect` = 4 × int32 left, top, right, bottom in px. A 10 × 10
  slice at 25, 25 is stored as 25, 25, 35, 35.

### Adjustment layers (measured 2026-12-15)

Fireworks colour adjustments on shapes and groups are written as adjustment layers inside the object
(children of a curve go in a `Chld` list added after `avin`; in a group they go last in `Chld`). They apply to
that object only, in child order (bottom first). Each is an `AdjR`-based node holding an inline parameter
block `AdjP` and a document-sized mask bitmap (`Bitm` = DyBm Frmt 6 with no tiles, `BitR` = 0,0,w,h);
prototypes are in `resources/net/obive/afterglow/af/adjust.dat` (Affinity's own save, personal metadata blanked).

| Class | AdjP | Fields (float) |
|---|---|---|
| HsRA (HSL Shift) | HSSP | HueA = hue shift in turns (Fireworks hue / 360), SatA, LumA; HueC/SatC/LumC per-range vectors, RngC ranges |
| LeRA (Levels) | LevP | Blac, Whit, Gamm, OutB, OutW (master); BlkC/WhtC/GamC/OBlC/OWhC 5-float channel vectors; Spac 2 = RGB |
| RcRA (Recolour) | RecP | RecH = hue in turns, RecS 0..1, RecL |
| InRA (Invert) | none | |

Mapping (rendered in Affinity and compared, mean error 0.6/255 on adjust-filters):
- Hue: exact. Script API hueShift = -hue x pi / 180.
- Saturation decrease: exact (S x (1 + s)). An increase can't match (Affinity S / (1 - a), Fireworks S + (1 - S) f);
  the writer uses the a closest on average (editable layers are preferred over exact pictures).
- Lightness: Levels output range (l < 0: OutW = 1 + l; l > 0: OutB = l), exact. Affinity's own luminosity shift
  differs.
- Colorize: Recolour (hue, saturation, lightness 0), exact.
- Levels in Affinity is the unclamped line through (Blac, OutB) and (Whit, OutW); Gamm g gives x^g (Fireworks
  gamma is x^(1/g)). Fireworks clamps between steps, so input range, gamma and output range are separate nodes.
  Channel vectors BlkC/WhtC/GamC/OBlC/OWhC: index 0 red, 1 green, 2 blue, 3 alpha, 4 unused.
- Brightness b: one Levels node (b > 0: Whit 1 - b, OutB b; b < 0: Blac -b, OutW 1 + b). Contrast slope k around
  148/255: k > 1 narrows the input range, k < 1 the output range.
- Curves (CrRA, AdjP inline with Spln objects Mast, C1Sp red, C2Sp green, C3Sp blue, C4Sp alpha, C5Sp, plus Min_ 0
  and Max_ 1): each Spln has Cnt points and Vals = x..., y..., second derivatives... of a natural cubic spline
  (Bnd1/BndN 1e300 = natural ends), Linr false. Affinity draws the same spline as Fireworks (within 1/255).
  Identity slots share one Spln object (defined at its first slot, referenced after). Prototype: af/curves.dat.
- Color Fill: inside a curve, a rectangle child with the colour, opacity and blend mode (the curve clips it). On
  groups and bitmaps, normal / multiply / screen are per-channel Levels output ranges (exact).
- Inside an image (ImgN) an adjustment child needs Xfrm = inverse of the image's Xfrm (after TrFV).
- Gradients: a last stop below position 1 left a gap past it in Affinity; the writer adds end stops at 0 and 1.
- Character spacing (GAtt Doub 4 and the script API CharacterSpacing) is in em.

### Bevel/Emboss and Outline layer effects (measured 2026-12-16)

Layer effects sit in the node's `FiEf` object list. `BevE` (version 1, base `LigE`, then `FilE`) fields in
saved order: `Enab`, `BlnM` + `Opac` (highlight blend and opacity), `SclO`, `Dept`, `Radi`, `Disr` (1),
`Sftn`, `Prof` (a `Spln` profile, or null for Affinity's default rounded edge), `Beve` (0 inner, 1 outer,
2 emboss, 3 pillow), `Azim` and `Elev` (radians), `Invt`, `ShBM`, `ShOp`, `ShCl`, `HiCl` (RGBA objects).
Profiles are natural splines like the Curves ones: the script API's Linear preset is Cnt 2, Vals 0 1 / 0 1 / 0 0.
The Outline effect is `Strk`: `Enab`, `BlnM`, `Opac`, `SclO`, `Radi`, `Alig` (0 outside), `Ftyp` (0 solid),
`Colr`, and an unused gradient fill `GrFl`. Prototypes: `resources/net/obive/afterglow/af/bevel.dat`.

Fireworks mapping (bevels.png, Fireworks contrast c = BevelContrast / 100): highlight white, Screen, opacity c;
shadow black, Multiply, opacity 0.8 c; radius = BevelWidth; elevation 45 degrees; azimuth = LightAngle. The
flat slope uses the Linear profile at depth 1, which gives Fireworks' hard chisel to within 2/255 on the facets.
The other slopes (smooth, sloped, frames, ring, ruffle) are closer with the default profile at depth 3. The
outer bevel adds an Outline (outside, radius BevelWidth, OuterBevelColor) below the bevel. Raised/inset
embosses that hide the object have no Affinity equivalent (the effect needs the object's pixels) and stay
pictures, as do button-state bevels.

### Symbol instances drawn larger than their master

The converter bakes an instance's scale into the coordinates, so nothing transforms the nodes afterwards:
stroke weights and layer-effect sizes (shadow radius and offset, blur radius) are multiplied by the
instance's scale too, as Fireworks scales them. In the script route the instance is scaled by a transform
after it is built; layer effects don't follow that transform, so the runtime sizes them up itself.

### Shadows and glows (Shad)

Measured in Affinity (scratch files fx1/fx2): an outer shadow of radius R is a Gaussian of sigma about
0.69 R^0.75 (R 5, 10, 20 give sigma 2.3, 3.9, 6.5). `Comp` is 1 - intensity, and intensity divides the alpha
(alpha / Comp, clipped to 1). `BlnM` 2 = multiply (shadow default); outer glow (class OutG, not in the template)
defaults to Screen. The writer maps a Fireworks blur B (sigma B/2, as in the SVG output) to R = (B/2 / 0.69)^(4/3).
Fireworks glows (width W, softness S) have no Affinity spread, so they are written as a shadow with offset 0 whose
radius and Comp are fitted to the edge profile of "grow by W, then blur" (`AffinityDirect.affinityShadow`).

## 4. Scripting API facts (Affinity 3)

These matter when generating test documents:

* Nodes are added with `AddChildNodesCommandBuilder`. `cmd.newNodes` lists them top first.
* `eval` and `new Function` are blocked, and `require` caches modules, so use new file names when
  reloading.
* Scripts can only touch the Desktop.
* Export slices can't be created by script (`node.exportConfig` is null), which is why slices are added
  by editing the file.
* `FileExportOptions` (from `/document.js`) presets cover PNG, JPEG, GIF, TIFF, SVG, EPS, PDF, PSD,
  EXR, HDR, TGA, WebP, JPEG XL, EPUB, DWG/DXF and Canva. There is **no Illustrator (.ai) export**.

## 5. Open questions

* Many header fields and per-node blocks are copied from a template rather than understood: `TrCn`,
  `PFrT`, `xBrS`, `GooP` (GUID)… Everything Affinity needs is preserved by cloning nodes from a reference
  document.
* Master pages and linked symbols.
