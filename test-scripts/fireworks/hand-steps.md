# Fireworks CS6 test files: steps by hand

`make-test-files.jsf` builds almost every file in `test-files/fireworks/generated/` by script. A few settings can
only be made in Fireworks' UI. Each script tries the scripted way first, and when that fails it lists the hand
step at the end of its run (and as `HAND STEP` in its log). The documents waiting for a hand step stay open.

Run the scripts with Commands > Run Script. Save every file into the same folder as the rest.

## After make-test-files.jsf

| File | Hand step |
|---|---|
| blend-all, blend-burn-soft | Scripts can't set Color Burn, Soft Light or Fuzzy Light. With the document active, run `blend-ui-modes.jsf`: it selects the bars of the first of those modes still Normal. Pick that mode in the Properties panel's blend menu and run it again; repeat until it says it saved. |
| button-states | Double-click `state-button` to open the button editor, run `button-states-editor.jsf` there (it fills the Over, Down and Over While Down states), close the editor, save. |
| anim-symbol | Only if the log says the symbol has fewer than 5 states: select `anim-square-symbol`, Modify > Animation > Settings: 5 frames, move 150 px at 0°, scale to 50%, opacity 100 to 30, rotate 90° clockwise. Save. Then run `anim-symbol-frames.jsf` and pick the folder: it writes `anim-symbol-frames/anim-symbol-frame1..5.png`. |
| master-page | Normally scripted. Only if the log says it failed: Pages panel, right-click Page 1 > Set as Master Page. Save. |
| shared-layer | Scripts can't share a layer: on Page 1, Layers panel, right-click Layer 1 > Share Layer to Pages, all pages. Save. |
| textpath-options | Select `textpath-rotate-reversed`, Text > Reverse Direction. Save. |
| texture-fill | Select `texC-pattern-wood-grain-60`, set Fill to Pattern > Berber (scripts can't choose a pattern), keeping texture Grain at 60%. Save. |
| adjust-filters | Its script asks for a photo-like PNG for the mask cell. Use a picture you are free to share. |

## Files made by hand first

**auto-shapes.** Auto Shapes can't be created by script.
1. File > New, 800 × 760, white.
2. Draw one shape with each of these Auto Shape tools, about 100 × 90 px each, 6 to a row: Arrow, Arrow Line,
   Connector Line, Doughnut, L-Shape, Measure Tool, Pie, Polygon, Rounded Rectangle, Spiral and Star (the 11
   shapes in the reference file).
3. Run `auto-shapes.jsf`: it styles the shapes and puts a copy of each 740 px lower.
4. On each copy, drag one yellow handle (stay in the lower half).
5. Run `auto-shapes.jsf` again: it names the shapes and saves `auto-shapes.png` in a folder you choose.

**grad-radial.** Scripts can't move a radial gradient's handles.
1. Run `grad-radial.jsf`. It leaves the document open, with black target squares on the layer "Drag targets".
2. Drag each square's gradient handle onto its target, delete the "Drag targets" layer, and save as
   `grad-radial.png`.

**fireworks-demo.png** (the README picture, in `test-files/fireworks/demo/`): see `demo-steps.md`.

## Other scripts here

* `helpers.jsf`: shared code; not run on its own.
* `resave.jsf`: re-saves old Fireworks PNGs in Fireworks CS6, so every object gets its own cached picture.
