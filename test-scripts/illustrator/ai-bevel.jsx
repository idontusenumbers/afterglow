// ai-bevel.jsx - Illustrator CS6: shapes for learning how CS6 saves Effect > 3D > Extrude & Bevel, so the
// Fireworks converter can write Fireworks bevels as an editable live effect instead of a picture.
// CS6 can't apply 3D effects by script: ai-bevel-ui-steps.md lists what to apply by hand on each named cell.
// Builds the document and logs to ai-bevel-log.txt next to this script.
#target illustrator
(function () {
    var here = File($.fileName).parent;
    var log = [];
    function L(s) { log.push(s); }
    var doc = app.documents.add(DocumentColorSpace.RGB, 600, 400);
    function rgb(r, g, b) { var c = new RGBColor(); c.red = r; c.green = g; c.blue = b; return c; }
    var BLUE = rgb(51, 153, 255), GREY = rgb(153, 153, 153);
    var layer = doc.layers[0]; layer.name = "Cells";
    // 4 columns x 3 rows of 140 x 130 pt
    function cellPos(i) { return [20 + (i % 4) * 140, 400 - 20 - Math.floor(i / 4) * 130]; }
    function name(i, text) { return "Cell " + (i < 10 ? "0" : "") + i + ": " + text; }
    function label(i, text) {
        var p = cellPos(i);
        var t = layer.textFrames.add(); t.contents = (i < 10 ? "0" : "") + i + " " + text;
        t.textRange.characterAttributes.size = 7; t.position = [p[0], p[1] - 112];
        t.name = "Label " + i;
    }
    function rect(i, text, fill, corner) {
        var p = cellPos(i);
        var r = corner ? layer.pathItems.roundedRectangle(p[1] - 5, p[0] + 5, 100, 100, corner, corner)
                       : layer.pathItems.rectangle(p[1] - 5, p[0] + 5, 100, 100);
        r.filled = true; r.fillColor = fill || BLUE; r.stroked = false;
        r.name = name(i, text); label(i, text);
        return r;
    }
    function oval(i, text) {
        var p = cellPos(i);
        var r = layer.pathItems.ellipse(p[1] - 5, p[0] + 5, 100, 100);
        r.filled = true; r.fillColor = BLUE; r.stroked = false;
        r.name = name(i, text); label(i, text);
        return r;
    }
    function attempt(n, f) { try { f(); L("OK   " + n); } catch (e) { L("FAIL " + n + ": " + e); } }
    var i = 0;
    attempt("cells", function () {
        rect(i++, "plain (no effect)");
        rect(i++, "classic 4 in");
        rect(i++, "classic 10 in");
        rect(i++, "classic 10 out");
        rect(i++, "rounded 10 in");
        oval(i++, "ellipse classic 10 in");
        rect(i++, "rounded rect classic 10 in", BLUE, 16);
        rect(i++, "light upper left");
        rect(i++, "diffuse shading");
        rect(i++, "grey classic 10 in", GREY);
        rect(i++, "classic 10 in, depth 10");
    });
    attempt("save script-only", function () {
        var o = new IllustratorSaveOptions();
        o.compatibility = Compatibility.ILLUSTRATOR16; o.compressed = false; o.pdfCompatible = true;
        doc.saveAs(new File(here + "/ai-bevel-script-only.ai"), o);
    });
    var f = new File(here + "/ai-bevel-log.txt");
    f.open("w"); f.write(log.join("\n")); f.close();
    alert(log.join("\n"));
})();
