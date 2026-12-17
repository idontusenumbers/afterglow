const { Document, NewDocumentOptions } = require('/document.js');
const { RGBA8 } = require('/colours.js');
const { CurveBuilder, PolyCurve } = require('/geometry.js');
const { PolyCurveNodeDefinition } = require('/nodes.js');
const { FillDescriptor, BlendMode } = require('/fills.js');
const { AddChildNodesCommandBuilder, DocumentCommand } = require('/commands.js');
const { Selection } = require('/selections.js');
const { UnitType } = require('/units.js');
const o = NewDocumentOptions.createDefault(); o.units = UnitType.Pixel; o.dpi = 72; o.width = 400; o.height = 300; o.createArtboard = true;
const doc = Document.create(o);
const ab = [...doc.artboards][0].node;
for (const [name, v] of BlendMode.entries) {
  const pc = PolyCurve.create(); pc.addCurve(new CurveBuilder().beginXY(v*10, 0).lineToXY(v*10+8, 0).lineToXY(v*10+8, 8).close().createCurve());
  const d = PolyCurveNodeDefinition.createDefault(); d.setCurves(pc); d.addBrushFillDescriptor(FillDescriptor.createSolid(RGBA8(255,0,0,255))); d.userDescription = name + '=' + v;
  const b = AddChildNodesCommandBuilder.create(); b.setInsertionTarget(ab); b.addNode(d); const c = b.createCommand(false); doc.executeCommand(c);
  doc.executeCommand(DocumentCommand.createSetBlendMode(Selection.create(doc, c.newNodes[0]), v, false));
}
const { Application } = require('/application.js');
doc.saveAs(Application.userDesktopPath + '/probe-c2.af');
const d2 = Document.load(Application.userDesktopPath + '/probe-c2.af'); d2.saveAs(Application.userDesktopPath + '/afterglow-affinity/probe-c2.af');
console.log('saved');
