const { Document, NewDocumentOptions } = require('/document.js');
const { PolyCurveNodeDefinition, ContainerNodeDefinition, MaskRasterNodeDefinition } = require('/nodes.js');
const { FillDescriptor, BitmapFill, BlendMode, RasterExtendType, RasterResamplerType } = require('/fills.js');
const { AddChildNodesCommandBuilder, DocumentCommand, NodeChildType } = require('/commands.js');
const { Selection } = require('/selections.js');
const { PixelBuffer, RasterFormat } = require('/rasterobject.js');
const { Transform } = require('/geometry.js');
const { PolyCurve, CurveBuilder } = require('/geometry.js');
const { UnitType } = require('/units.js');
const dom = require('affinity:dom');
const o = NewDocumentOptions.createDefault(); o.units = UnitType.Pixel; o.dpi = 72; o.width = 200; o.height = 100; o.createArtboard = true;
const doc = Document.create(o);
const ab = [...doc.artboards][0].node;
function rect(x, y, w, h) { const pc = PolyCurve.create(); pc.addCurve(new CurveBuilder().beginXY(x, y).lineToXY(x + w, y).lineToXY(x + w, y + h).lineToXY(x, y + h).close().createCurve()); return pc; }
// 4x2 RGBA bitmap
const pb = PixelBuffer.create(4, 2, RasterFormat.RGBA8);
const px = new Uint8Array(pb.buffer);
for (let i = 0; i < 8; i++) { px[i*4] = i * 30; px[i*4+1] = 255 - i * 30; px[i*4+2] = 77; px[i*4+3] = 255; }
const bm = pb.createCompatibleBitmap(true);
// B1: repeat bitmap fill, B2: zero-extend bitmap fill
const d1 = PolyCurveNodeDefinition.create(rect(10, 10, 80, 80));
d1.addBrushFillDescriptor(FillDescriptor.create(BitmapFill.create(bm, RasterExtendType.Repeat, RasterResamplerType.Bilinear, false), true, Transform.createTranslate(12, 11).multiply(Transform.createScale(2, 1)), BlendMode.Normal, false));
const d2 = PolyCurveNodeDefinition.create(rect(110, 10, 80, 80));
d2.addBrushFillDescriptor(FillDescriptor.create(BitmapFill.create(bm, RasterExtendType.Zero, RasterResamplerType.Bilinear, false), true, Transform.createTranslate(150, 50).multiply(Transform.createScale(40, 40)), BlendMode.Normal, false));
let b = AddChildNodesCommandBuilder.create(); b.setInsertionTarget(ab); b.addNode(d1); b.addNode(d2); let c = b.createCommand(false); doc.executeCommand(c);
const nodes = c.newNodes; // top first
doc.executeCommand(DocumentCommand.createSetDescription(Selection.create(doc, nodes[1]), 'B1'));
doc.executeCommand(DocumentCommand.createSetDescription(Selection.create(doc, nodes[0]), 'B2'));
// G: group with a mask raster (3x2 grey)
const g = ContainerNodeDefinition.create('G');
b = AddChildNodesCommandBuilder.create(); b.setInsertionTarget(ab); b.addNode(g); c = b.createCommand(false); doc.executeCommand(c);
const gn = c.newNodes[0];
b = AddChildNodesCommandBuilder.create(); b.setInsertionTarget(gn); b.addNode(PolyCurveNodeDefinition.create(rect(0, 0, 200, 100))); c = b.createCommand(false); doc.executeCommand(c);
const mp = PixelBuffer.create(3, 2, doc.maskFormat);
const ma = new Uint8Array(mp.buffer); const stride = ma.length / 2;
for (let y = 0; y < 2; y++) for (let x = 0; x < 3; x++) ma[y * stride + x] = 40 + 60 * x + 100 * y;
const md = MaskRasterNodeDefinition.create(mp.createCompatibleBitmap(true));
md.extendEmpty = true; md.transform = Transform.createTranslate(5, 6); md.userDescription = 'M';
b = AddChildNodesCommandBuilder.create(); b.setInsertionTarget(gn); b.addNode(md); doc.executeCommand(b.createCommand(false, dom.NodeChildType.Enclosure));
const { Application } = require('/application.js');
doc.saveAs(Application.userDesktopPath + '/afterglow-affinity/probe-b1.af');
console.log('saved ' + doc.sessionUuid + ' maskFormat ' + JSON.stringify(doc.maskFormat) + ' stride ' + stride);
