const { Document, NewDocumentOptions } = require('/document.js');
const { RGBA8, Gradient } = require('/colours.js');
const { CurveBuilder, PolyCurve, Transform } = require('/geometry.js');
const { PolyCurveNodeDefinition, ContainerNodeDefinition, ImageNodeDefinition, FrameTextNodeDefinition, ArtTextNodeDefinition, MaskRasterNodeDefinition } = require('/nodes.js');
const { PixelBuffer, RasterFormat } = require('/rasterobject.js');
const { StoryBuilder } = require('/storybuilder.js');
const { StoryDelta, GlyphAttDoubleType } = require('/storydelta.js');
const { FillDescriptor, GradientFill, GradientFillType, BlendMode, BitmapFill, RasterExtendType, RasterResamplerType } = require('/fills.js');
const dom = require('affinity:dom');
const { LineStyle, LineStyleDescriptor, StrokeAlignment, LineCap, LineJoin, LineType } = require('/linestyle.js');
const { AddChildNodesCommandBuilder, DocumentCommand } = require('/commands.js');
const { Selection } = require('/selections.js');
const LE = require('/layereffects.js');
const { UnitType } = require('/units.js');
const o = NewDocumentOptions.createDefault(); o.units = UnitType.Pixel; o.dpi = 72; o.width = 100; o.height = 100; o.createArtboard = true; o.isTransparentBackground = true;
const doc = Document.create(o);
function add(def, parent) { const b = AddChildNodesCommandBuilder.create(); if (parent) b.setInsertionTarget(parent); b.addNode(def); const c = b.createCommand(false); doc.executeCommand(c); return c.newNodes[0]; }
function rc(x, y, w, h) { const pc = PolyCurve.create(); pc.addCurve(new CurveBuilder().beginXY(x, y).lineToXY(x + w, y).lineToXY(x + w, y + h).lineToXY(x, y + h).close().createCurve()); return pc; }
const sel = n => Selection.create(doc, n);
const ab = [...doc.artboards][0].node;
doc.executeCommand(DocumentCommand.createSetDescription(sel(ab), 'AB'));
const g = add(ContainerNodeDefinition.create('G'), ab);
let d = PolyCurveNodeDefinition.createDefault(); d.setCurves(rc(10, 10, 30, 30));
d.addBrushFillDescriptor(FillDescriptor.createSolid(RGBA8(255, 0, 0, 255)));
d.addBrushFillDescriptor(FillDescriptor.create(GradientFill.create(Gradient.create([{ colour: RGBA8(255, 0, 0, 255), position: 0 }, { colour: RGBA8(0, 0, 255, 128), position: 1 }]), GradientFillType.Linear), true, Transform.createTranslate(10, 10).multiply(Transform.createScale(30, 30)), BlendMode.Normal, false));
d.addLineDescriptors(FillDescriptor.createSolid(RGBA8(0, 0, 255, 255)), LineStyleDescriptor.create(LineStyle.create({ weight: 3, cap: LineCap.Butt, join: LineJoin.Miter, miterLimit: 10, type: LineType.Solid, balancedDashes: false }), { strokeAlignment: StrokeAlignment.Centre }));
d.userDescription = 'P';
const p = add(d, g);
doc.executeCommand(DocumentCommand.createSetBlendMode(sel(p), BlendMode.Multiply, false));
doc.executeCommand(DocumentCommand.createSetOpacity(sel(p), 0.5));
let e = LE.OuterShadowLayerEffect.create(); e.colour = RGBA8(0, 0, 0, 255); e.opacity = 0.6; e.radius = 4; e.offset = 3; e.angle = 0.5; e.enabled = true;
doc.executeCommand(DocumentCommand.createSetOuterShadowLayerEffect(sel(p), e, 0));
e = LE.InnerShadowLayerEffect.create(); e.colour = RGBA8(0, 0, 0, 255); e.opacity = 0.6; e.radius = 4; e.offset = 3; e.angle = 0.5; e.enabled = true;
doc.executeCommand(DocumentCommand.createSetInnerShadowLayerEffect(sel(p), e, 0));
e = LE.GaussianBlurLayerEffect.create(); e.radius = 2; e.enabled = true;
doc.executeCommand(DocumentCommand.createSetGaussianBlurLayerEffect(sel(p), e));
doc.executeCommand(DocumentCommand.createSetVisibility(sel(p), false));
const pb = PixelBuffer.create(4, 4, RasterFormat.RGBA8); const u = new Uint8Array(pb.buffer); for (let i = 0; i < u.length; i++) u[i] = (i * 37) & 255;
const im = ImageNodeDefinition.create(RasterFormat.RGBA8); im.bitmap = pb.createCompatibleBitmap(true); im.transform = Transform.createTranslate(50, 50).multiply(Transform.createScale(10, 10)); im.userDescription = 'I';
add(im, g);
let sb = StoryBuilder.create(); sb.setToArtisticTextDefaultStyle(doc.dpi, doc.rasterFormat);
sb.applyGlyphDelta(StoryDelta.createPostscriptName('Helvetica')); sb.applyGlyphDelta(StoryDelta.createGlyphDouble(GlyphAttDoubleType.Height, 12));
sb.applyGlyphDelta(StoryDelta.createBrushFill(FillDescriptor.createSolid(RGBA8(0, 0, 0, 255)))); sb.addText('Ab');
const at = add(ArtTextNodeDefinition.createFromStoryBuilder({ x: 10, y: 80 }, sb), g);
doc.executeCommand(DocumentCommand.createSetDescription(sel(at), 'T'));
sb = StoryBuilder.create(); sb.setToFrameTextDefaultStyle(doc.dpi, doc.rasterFormat);
sb.applyGlyphDelta(StoryDelta.createPostscriptName('Helvetica')); sb.applyGlyphDelta(StoryDelta.createGlyphDouble(GlyphAttDoubleType.Height, 12));
sb.applyGlyphDelta(StoryDelta.createBrushFill(FillDescriptor.createSolid(RGBA8(0, 0, 0, 255)))); sb.addText('Cd');
const ft = add(FrameTextNodeDefinition.createFromStoryBuilder({ x: 50, y: 70, width: 40, height: 20 }, sb), g);
doc.executeCommand(DocumentCommand.createSetDescription(sel(ft), 'F'));

