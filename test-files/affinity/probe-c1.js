const { Document, NewDocumentOptions } = require('/document.js');
const { RGBA8, Gradient } = require('/colours.js');
const { CurveBuilder, PolyCurve, Transform } = require('/geometry.js');
const { PolyCurveNodeDefinition, ContainerNodeDefinition, ImageNodeDefinition } = require('/nodes.js');
const { FillDescriptor, GradientFill, GradientFillType, BlendMode } = require('/fills.js');
const { LineStyle, LineStyleDescriptor, StrokeAlignment, LineCap, LineJoin, LineType } = require('/linestyle.js');
const { AddChildNodesCommandBuilder, DocumentCommand } = require('/commands.js');
const { Selection } = require('/selections.js');
const LE = require('/layereffects.js');
const { PixelBuffer, RasterFormat } = require('/rasterobject.js');
const { UnitType } = require('/units.js');
const o = NewDocumentOptions.createDefault(); o.units = UnitType.Pixel; o.dpi = 72; o.width = 200; o.height = 150; o.createArtboard = true; o.isTransparentBackground = true;
const doc = Document.create(o);
function add(def, parent) { const b = AddChildNodesCommandBuilder.create(); if (parent) b.setInsertionTarget(parent); b.addNode(def); const c = b.createCommand(false); doc.executeCommand(c); return c.newNodes[0]; }
function rc(x, y, w, h) { const pc = PolyCurve.create(); pc.addCurve(new CurveBuilder().beginXY(x, y).lineToXY(x + w, y).lineToXY(x + w, y + h).lineToXY(x, y + h).close().createCurve()); return pc; }
const sel = n => Selection.create(doc, n);
const ab = [...doc.artboards][0].node;
doc.executeCommand(DocumentCommand.createSetDescription(sel(ab), 'AB'));
const g = add(ContainerNodeDefinition.create('Grp'), ab);
// a: solid red + 3px blue centre stroke
let d = PolyCurveNodeDefinition.createDefault(); d.setCurves(rc(10, 10, 40, 30));
d.addBrushFillDescriptor(FillDescriptor.createSolid(RGBA8(255, 0, 0, 255)));
d.addLineDescriptors(FillDescriptor.createSolid(RGBA8(0, 0, 255, 255)), LineStyleDescriptor.create(LineStyle.create({ weight: 3, cap: LineCap.Butt, join: LineJoin.Miter, miterLimit: 10, type: LineType.Solid, balancedDashes: false }), { strokeAlignment: StrokeAlignment.Centre }));
d.userDescription = 'A';
const a = add(d, g);
// b: linear gradient red->blue 0..1 from (60,10) to (100,10), opacity .5, multiply
d = PolyCurveNodeDefinition.createDefault(); d.setCurves(rc(60, 10, 40, 30));
d.addBrushFillDescriptor(FillDescriptor.create(GradientFill.create(Gradient.create([{ colour: RGBA8(255, 0, 0, 255), position: 0 }, { colour: RGBA8(0, 0, 255, 128), position: 1 }]), GradientFillType.Linear), true, Transform.createTranslate(60, 10).multiply(Transform.createScale(40, 40)), BlendMode.Normal, false));
d.userDescription = 'B';
const b = add(d, g);
doc.executeCommand(DocumentCommand.createSetOpacity(sel(b), 0.5));
doc.executeCommand(DocumentCommand.createSetBlendMode(sel(b), BlendMode.Multiply, false));
// c: radial gradient, 2px inside dashed round stroke
d = PolyCurveNodeDefinition.createDefault(); d.setCurves(rc(110, 10, 40, 30));
d.addBrushFillDescriptor(FillDescriptor.create(GradientFill.create(Gradient.create([{ colour: RGBA8(0, 255, 0, 255), position: 0 }, { colour: RGBA8(0, 0, 0, 255), position: 0.7 }]), GradientFillType.Radial), true, Transform.createTranslate(130, 25).multiply(Transform.createScale(20, 20)), BlendMode.Normal, false));
d.addLineDescriptors(FillDescriptor.createSolid(RGBA8(0, 0, 0, 255)), LineStyleDescriptor.create(LineStyle.create({ weight: 2, cap: LineCap.Round, join: LineJoin.Round, miterLimit: 10, type: LineType.Dash, dashPattern: [2, 1], balancedDashes: false }), { strokeAlignment: StrokeAlignment.Inside }));
d.userDescription = 'C';
const c = add(d, g);
// d: hidden rect with outer shadow
d = PolyCurveNodeDefinition.createDefault(); d.setCurves(rc(10, 60, 40, 30));
d.addBrushFillDescriptor(FillDescriptor.createSolid(RGBA8(10, 20, 30, 255)));
d.userDescription = 'D';
const dn = add(d, g);
const e = LE.OuterShadowLayerEffect.create(); e.colour = RGBA8(0, 0, 0, 255); e.opacity = 0.6; e.radius = 4; e.offset = 3; e.angle = 0.5; e.enabled = true;
doc.executeCommand(DocumentCommand.createSetOuterShadowLayerEffect(sel(dn), e, 0));
doc.executeCommand(DocumentCommand.createSetVisibility(sel(dn), false));
// e: 4x4 image
const pb = PixelBuffer.create(4, 4, RasterFormat.RGBA8); const u = new Uint8Array(pb.buffer); for (let i = 0; i < u.length; i++) u[i] = (i * 37) & 255;
const im = ImageNodeDefinition.create(RasterFormat.RGBA8); im.bitmap = pb.createCompatibleBitmap(true); im.transform = Transform.createTranslate(60, 60).multiply(Transform.createScale(10, 10)); im.userDescription = 'E';
add(im, g);
const { Application } = require('/application.js');
doc.saveAs(Application.userDesktopPath + '/probe-c1.af');
console.log('saved');
