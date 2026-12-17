# Making fireworks-demo.png

Done in Fireworks CS6 on Windows (Sylfaen, the "missing" font, ships with every Windows since XP).

1. Install `test-files/fonts/DejaVuSerif.ttf` before starting Fireworks (on Windows XP: copy it into Control Panel > Fonts).
2. Commands > Run Script > `test-scripts/demo.jsf`. Pick a folder. It builds the document, saves
   `fireworks-demo.png` and `demo-log.txt` there, and leaves the document open.
3. Check the log. Steps it could not do are marked FAILED; do the ones below by hand, then any others.
4. By hand (things Fireworks can't script):
   * **Pattern fill**: select "pattern fill (set by hand)", Properties > Fill > Pattern > any pattern (Fireworks' own
     patterns are fine to use in a test file).
   * **Fill texture**: select the "fill texture 50%" rectangle and pick a texture (e.g. Grain) at 50%.
   * **Brush strokes**: if "air brush stroke" or "charcoal stroke" is a plain line, set its stroke category by hand.
   * **Auto Shapes**: in the empty lower part of the Masks card (about x 40-290, y 565-655), draw an Arrow and a
     Star Auto Shape from the Shapes tools, in #36c5ff and #ffcf5a. Name them "auto shape arrow" and "auto shape star",
     and keep them on the "Masks" layer.
   * **Button states**: double-click "button instance", go to its Over state, Copy Up Graphic, and change the face to
     #36c5ff; Down state the same with #222222.
   * **Slice and hotspot**: if the log says they failed, draw a slice over the Button and a circular hotspot over
     the yellow bitmap circle.
   * **Animation**: on page 2 ("Animation"), set each state's delay to 50 in the States panel (only if the log says
     the states were made).
5. Text check: "Added: DejaVu Serif" must be drawn in DejaVu Serif, and "Missing: Sylfaen" in Sylfaen. If either fell back to
   another font, select it and pick the font in Properties.
6. File > Save (Fireworks PNG). Also File > Export, PNG32, as `fireworks-demo-flat.png` for comparing.

## Hiding the layer

Hide the "Hidden layer" with its eye in the Layers panel: setting `visible` from a script didn't hide it in Fireworks CS6.