// B: curve with a bitmap fill (repeat), after the text so P stays the first curve.
{ const bp = PixelBuffer.create(4, 2, RasterFormat.RGBA8); const bu = new Uint8Array(bp.buffer); for (let i = 0; i < bu.length; i++) bu[i] = (i * 53) & 255;
  const bd = PolyCurveNodeDefinition.create(rc(60, 10, 30, 30));
  bd.addBrushFillDescriptor(FillDescriptor.create(BitmapFill.create(bp.createCompatibleBitmap(true), RasterExtendType.Repeat, RasterResamplerType.Bilinear, false), true, Transform.createTranslate(62, 11).multiply(Transform.createScale(2, 1)), BlendMode.Normal, false));
  bd.userDescription = 'B'; add(bd, g); }
// MG: a group (after G) holding a rectangle and a mask raster.
{ const mg = add(ContainerNodeDefinition.create('MG'), ab);
  const rd = PolyCurveNodeDefinition.create(rc(0, 0, 100, 100)); rd.addBrushFillDescriptor(FillDescriptor.createSolid(RGBA8(0, 128, 0, 255))); add(rd, mg);
  const mp = PixelBuffer.create(3, 2, doc.maskFormat); const ma = new Uint8Array(mp.buffer); const st = ma.length / 2;
  for (let y = 0; y < 2; y++) for (let x = 0; x < 3; x++) ma[y * st + x] = 40 + 60 * x + 100 * y;
  const md = MaskRasterNodeDefinition.create(mp.createCompatibleBitmap(true)); md.extendEmpty = true; md.transform = Transform.createTranslate(5, 6); md.userDescription = 'M';
  const b = AddChildNodesCommandBuilder.create(); b.setInsertionTarget(mg); b.addNode(md); doc.executeCommand(b.createCommand(false, dom.NodeChildType.Enclosure)); }
const { Application } = require('/application.js');
doc.saveAs(Application.userDesktopPath + '/tpl3.af');
Document.load(Application.userDesktopPath + '/tpl3.af').saveAs(Application.userDesktopPath + '/afterglow-affinity/tpl3.af');
console.log('saved');
