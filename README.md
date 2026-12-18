<p align="center">
<img src="src/main/resources/net/obive/afterglow/icon.png" width="256" alt="Afterglow icon">
</p>


# Afterglow: Fireworks PNG converter

Vibe coded with Claude


A cross-platform GUI and command line program that reads the native Macromedia/Adobe Fireworks PNGs and outputs to:

* SVG
* PDF
* Adobe Illustrator (.ai)
* Sketch (which Figma also opens)
* Affinity (.af)

Maintains editable (when the output format supports it):

* Vector paths, editable text, raster objects, symbols
* Layers and masks
* Gradients and live effects
* Slices, pages and animations


<img src="docs/screenshot.png" width="1500" alt="The Afterglow app with six files loaded and the demo file selected: the files list, the fonts list, the converted SVG preview, and the table of how each feature converts to each format">

### The demo file, converted and opened in each format's own app

Sketch:

<img src="docs/native/sketch.png" width="1500" alt="The converted demo open in Sketch, with every layer group expanded in the Layers list">

Affinity:

<img src="docs/native/affinity.png" width="1500" alt="The converted demo open in Affinity, with the Layers panel showing the artboards, symbols and expanded groups">

Adobe Illustrator CS6:

<img src="docs/native/illustrator.png" width="1500" alt="The converted demo open in Adobe Illustrator CS6, with the Layers panel expanded">

SVG in Inkscape:

<img src="docs/native/svg-inkscape.png" width="1500" alt="The converted SVG open in Inkscape, with the Layers and Objects panel expanded">

PDF in Preview:

<img src="docs/native/pdf-preview.png" width="1500" alt="The converted PDF open in macOS Preview">

## Download and install

