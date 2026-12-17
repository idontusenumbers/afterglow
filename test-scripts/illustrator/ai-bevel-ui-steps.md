# ai-bevel: steps after running ai-bevel.jsx in Illustrator CS6

Goal: learn how CS6 saves **Effect > 3D > Extrude & Bevel** (its art style record and saved appearance), and
how it looks, so Fireworks bevels can be written as an editable live effect instead of a picture.

The script saves ai-bevel-script-only.ai (uncompressed CS6). Then, by hand, select each cell in the Layers
panel (layer "Cells") and apply **Effect > 3D > Extrude & Bevel...**. Click **More Options** in the dialog.
Unless the row says otherwise use: Position **Front**, Extrude Depth **0 pt**, Cap on, Surface **Plastic
Shading**, default light (one light), Light Intensity 100%, Ambient Light 50%, Highlight Intensity 60%,
Highlight Size 90%, Blend Steps 25, Shading Color Black. Leave Preview off if it is slow.

| Cell | Bevel | Height | Extent | Other changes |
|---|---|---|---|---|
| 00 | — | — | — | no effect (the reference) |
| 01 | Classic | 4 pt | Bevel Extent In | |
| 02 | Classic | 10 pt | Bevel Extent In | |
| 03 | Classic | 10 pt | Bevel Extent Out | |
| 04 | Rounded | 10 pt | Bevel Extent In | |
| 05 | Classic | 10 pt | Bevel Extent In | (ellipse) |
| 06 | Classic | 10 pt | Bevel Extent In | (rounded rectangle) |
| 07 | Classic | 10 pt | Bevel Extent In | drag the light on the sphere to the upper left edge |
| 08 | Classic | 10 pt | Bevel Extent In | Surface **Diffuse Shading** |
| 09 | Classic | 10 pt | Bevel Extent In | (grey square) |
| 10 | Classic | 10 pt | Bevel Extent In | Extrude Depth **10 pt** |

If a cell's dialog warns or refuses, note it in ai-bevel-log.txt and go on.

Then:

1. File > Save As > **ai-bevel.ai**, Illustrator CS6 version, **untick "Use Compression"** (keep "Create
   PDF Compatible File" ticked).
2. File > Export > PNG (72 ppi, artboard, transparent background) as **ai-bevel.png**.
3. Also File > Export > PNG at **288 ppi** as **ai-bevel@4x.png** (to see the bevel edges clearly).

Copy ai-bevel.ai, ai-bevel-script-only.ai, ai-bevel.png, ai-bevel@4x.png and
ai-bevel-log.txt to test-files/illustrator/ (the script writes them next to itself).