Every push to `main` makes a new [release](https://github.com/idontusenumbers/afterglow/releases/latest).
Each app bundles its own Java runtime, so you don't need Java installed.

| File | For |
| --- | --- |
| `Afterglow-X.Y.Z-mac.dmg` | macOS on Apple silicon |
| `Afterglow-X.Y.Z-windows.zip` | Windows |
| `Afterglow-X.Y.Z-linux.tar.gz` | Linux |
| `afterglow-X.Y.Z.zip` | Any OS with Java 17 or newer; also the command line |

### macOS

Afterglow is not signed or notarized with an Apple Developer certificate, so macOS blocks it the first
time with a warning that Apple could not verify it is free of malware. To install and open it:

1. Open the .dmg and drag Afterglow to Applications.
2. Open Afterglow from Applications. macOS refuses; click Done (not Move to Trash).
3. Open System Settings > Privacy & Security, scroll down to the line saying Afterglow was blocked,
   and click Open Anyway. Confirm with your password, then click Open Anyway once more.

After that it opens normally. On macOS 14 and older you can instead right-click (Control-click) the
app, choose Open, and click Open in the dialog.

If macOS instead says Afterglow "is damaged and can't be opened", or Open Anyway doesn't appear, remove
the download quarantine flag in Terminal and open it again:

```
xattr -dr com.apple.quarantine /Applications/Afterglow.app
```

### Windows

Unzip the whole folder somewhere (for example your Documents or `C:\Program Files`) and run
`Afterglow.exe` inside it; keep the other files next to it. The app is not code-signed, so SmartScreen
may show "Windows protected your PC" the first time: click More info, then Run anyway. If Windows
blocks the zip itself, right-click it before unzipping, choose Properties, tick Unblock and click OK.

### Linux

```
tar -xzf Afterglow-X.Y.Z-linux.tar.gz
./Afterglow/bin/Afterglow
```

### Any OS with Java

Unzip `afterglow-X.Y.Z.zip` and run `bin/afterglow` (`bin\afterglow.bat` on Windows). With no
arguments it opens the window; with arguments it is the [command line](#command-line).

### Updates

The app checks GitHub for a new release once a day (turn this off under Help > Check for Updates
Automatically, or check by hand with Help > Check for Updates…). When you choose Update and Restart, it
downloads the package for your system, checks it against the release's `SHA256SUMS`, quits, swaps the new
version in and opens it. If the new version doesn't start within two minutes, the previous one is put back.
The app updates itself only where it can write to its own folder (not from the disk image, or from Program
Files); otherwise, and for the Java zip, it opens the download page instead.

## Desktop app

Drop a Fireworks PNG onto the window (or the Dock icon, or use Open…). It shows:

* the converted SVG next to Fireworks' own flattened image (tabs), with a page picker for multi-page files;
* a Fonts list on the left with every font the file uses: ✔ installed, ✔ added (by you), or ✘ missing.
  Drop .ttf/.otf/.ttc files (or a folder of them) onto it or the window to add missing fonts. Added
  fonts are used for the preview and the PDF/AI (as outlines), embedded in the SVG as `@font-face`
  data (.ttc collections can't be embedded), and remembered next time;
* a grid of everything that could not be converted exactly: one row per item (object feature, blend
  mode or live effect, plus one summary row for all text) and one column per format (SVG, PDF,
  Illustrator, Sketch/Figma, Affinity), saying what happens to that item in that format. The first row holds each format's
  `.svg`, `.pdf`, `.ai`, `.sketch` or `.af` (Affinity document) icon: drag one to Finder/Explorer, the desktop or another app to save it
  there, or click it to pick a location. The `.ai` file is a native Illustrator document: see
  [Illustrator](#illustrator).

The mode menu switches between hybrid, vector and raster conversion, and the grid's mode row (with the
line above the grid) says what the chosen mode means for each format:

| Mode | What you get | SVG / PDF | Illustrator / Sketch / Figma / Affinity |
|---|---|---|---|
| Hybrid (default) | Editable vectors; Fireworks' own picture only for objects a format can't reproduce, with the editable copy kept next to it, hidden | Looks closest to Fireworks while staying editable | Native layers; Fireworks' picture where the app has no equivalent |
| Vector | Everything editable, never Fireworks' pictures; effects, brushes and blends a format lacks are approximated | Smallest, fully editable; some objects look different | Native layers only |
| Raster | Every object is Fireworks' picture of it | Looks exact; objects can't be edited as shapes or text | Pictures in layers, editable copies hidden |

PDF files also turn live filters into images. PDF has no way to draw most blend modes, so on the page
Fireworks saved a picture of, a blended object is drawn from that picture, cut to the object; on other pages
and in vector mode it is drawn as Normal.

The grid's **Match with Fireworks** row estimates how close each export looks for the open file: the
export is drawn in the app and compared with the flattened image Fireworks saved in the PNG, and the
cell gives the share of pixels that match (no channel off by more than 24 of 255). SVG and PDF are
measured. Illustrator, Sketch, Figma and Affinity can't be drawn in the app, so they show how many of the
table's items that format approximates (Fireworks' own pictures, outlined text and slices look exact and
don't count). Pages other than the one Fireworks flattened have no image to compare against.

The **Editability** row below it shows how much of each export stays editable: the share of visible
objects written as real shapes, text and images rather than as Fireworks' own picture of the object
(text written as outlines, in PDF and Illustrator, counts half). SVG and PDF are measured for the page
shown; Illustrator, Sketch/Figma and Affinity for the whole document. Raster mode scores lowest, vector
mode highest; hybrid sits between, trading a little editability for a closer match.

The preview is drawn with [JSVG](https://github.com/weisJ/jsvg). JSVG ignores CSS blend modes, so the
app cuts the drawing at each blended object, renders the pieces separately and blends them itself;
it matches Fireworks' own image closely. The PDF/AI exports go through [PDFBox](https://pdfbox.apache.org/)
and take blend modes from Fireworks' picture where they can (the grid says which); the SVG keeps them live. Bevel and emboss filters
also look a little different from a browser.

The grid's second row gives each file's size, with the gzip-compressed size in brackets; it is
measured in the background and fills in when ready. The Original column describes the Fireworks file
itself, and its icon drags out the original PNG.

### Building the .app and .exe

Needs a JDK 17 or newer (with `jpackage`, which every full JDK has). The app bundles its own Java
runtime, so the people who use it need no Java. jpackage cannot cross-build: make the Mac app on a Mac
and the Windows one on Windows.

```
./gradlew packageMac                  # build/package/Afterglow.app
./gradlew packageMacDmg               # build/package/Afterglow-1.0.0.dmg
gradlew.bat packageWindows            # build\package\Afterglow\Afterglow.exe (copy the whole folder)
gradlew.bat packageWindowsInstaller   # a Setup .exe; needs the WiX toolset installed
./gradlew run                         # just open the window from source
```

The app is not code-signed: see [Download and install](#download-and-install) for opening it the first time.

## Command line

### Installing

```
./gradlew installDist     # every format; gives build/install/afterglow/bin/afterglow (afterglow.bat on Windows)
./build.sh                # or: a small afterglow.jar with only a JDK 11+ (SVG, Sketch and Affinity script only)
```

`bin/afterglow` opens the window when run with no arguments, and is the command line with them. Put
`build/install/afterglow/bin` on your `PATH`, or copy the whole `build/install/afterglow` folder somewhere.
The jar from `build.sh` runs as `java -jar afterglow.jar ...` and takes the same options; it leaves out PDF,
Illustrator and `.af` output, which need libraries only the Gradle build includes.

### Usage

```
afterglow [options] INPUT... [-o OUTPUT]
afterglow INPUT.png OUTPUT.ext
```

`INPUT` is a Fireworks PNG or a folder of them (plain PNGs in a folder are skipped). Without `-o`, each
output is written next to its input and named after it. Examples:

```
afterglow layout.png                              # layout.svg next to layout.png
afterglow layout.png layout.ai                    # the format comes from the extension
afterglow -f svg,pdf,ai layout.png                # three files at once
afterglow -f sketch -o converted/ designs/        # every Fireworks PNG in designs/, into converted/
afterglow --mode vector --report notes.txt *.png  # no cached renders; collect the notes in one file
```

### Options

| Option | Meaning |
|---|---|
| `-o`, `--output PATH` | The output file, for one input in one format, or the folder to write to. It is a folder when it exists as one, ends in `/`, or when there are several inputs or formats. A document with several pages gives one SVG or PDF per page (`name-page1.svg`, ...). |
| `-f`, `--format LIST` | One or more of `svg`, `pdf`, `ai`, `sketch`, `af`, `affinity`, separated by commas. Default: from the output's extension (`.svg`, `.pdf`, `.ai`, `.sketch`, `.af`, `.js` for the Affinity script), else SVG. See [Sketch and Figma](#sketch-and-figma), [Illustrator](#illustrator) and [Affinity](#affinity). |
| `--mode hybrid` (default) | Vector output. Objects whose appearance the format cannot express (bevels, emboss, sharpen, noise, plug-in filters, pattern fills...) are drawn from Fireworks' own cached render of that object, with the editable vector kept next to it as a hidden group. Applies to every format. |
| `--mode vector` | Never use cached renders; effects the format can't express are approximated (or left out) and reported. |
| `--mode raster` | Every object uses its cached render. Layered bitmaps, nearly pixel-identical to Fireworks. |
| `--frame N` | Which frame to convert (default 1). Animation symbols placed in earlier frames are drawn at their step for frame N. |
| `--animate` | SVG: keep every frame and play them as SVG animation with the document's frame delays and loop count. |
| `--paths-only` | SVG: write every vector shape as `<path>`. By default a path that is exactly a rectangle (square or evenly rounded corners), circle, ellipse, straight-sided polygon, polyline or line is written as that SVG element. |
| `--preview-layer` | SVG: add the flattened PNG as a hidden bottom layer, handy for checking alignment in Inkscape or Illustrator. |
| `--blend CODE=MODE` | Map an unknown Fireworks blend code to a CSS `mix-blend-mode`. |
| `--report FILE` | Write the conversion notes of every file to one text file. |
| `-q`, `--quiet` | Print only errors. |
| `--affinity-slices DOC.af` | Add the input's slices to an Affinity document as export slices (see [Affinity](#affinity)). |
| `--dump FILE` | Write the decoded Fireworks object tree as text, for studying new files. |
| `-h`, `--help` | Show the options. |

The exit status is 0 when every file converted, 1 when any failed (the others are still written), and 2
for a mistake in the options.

## Sketch and Figma

`--format sketch` (or an output name ending in `.sketch`) writes a Sketch document. Figma opens it too
(Figma: *File > Import*, or drag the file in), so this is also the way into Figma. Figma's own `.fig`
format is not published, and Figma converts Sketch files on import.

A Sketch file keeps more of the Fireworks document than SVG can:

| Fireworks | In the .sketch file |
|---|---|
| Pages | Pages, each with an artboard the size of the canvas (canvas colour = artboard background) |
| Frames (animation, button states) | One artboard per frame, side by side; animation symbols drawn at their step for each frame |
| Layers and sub-layers | Groups with the layer's name, visibility and lock |
| Paths | Native shapes (rectangles and ovals where the path is exactly one); even-odd fill rule kept |
| Solid, linear and radial fills | Native fills and gradients |
| Other gradients (rectangle, cone, bars, ripples, pinch...), pattern fills, fill textures | An image fill computed with Fireworks' own formulas, so the shape stays editable |
| Strokes | Borders, *inside, centred or outside* like Fireworks' stroke placement, with round or square caps and dashes |
| Drop shadow, inner shadow, glow, inner glow, Gaussian blur | Native shadows, inner shadows (glows use spread) and layer blur |
| Opacity and blend modes | Layer opacity and blend mode (normal, multiply, screen, overlay, darken, lighten, dodge, burn, soft/hard light, difference, exclusion, hue, saturation, colour, luminosity; linear burn and dodge as plus darker/lighter) |
| Vector mask groups | Sketch masks (the mask shape at the bottom of the group) |
| Text | Editable text with per-run font, size, colour, kerning, leading, alignment, underline; fixed-width boxes wrap |
| Bitmaps | Image layers |
| Symbols | Symbol masters on a *Symbols* page and instances; a button gets one master per state (*name/Up*, */Over*, */Down*, */Over While Down*), its link added to the instance's name |
| Slices | Slice layers named after the slice's file name, with an export format from the document's export settings, ready for *Export* |
| The flattened PNG | The document preview |

Anything Sketch has no equivalent for (natural-media and textured brushes, pressure-sensitive strokes,
bevels and emboss, other filters, the remaining blend modes, feathered edges, bitmap masks, text on a
path or vertical text) is written as Fireworks' own render of that object, with the editable version
kept next to it as a hidden layer, and listed in the notes. Fonts must be installed where the file is
opened.

## Illustrator

`--format ai` (or an output name ending in `.ai`; Gradle build) and the app's `.ai` icon write a native
Illustrator document the way Illustrator saves one with PDF compatibility on: a PDF whose pages show
the Fireworks pages, carrying Illustrator's own art stream (zstd-compressed, as Illustrator 2020 and
later store it) for Illustrator to open. Other programs that read .ai files (Affinity, Inkscape, Preview)
show the PDF pages.

    afterglow name.png name.ai

The native stream has one artboard per Fireworks page, frame and symbol, one layer per artboard, and
inside it real groups, clipping groups (Fireworks masks), editable paths with solid and gradient fills
(gradients are swatches), strokes (inside and outside strokes as clipped double-width strokes), opacity
and Illustrator's blend modes (all but colour burn, which Fireworks computes differently), embedded images, and pattern/texture fills as clipped images. Text is
written as outlines (shapes), laid out with the installed fonts; Illustrator's editable text needs its
text engine data, which isn't written yet. In hybrid mode, live effects, bitmap masks and blend modes
Illustrator lacks show Fireworks' own picture (or, for objects without one, that area of Fireworks'
flattened image), with the editable object kept hidden next to it.

Illustrator's current format isn't published (what the writer produces is described in
[docs/illustrator-ai-format.md](docs/illustrator-ai-format.md)). The writer follows Adobe's Illustrator File Format Specification (version
7) as extended by later versions, cross-checked against two MIT-licensed open source projects that
worked out the modern form: [ai-file](https://github.com/goncalveslucasv/ai-file) by Lucas Goncalves
and [IllustratorKit](https://github.com/focale-editor/illustratorkit) by Hugo Delaunay. **The files
have not been opened in Illustrator yet** (neither project has done that either); they were checked by
reading the native stream back with an independent reader and drawing it (mean difference from
Fireworks 2.8/255 on the 50 generated test files), and that reader was checked against .ai files saved
by Illustrator CS6, whose layer, group and clipping records the writer now matches.

## Affinity

**Direct `.af` (Gradle build).** `--format af` (or an output name ending in `.af`) writes an Affinity
document straight away, no script and no Affinity needed. The app's Affinity icon saves this `.af`. The `.af` format was worked out from documents
Affinity saved ([docs/affinity-af-format.md](docs/affinity-af-format.md)); the converter fills a small template document with your layers. It carries shapes, groups,
fills, gradients, pattern and texture fills, strokes, shadows/glows/blur, blend modes, opacity, images,
bitmap masks, text (art text and wrapping text boxes, fonts, sizes, spacing, alignment, colour, stroke),
pages as artboards and slices as real export slices. On the 50 generated test files it matches Fireworks
more closely than the script route (mean difference 2.3/255 against 3.4). Weak spots so far: master
pages and some wrapping text.

    afterglow name.png name.af

**Affinity script.** In the app, the **SCRIPT** icon beside the `.af` icon (Affinity column) saves an
**Affinity script**; on the command line it is `--format affinity` (or an output name ending in `.js`).
It is a fallback for the direct `.af`: Affinity builds the document through its own scripting API, so it
keeps working even if a future Affinity version stopped reading the `.af` files written here. Run it in Affinity (version 3,
the free Canva one) from *Window > Scripting*: it builds the document natively and saves it as
`name.af` on the Desktop. Turn on file system access for scripts in Affinity's scripting settings to let it
save; without it the document is still built and left open. Images are embedded in the script, so it is
the only file you need.

The Affinity document has everything the Sketch file has (pages as artboards stacked down the canvas,
frames side by side, layers, native shapes, fills, gradients, strokes, shadows, glows, blur, text, images,
symbols), plus what only Affinity can do:

| Fireworks | In Affinity |
|---|---|
| Bitmap masks | Native mask layers (Fireworks' inverted brightness), not pictures |
| Blend modes | Native, including linear burn/dodge, vivid/linear/pin light, hard mix, average, negation, glow, subtract and erase |
| Bevels | Inner and outer bevels as Affinity's own Bevel/Emboss effect (Linear profile for Fireworks' flat chisel, an Outline effect for the outer bevel's colour band), so they stay editable. Fireworks' other slope shapes use Affinity's rounded profile. Raised/inset embosses that hide the object, and button-state bevels, stay Fireworks' picture |
| Slices | Real export slices (Slices panel, Export persona), added in a second step: see below. The script also leaves hidden rectangles named *Slice: file name* in a *Slices (Fireworks)* layer |

**Slices.** The direct `.af` already has the slices. Affinity scripts can't create export slices, so for
an `.af` the script saved, the converter adds them by editing the file itself (its format was worked out
for this). From the command line (Gradle build; the app's old **Add Slices to .af…** button is hidden now
and comes back with `-Dfw.afSlicesButton=true`):

    afterglow --affinity-slices ~/Desktop/name.af name.png

Either way the result is `name-slices.af` next to the original, with each Fireworks slice as an Affinity
export slice of the same name and area.

Where no saved render exists for something neither format can draw (Satin, Folds and Waves gradients,
other filters, blend modes with no equivalent), the Sketch and Affinity exports use the pixels of
Fireworks' flattened image for that area on the page it belongs to; the editable version stays hidden
next to it.

## What is converted

See [FEATURES.md](docs/FEATURES.md) for a feature-by-feature audit against the Fireworks user guide. The same list is in [features.tsv](docs/features.tsv) (Area, Feature, Status, one column per format: SVG, PDF, Illustrator, Sketch / Figma, Affinity, then a plain-language "What it means" note for designers and the technical notes), which the app shows from its **Features…** toolbar button. Edit the format cells and "What it means" notes in features.tsv itself; the build fills in the other columns from docs/FEATURES.md (`./gradlew featuresTsv` does just that).


* Pages (one SVG per page), master page and shared layers (drawn on every page that uses them).
  Layers and sub-layers (as Inkscape layers; hidden layers stay hidden). The Web Layer's slices and
  hotspots become a hidden layer of labelled rectangles.
* Paths: open/closed, compound, Bézier handles, even-odd fill. Shapes that are exactly a rectangle
  (even corner radius), circle, ellipse, straight-sided polygon, polyline or line are written as those
  SVG elements (`--paths-only` turns this off). Auto Shapes are converted from their drawn geometry.
* Fills: solid; linear, radial, elliptical, rectangular, conical, bars, pinch and ripple gradients
  with separate colour and opacity ramps; pattern fills; fill textures (a white overlay that follows the texture, as Fireworks draws it);
  hard, anti-aliased and feathered edges.
* Strokes: colour, width, inside/centre/outside placement (on paths and on text), dashes and dotted
  spacing, square and shaped brush tips (roundness, angle, softness), pressure- and speed-sensitive
  brushes (Path Scrubber points) as tapered outlines with fading opacity, ink amount.
* Natural-media brushes (Air Brush, Watercolor, Charcoal, Crayon, Oil, Felt Tip, Calligraphy,
  Random, Unnatural, textured pencils) as vector look-alikes: soft edges, ink and flow, the brush
  texture as a mask, several tips side by side, scatter and random size as separate stamps, and the
  rims of Outline and Toxic Waste. Hybrid mode still prefers Fireworks' cached render when the file has one.
* Text: font, size, weight/italic (also from PostScript names like `Helvetica-Bold`), condensed faces,
  colour, tracking, per-paragraph alignment including justified, indent and paragraph spacing,
  transforms, multiple style runs, line breaks, word wrapping in fixed-width text boxes (the line
  count is matched to the box height Fireworks stored), vertical text, anti-alias None, and text on
  a path in all four orientation modes (rotate, upright, skew vertical, skew horizontal) with offset
  and alignment.
* Bitmaps (embedded as PNG), groups, vector and bitmap masks (including "Show fill and stroke"),
  symbols (`<defs>` + `<use>`), buttons (all four states: Over shows on hover and Down while pressed, the
  slice link becomes an `<a>` link; the hotspot is not drawn), 9-slice guides, opacity.
* Blend modes: the CSS ones directly; dissolve, linear burn/dodge, vivid/linear/pin light and hard
  mix are built from CSS modes; tint, inverse colour dodge/burn and erase (which CSS cannot express)
  show Fireworks' flattened image through the object in hybrid mode.
* Live effects as SVG filters: Drop Shadow, Inner Shadow, Glow, Inner Glow, Hue/Saturation,
  Brightness/Contrast, Levels, Curves, Invert, Gaussian Blur, Blur, Blur More, Color Fill,
  Convert to Alpha, Add Noise, Find Edges; Photoshop Live Effects drop shadow, outer glow, stroke,
  inner shadow and inner glow.
* Animation: `--animate` (or the app's **Animate frames** box) keeps every frame and plays them with
  SVG animation at the document's frame delays and loop count. Without it, one frame is converted.

## Not (yet) converted

* Inner/Outer Bevel and Raised/Inset Emboss are approximated
  with an SVG lighting band in vector mode (Photoshop bevel, satin and overlays use the cached render); hybrid mode uses Fireworks' cached render when the file
  has one (Fireworks MX and older files often do not).
* Sharpen, Unsharp Mask, Motion/Zoom/Radial blur, Auto Levels, Hue/Saturation "colorize" and
  third-party plug-ins (Eye Candy, Alien Skin...). In hybrid mode these objects use the cached render.
* Satin, Folds, Waves and Contour gradients: approximated.
* Natural-media brushes are look-alikes, not copies: Fireworks places each stamp at random (scatter,
  size, hue), so dots and splatters land elsewhere, and edge effects other than Outline/Toxic Waste
  (wet, 3D, glow) are drawn as plain tips. Soft inside strokes blur both edges where Fireworks keeps
  the inner edge sharp.
* Rollovers and swap-image behaviours.
* Fonts: SVG names the font; viewers without it substitute another. The app can embed fonts you add.
* Tested on 248 files from Fireworks MX, MX 2004, 8, CS3, CS4, CS5 and CS6: all convert.

## Source layout

All code is under `src/main/java/net/obive/afterglow`, one package per job:

| Package | What it holds |
|---|---|
| `net.obive.afterglow` | `Main` (command line), `Conversion` (runs one file through the converter for the app), `Json` (small JSON writer) |
| `net.obive.afterglow.fireworks` | Reading Fireworks PNGs: `FireworksPng` (chunks), `FwParser` / `FwNode` (the tagged object tree), `Bitmaps` (tiled images), `Dump` (`--dump`) |
| `net.obive.afterglow.svg` | SVG output and the Fireworks look shared by the other writers: `SvgConverter`, `Effects` (live filters), `Paint` (fills and strokes), `NaturalBrush`, `ColorAdjust`, `Svg` helpers |
| `net.obive.afterglow.sketch` | `SketchWriter`: the Sketch / Figma file, and the layer model the Affinity writer builds on |
| `net.obive.afterglow.affinityscript` | `AffinityWriter`: the Affinity script (with `resources/net/obive/afterglow/affinityscript/affinity-runtime.js`), and the document the `.af` and `.ai` writers read |
| `net.obive.afterglow.af` | The direct Affinity `.af` writer and the slices tool (Gradle build only) |
| `net.obive.afterglow.ai` | The native Illustrator `.ai` writer (Gradle build only) |
| `net.obive.afterglow.ui` | The desktop app, PDF export and the quality scores (Gradle build only) |
| `net.obive.afterglow.update` | The in-app updater: `Updater` (check, download, checksum, unpack), `Installation` (where the app lives), and the helper scripts `resources/net/obive/afterglow/update/swap.sh` and `swap.ps1` that swap the app once it has quit (Gradle build only) |

`build.sh` builds the command-line jar without `af`, `ai`, `ui` and `update`, which need the Gradle build.

## File formats

The formats this program reads and writes are documented separately, for people and for tools:

* [docs/fireworks-png-format.md](docs/fireworks-png-format.md): the Fireworks PNG (chunks, the tagged
  tree, objects, paint, brushes, text, masks, symbols, all blend codes and effect IDs, measured rules).
* [docs/illustrator-ai-format.md](docs/illustrator-ai-format.md): the native .ai the converter writes
  (PDF container, art stream operators, layers, groups, clipping, gradients, images).
* [docs/affinity-af-format.md](docs/affinity-af-format.md): the Affinity .af container and doc.dat
  object grammar (curves, fills, images, text, blend codes, slices).

## Test files

`test-files/fireworks/generated/` holds documents made in Fireworks CS6 by the scripts in `test-scripts/fireworks/`.
Run `make-test-files.jsf` there (Commands > Run Script) to build them all into one folder; the few options
scripting can't set are done by hand, as `test-scripts/fireworks/hand-steps.md` describes. Every object is named after
the one setting it tests, so the bytes can be matched to the setting:

* `blend-modes.png`, `blend-extra.png`, `blends.png`, `group-blend.png`, `blend-all.png`,
  `blend-burn-soft.png`: blend modes (codes and measured formulas in docs/fireworks-png-format.md).
* `bevels.png`: inner/outer bevel and raised/inset emboss at several widths, slope types and states.
* `text-*.png`, `textpath*.png`: text wrapping, alignment, spacing,
  vertical text, anti-aliasing, text on a path. Note: text boxes made by script (`text-baseline.png`)
  put the tallest glyph's top at the box top, while text typed in Fireworks sits at about 0.8 em
  below it; the converter follows typed text (`-Dfw.inkbase=true` switches to the script rule).
* `brush-types.png`, `strokes.png` (all 54 CS6 brush presets at several sizes),
  `strokes-pressure.png`, `brush-tips.png`, `path-scrubber.png`, `textured-brushes.png`,
  `stroke-placement.png`, `brush-params.png` (one Air Brush setting varied per row: softness, ink,
  flow, texture, edge texture, blackness, tip count and spacing, spacing, minimum size): strokes and brushes.
* `test-files/real-world/resave/`: 49 old (MX-era) real-world files re-saved in CS6 so each object carries its own
  cached render (`manifest.tsv` in the project files maps them to the originals). Hybrid mode on these
  averages 6.6/255 against 11.3 for the originals.
* `texture-fill.png`: fill textures at several amounts and colours, all 74 CS6 textures, feather,
  "Transparent" textures and texture on text.
* `gradient-types.png`, `gradient-handles.png`, `grad-*.png`, `live-filters.png`, `adjust-filters.png`, `fx-sweep.png`,
  `ps-effects.png`, `ps-inner.png`, `ps-bevel.png`: fills and effects.
* `master-page.png`, `shared-layer.png`, `button.png`, `button-states.png`, `states-animation.png`,
  `anim-symbol.png` (frames exported as `anim-symbol-frames/anim-symbol-frame1..5.png`), `mask-show-fill.png`, `masks.png`, `nine-slice.png`,
  `auto-shapes.png`: pages, symbols, animation, masks and Auto Shapes.

`test-files/real-world/` holds a few files from older Fireworks versions that each exercise
something the generated files don't (pattern fills, mask groups, multi-run text, effects without a
cached render, natural-media brushes).

`test-files/fireworks/demo/fireworks-demo.png` is a showcase document with one of nearly every feature the
converter handles, and text in fonts that are installed, missing (Sylfaen), or supplied as files
(`test-files/fonts/`). It was built by `test-scripts/fireworks/demo.jsf` and `demo-strokes.jsf` plus the hand steps in
`test-scripts/fireworks/demo-steps.md`; `fireworks-demo-flat.png` is the same page exported as a plain PNG.

`test-files/real-world/` (and its `resave/` folder) and `test-files/fireworks/embedded-assets/` (Fireworks' own
textures, patterns and Auto Shape sources) are not in the repository: the first are other people's files, the
second are Adobe's. The tools and the score test work without them.

### Score regression test

`gradle test` converts every sample in `test-files/fireworks/generated/`, draws the SVG (JSVG, as the app's preview; in the
default hybrid mode and in vector mode, which never uses Fireworks' cached renders) and the PDF (PDFBox), and scores each against Fireworks' own flattened image: the mean difference per channel,
0-255, lower is better. `name-frameN.png` files are scored as frame N of `name.png`. The scores are kept in
`test-files/scores/<os>.tsv` (File, SVG, PDF, Vector; one file per OS because installed fonts change the numbers).
The test fails if any score gets more than 0.02 worse than the saved one; otherwise improved and new scores
are written back. The first run on a machine creates its file. `gradle test -Pfw.scores.reset=true` rewrites
the record, for example after changing the installed fonts.

## Legal
Afterglow is an independent project. It is not made, endorsed or supported by Adobe, Figma, Sketch, Serif or
Canva, and it is not affiliated with any of them.

- Adobe, Fireworks, Illustrator and Photoshop are trademarks or registered trademarks of Adobe Inc.
- Figma is a trademark of Figma, Inc.
- Sketch is a trademark of Sketch B.V.
- Affinity, Affinity Designer and Affinity Photo are trademarks of Serif (Europe) Ltd., part of Canva.

Afterglow names these products only to say which file formats it reads and writes. All other trademarks belong
to their owners.
