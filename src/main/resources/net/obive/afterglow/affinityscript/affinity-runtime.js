// ---------------------------------------------------------------------------------------------
// Afterglow Affinity runtime: builds an Affinity document from the FW model above.
// The model is the converter's design-tool model (pages, artboards, layers with frames relative
// to their parent, styles with fills, borders, shadows, blur) plus Affinity extras under "_aff".
// ---------------------------------------------------------------------------------------------
(function () {
    const { Document, NewDocumentOptions } = require('/document.js');
    const { RGBA8, Gradient } = require('/colours.js');
    const { CurveBuilder, PolyCurve, Transform } = require('/geometry.js');
    const { PolyCurveNodeDefinition, ContainerNodeDefinition, ImageNodeDefinition,
            FrameTextNodeDefinition, ArtTextNodeDefinition, MaskRasterNodeDefinition } = require('/nodes.js');
    const { NodeChildType } = require('affinity:dom');
    const ADJ = require('/nodes.js');
    const { ColourSpaceType } = require('/document.js');
    const { FillDescriptor, GradientFill, GradientFillType, BitmapFill, BlendMode,
            RasterExtendType, RasterResamplerType } = require('/fills.js');
    const { LineStyle, LineStyleDescriptor, StrokeAlignment, LineCap, LineJoin, LineType } = require('/linestyle.js');
    const { AddChildNodesCommandBuilder, CompoundCommandBuilder, DocumentCommand } = require('/commands.js');
    const { Selection } = require('/selections.js');
    const LE = require('/layereffects.js');
    const { PixelBuffer, RasterFormat } = require('/rasterobject.js');
    const { StoryBuilder } = require('/storybuilder.js');
    const { StoryDelta, GlyphAttDoubleType, ParagraphAlignXType, ParagraphLeadingType,
            ParagraphAttDoubleType } = require('/storydelta.js');
    const { UnitType } = require('/units.js');

    const log = [];
    function note(s) { log.push(s); }

    // ---------------------------------------------------------------- base64 + inflate
    const B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
    const B64I = new Int16Array(128).fill(-1);
    for (let i = 0; i < 64; i++) B64I[B64.charCodeAt(i)] = i;
    function unbase64(s) {
        let n = s.length;
        while (n > 0 && s[n - 1] === '=') n--;
        const out = new Uint8Array((n * 3) >> 2);
        let o = 0, acc = 0, bits = 0;
        for (let i = 0; i < n; i++) {
            const v = B64I[s.charCodeAt(i)];
            if (v < 0) continue;
            acc = (acc << 6) | v; bits += 6;
            if (bits >= 8) { bits -= 8; out[o++] = (acc >> bits) & 255; }
        }
        return o === out.length ? out : out.subarray(0, o);
    }

    // zlib inflate (RFC 1950/1951) into a buffer of known size.
    function inflate(src, size) {
        const out = new Uint8Array(size);
        let pos = 2, bit = 0, op = 0; // skip the 2-byte zlib header
        function bits(n) {
            let v = 0;
            for (let i = 0; i < n; i++) {
                v |= ((src[pos] >> bit) & 1) << i;
                if (++bit === 8) { bit = 0; pos++; }
            }
            return v;
        }
        function table(lengths) {
            const counts = new Uint16Array(16), offs = new Uint16Array(16), syms = new Uint16Array(lengths.length);
            for (const l of lengths) counts[l]++;
            counts[0] = 0;
            for (let i = 1; i < 16; i++) offs[i] = offs[i - 1] + counts[i - 1];
            for (let i = 0; i < lengths.length; i++) if (lengths[i]) syms[offs[lengths[i]]++] = i;
            return { counts, syms };
        }
        function decode(t) {
            let code = 0, first = 0, index = 0;
            for (let len = 1; len < 16; len++) {
                code |= bits(1);
                const c = t.counts[len];
                if (code - c < first) return t.syms[index + (code - first)];
                index += c; first += c; first <<= 1; code <<= 1;
            }
            throw new Error('bad code');
        }
        const LB = [3,4,5,6,7,8,9,10,11,13,15,17,19,23,27,31,35,43,51,59,67,83,99,115,131,163,195,227,258];
        const LE_ = [0,0,0,0,0,0,0,0,1,1,1,1,2,2,2,2,3,3,3,3,4,4,4,4,5,5,5,5,0];
        const DB = [1,2,3,4,5,7,9,13,17,25,33,49,65,97,129,193,257,385,513,769,1025,1537,2049,3073,4097,6145,8193,12289,16385,24577];
        const DE = [0,0,0,0,1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12,13,13];
        let fixedL = null, fixedD = null;
        let final = 0;
        while (!final) {
            final = bits(1);
            const type = bits(2);
            if (type === 0) {
                if (bit) { bit = 0; pos++; }
                const len = src[pos] | (src[pos + 1] << 8); pos += 4;
                out.set(src.subarray(pos, pos + len), op); pos += len; op += len;
                continue;
            }
            let lt, dt;
            if (type === 1) {
                if (!fixedL) {
                    const l = new Uint8Array(288);
                    l.fill(8, 0, 144); l.fill(9, 144, 256); l.fill(7, 256, 280); l.fill(8, 280, 288);
                    fixedL = table(l); fixedD = table(new Uint8Array(30).fill(5));
                }
                lt = fixedL; dt = fixedD;
            } else {
                const hlit = bits(5) + 257, hdist = bits(5) + 1, hclen = bits(4) + 4;
                const ORD = [16,17,18,0,8,7,9,6,10,5,11,4,12,3,13,2,14,1,15];
                const cl = new Uint8Array(19);
                for (let i = 0; i < hclen; i++) cl[ORD[i]] = bits(3);
                const ct = table(cl);
                const lens = new Uint8Array(hlit + hdist);
                for (let i = 0; i < hlit + hdist;) {
                    const s = decode(ct);
                    if (s < 16) lens[i++] = s;
                    else if (s === 16) { const p = lens[i - 1]; for (let r = 3 + bits(2); r > 0; r--) lens[i++] = p; }
                    else if (s === 17) i += 3 + bits(3);
                    else i += 11 + bits(7);
                }
                lt = table(lens.subarray(0, hlit)); dt = table(lens.subarray(hlit));
            }
            for (;;) {
                const s = decode(lt);
                if (s < 256) out[op++] = s;
                else if (s === 256) break;
                else {
                    const li = s - 257, len = LB[li] + bits(LE_[li]);
                    const di = decode(dt), dist = DB[di] + bits(DE[di]);
                    for (let k = 0; k < len; k++, op++) out[op] = out[op - dist];
                }
            }
        }
        return out;
    }

    const bitmapCache = {};
    let decodeMs = 0;
    function bitmap(ref) {
        if (bitmapCache[ref]) return bitmapCache[ref];
        const im = FW.images[ref];
        if (!im) return null;
        const t0 = Date.now();
        const rgba = inflate(unbase64(im.z), im.w * im.h * 4);
        decodeMs += Date.now() - t0;
        const pb = PixelBuffer.create(im.w, im.h, RasterFormat.RGBA8);
        new Uint8Array(pb.buffer).set(rgba);
        const bm = pb.createCompatibleBitmap(true);
        bitmapCache[ref] = { bm, w: im.w, h: im.h };
        return bitmapCache[ref];
    }

    // ---------------------------------------------------------------- document
    let doc = null;
    function add(def, parent) {
        const b = AddChildNodesCommandBuilder.create();
        if (parent) b.setInsertionTarget(parent);
        b.addNode(def);
        const cmd = b.createCommand(false);
        doc.executeCommand(cmd);
        return cmd.newNodes[0];
    }
    function sel(n) { return Selection.create(doc, n); }
    function run(cmd) { doc.executeCommand(cmd); }

    function colour(c, mul) {
        if (!c) return RGBA8(0, 0, 0, 255);
        const a = (c.alpha == null ? 1 : c.alpha) * (mul == null ? 1 : mul);
        return RGBA8(Math.round(c.red * 255), Math.round(c.green * 255), Math.round(c.blue * 255), Math.round(Math.max(0, Math.min(1, a)) * 255));
    }
    function pt(s) {
        const m = /\{\s*([-\d.eE+]+)\s*,\s*([-\d.eE+]+)\s*\}/.exec(s || '');
        return m ? [parseFloat(m[1]), parseFloat(m[2])] : [0, 0];
    }

    const SKETCH_BLEND = ['Normal', 'Darken', 'Multiply', 'ColourBurn', 'Lighten', 'Screen', 'ColourDodge', 'Overlay', 'SoftLight',
        'HardLight', 'Difference', 'Exclusion', 'Hue', 'Saturation', 'Colour', 'Luminosity', 'LinearBurn', 'Add'];
    function blendMode(name) { return BlendMode[name] || BlendMode.Normal; }

    // A layer's absolute frame: [x, y, w, h]
    function absFrame(l, ox, oy) {
        const f = l.frame || { x: 0, y: 0, width: 0, height: 0 };
        return [ox + f.x, oy + f.y, f.width, f.height];
    }

    // ---------------------------------------------------------------- paths
    function curveOf(l, fr) {
        const ps = l.points || [];
        if (ps.length === 0) return null;
        const P = ps.map(p => {
            const a = pt(p.point), i = pt(p.curveTo), o = pt(p.curveFrom);
            return { a: [fr[0] + a[0] * fr[2], fr[1] + a[1] * fr[3]], i: [fr[0] + i[0] * fr[2], fr[1] + i[1] * fr[3]],
                     o: [fr[0] + o[0] * fr[2], fr[1] + o[1] * fr[3]], hi: p.hasCurveTo, ho: p.hasCurveFrom };
        });
        const b = new CurveBuilder().beginXY(P[0].a[0], P[0].a[1]);
        const seg = (p, q) => {
            if (!p.ho && !q.hi) b.lineToXY(q.a[0], q.a[1]);
            else b.addBezierXY(p.o[0], p.o[1], q.i[0], q.i[1], q.a[0], q.a[1]);
        };
        for (let k = 1; k < P.length; k++) seg(P[k - 1], P[k]);
        if (l.isClosed) {
            if (P.length > 1 && (P[P.length - 1].ho || P[0].hi)) seg(P[P.length - 1], P[0]);
            b.close();
        }
        return b.createCurve();
    }

    function polyCurveOf(l, fr) {
        const pc = PolyCurve.create();
        if (l._class === 'shapeGroup') {
            for (const k of l.layers || []) {
                const c = curveOf(k, absFrame(k, fr[0], fr[1]));
                if (c) pc.addCurve(c);
            }
        } else {
            const c = curveOf(l, fr);
            if (c) pc.addCurve(c);
        }
        return pc;
    }

    // ---------------------------------------------------------------- fills
    function gradientDescriptor(g, fr, alphaMul) {
        const stops = (g.stops || []).map(s => ({ colour: colour(s.color, alphaMul), position: s.position }));
        if (stops.length === 0) return null;
        // Fireworks pads with the end colours; Affinity drew a gap after a last stop below 1, so make the ends explicit.
        stops.sort((p, q) => p.position - q.position);
        if (stops[0].position > 0) stops.unshift({ colour: stops[0].colour, position: 0 });
        if (stops[stops.length - 1].position < 1) stops.push({ colour: stops[stops.length - 1].colour, position: 1 });
        const grad = Gradient.create(stops);
        const a = pt(g.from), b = pt(g.to);
        let ax = fr[0] + a[0] * fr[2], ay = fr[1] + a[1] * fr[3], bx = fr[0] + b[0] * fr[2], by = fr[1] + b[1] * fr[3];
        const ga = g._aff;
        if (ga) { ax = fr[0] + ga.from[0]; ay = fr[1] + ga.from[1]; bx = fr[0] + ga.to[0]; by = fr[1] + ga.to[1]; }
        const len = Math.max(1e-6, Math.hypot(bx - ax, by - ay)), ang = Math.atan2(by - ay, bx - ax);
        let type, xf;
        if (g.gradientType === 1) {
            let minor;
            if (ga) minor = len * (ga.ratio || 1);
            else {
                // Sketch's ellipse length is measured in the frame's unit square.
                const ux = -(by - ay) / len, uy = (bx - ax) / len;
                const rn = Math.hypot((bx - ax) / fr[2], (by - ay) / fr[3]);
                const k = Math.hypot(ux / fr[2], uy / fr[3]);
                minor = k > 0 ? (g.elipseLength || 1) * rn / k : len;
            }
            type = Math.abs(minor - len) < 1e-3 ? GradientFillType.Radial : GradientFillType.Elliptical;
            xf = Transform.createTranslate(ax, ay).multiply(Transform.createRotate(ang)).multiply(Transform.createScale(len, type === GradientFillType.Radial ? len : minor));
        } else if (g.gradientType === 2) {
            type = GradientFillType.Conical;
            const cx = fr[0] + fr[2] / 2, cy = fr[1] + fr[3] / 2;
            xf = Transform.createTranslate(cx, cy).multiply(Transform.createScale(Math.max(fr[2], fr[3]) / 2));
        } else {
            type = GradientFillType.Linear;
            xf = Transform.createTranslate(ax, ay).multiply(Transform.createRotate(ang)).multiply(Transform.createScale(len, len));
        }
        return FillDescriptor.create(GradientFill.create(grad, type), true, xf, BlendMode.Normal, false);
    }

    function fillDescriptor(f, fr) {
        const op = f.contextSettings && f.contextSettings.opacity != null ? f.contextSettings.opacity : 1;
        if (f.fillType === 1 && f.gradient) return gradientDescriptor(f.gradient, fr, op);
        if (f.fillType === 4 && f.image) {
            const im = bitmap(f.image._ref);
            if (!im) return null;
            const fill = BitmapFill.create(im.bm, f.patternFillType === 0 ? RasterExtendType.Repeat : RasterExtendType.Zero,
                RasterResamplerType.Bilinear, false);
            const s = f.patternFillType === 0 ? (f.patternTileScale || 1) : 1;
            // A bitmap fill spans -1..1 in fill space.
            const w = f.patternFillType === 0 ? im.w * s : fr[2], h = f.patternFillType === 0 ? im.h * s : fr[3];
            const xf = Transform.createTranslate(fr[0] + w / 2, fr[1] + h / 2).multiply(Transform.createScale(w / 2, h / 2));
            return FillDescriptor.create(fill, true, xf, BlendMode.Normal, false);
        }
        return FillDescriptor.createSolid(colour(f.color, op));
    }

    function applyStyleToDef(def, st, fr, isText) {
        if (!st) return;
        for (const f of st.fills || []) {
            if (f.isEnabled === false) continue;
            const d = fillDescriptor(f, fr);
            if (d) def.addBrushFillDescriptor(d);
        }
        const bo = st.borderOptions || {};
        for (const b of st.borders || []) {
            if (b.isEnabled === false || !(b.thickness > 0)) continue;
            const ls = LineStyle.create({
                weight: b.thickness,
                cap: bo.lineCapStyle === 1 ? LineCap.Round : bo.lineCapStyle === 2 ? LineCap.Square : LineCap.Butt,
                join: bo.lineJoinStyle === 1 ? LineJoin.Round : bo.lineJoinStyle === 2 ? LineJoin.Bevel : LineJoin.Miter,
                miterLimit: 10,
                dashPattern: bo.dashPattern && bo.dashPattern.length ? bo.dashPattern.map(d => d / b.thickness) : undefined,
                type: bo.dashPattern && bo.dashPattern.length ? LineType.Dash : LineType.Solid,
                balancedDashes: false
            });
            const align = b.position === 1 ? StrokeAlignment.Inside : b.position === 2 ? StrokeAlignment.Outside : StrokeAlignment.Centre;
            const op = b.contextSettings && b.contextSettings.opacity != null ? b.contextSettings.opacity : 1;
            const fd = b.fillType === 1 && b.gradient ? gradientDescriptor(b.gradient, fr, op) : FillDescriptor.createSolid(colour(b.color, op));
            def.addLineDescriptors(fd, LineStyleDescriptor.create(ls, { strokeAlignment: align }));
        }
    }

    // ---------------------------------------------------------------- effects, opacity, blend
    // Commands that change nodes after they exist are collected and run as one compound command:
    // one command per object would make big documents slow.
    const post = [];
    function later(cmd) { post.push(cmd); }
    function flush() {
        for (let i = 0; i < post.length; i += 500) {
            const b = CompoundCommandBuilder.create();
            for (const c of post.slice(i, i + 500)) b.addCommand(c);
            doc.executeCommand(b.createCommand());
        }
        post.length = 0;
    }

    // Inside a symbol instance drawn larger than its master, the master's layers are built at master size and
    // the instance is scaled afterwards; layer effects don't follow that transform, so they are sized up here.
    let fxScale = 1;

    // Fireworks blur B (Gaussian sigma B/2) after growing the shape by the spread, as Affinity radius + intensity.
    // Same fit as AffinityDirect.affinityShadow: radius R draws sigma 0.69 R^0.75; intensity divides alpha by (1 - intensity).
    function erfc(x) {
        const z = Math.abs(x), t = 1 / (1 + 0.5 * z);
        const r = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 + t * (-0.18628806
            + t * (0.27886807 + t * (-1.13520398 + t * (1.48851973 + t * (-0.82215223 + t * 0.17087277)))))))));
        return x >= 0 ? r : 2 - r;
    }
    function radiusFor(sigma) { return Math.pow(sigma / 0.69, 4 / 3); }
    function affinityShadow(blur, spread) {
        const sigma = Math.max(0.3, blur / 2);
        if (spread <= 0.01) return [radiusFor(sigma), 1];
        let best = Infinity, bs = sigma, bc = 1;
        const end = spread + 3 * sigma + 2;
        for (let s = 0.3; s <= sigma * 2 + spread; s += 0.1)
            for (let c = 0.05; c <= 1.0001; c += 0.01) {
                let e = 0;
                for (let d = 0; d <= end; d += 0.5) {
                    const want = 0.5 * erfc((d - spread) / (sigma * Math.SQRT2));
                    const got = Math.min(1, 0.5 * erfc(d / (s * Math.SQRT2)) / c);
                    e += (want - got) * (want - got);
                }
                if (e < best) { best = e; bs = s; bc = c; }
            }
        return [radiusFor(bs), bc];
    }

    function shadowEffect(cls, sh) {
        const e = cls.create();
        e.colour = colour(Object.assign({}, sh.color, { alpha: 1 }), 1);
        e.opacity = sh.color && sh.color.alpha != null ? sh.color.alpha : 1;
        const rc = affinityShadow((sh.blurRadius || 0) * fxScale, (sh.spread || 0) * fxScale);
        e.radius = rc[0];
        e.intensity = Math.max(0, Math.min(1, 1 - rc[1]));
        e.offset = Math.hypot(sh.offsetX || 0, sh.offsetY || 0) * fxScale;
        e.angle = Math.atan2(sh.offsetY || 0, sh.offsetX || 0);
        e.enabled = true;
        return e;
    }

    // Fireworks bevel (SketchWriter "_affBevels"): Affinity Bevel/Emboss, same calibration as AffinityDirect.bevel.
    function bevelEffect(b) {
        const e = LE.BevelEmbossLayerEffect.create();
        const flat = !b.slope;
        if (flat) e.setStandardBevelProfile(0); // Linear: Fireworks' hard chisel
        e.depth = flat ? 1 : 3;
        e.radius = Math.max(0.5, (b.radius || 0) * fxScale);
        e.soften = Math.max(0, (b.soften || 0) * fxScale);
        e.bevelEmbossType = b.type === 'outer' ? LE.BevelEmbossType.Outer : b.type === 'emboss' ? LE.BevelEmbossType.Emboss : LE.BevelEmbossType.Inner;
        e.azimuth = (b.lightAngle == null ? 135 : b.lightAngle) * Math.PI / 180;
        e.elevation = Math.PI / 4;
        e.invert = !!b.invert;
        e.highlightColour = RGBA8(255, 255, 255, 255);
        e.shadowColour = RGBA8(0, 0, 0, 255);
        e.opacity = Math.min(1, b.contrast);
        e.blendMode = LE.BlendMode.Screen;
        e.shadowOpacity = Math.min(1, b.contrast * 0.8);
        e.shadowBlendMode = LE.BlendMode.Multiply;
        e.enabled = true;
        return e;
    }

    // Outer bevel band colour: an Outline effect outside the shape.
    function frameEffect(b) {
        const e = LE.OutlineLayerEffect.create();
        e.radius = Math.max(0.5, (b.radius || 0) * fxScale);
        e.colour = colour(Object.assign({}, b.frame, { alpha: 1 }), 1);
        e.opacity = b.frame.alpha == null ? 1 : b.frame.alpha;
        e.alignment = StrokeAlignment.Outside;
        e.enabled = true;
        return e;
    }

    function finish(node, l) {
        const st = l.style || {};
        const cs = st.contextSettings || {};
        const aff = l._aff || {};
        const s = sel(node);
        let op = cs.opacity == null ? 1 : cs.opacity;
        for (const o of l._opacity || []) op *= o;
        if (op < 0.9995) later(DocumentCommand.createSetOpacity(s, op));
        const bm = aff.blend || SKETCH_BLEND[cs.blendMode || 0];
        if (bm && bm !== 'Normal') later(DocumentCommand.createSetBlendMode(s, blendMode(bm), false));
        let k = 0;
        for (const sh of st.shadows || []) if (sh.isEnabled !== false) later(DocumentCommand.createSetOuterShadowLayerEffect(s, shadowEffect(LE.OuterShadowLayerEffect, sh), k++));
        k = 0;
        for (const sh of st.innerShadows || []) if (sh.isEnabled !== false) later(DocumentCommand.createSetInnerShadowLayerEffect(s, shadowEffect(LE.InnerShadowLayerEffect, sh), k++));
        for (const b of st._affBevels || []) {
            if (b.frame) later(DocumentCommand.createSetOutlineLayerEffect(s, frameEffect(b)));
            later(DocumentCommand.createSetBevelEmbossLayerEffect(s, bevelEffect(b)));
        }
        if (st.blur && st.blur.isEnabled && st.blur.radius > 0) {
            const e = LE.GaussianBlurLayerEffect.create();
            e.radius = st.blur.radius * fxScale;
            e.enabled = true;
            later(DocumentCommand.createSetGaussianBlurLayerEffect(s, e));
        }
        if (l.isVisible === false) later(DocumentCommand.createSetVisibility(s, false));
    }

    // ---------------------------------------------------------------- text
    function textDef(l, fr) {
        const as = l.attributedString || { string: '', attributes: [] };
        const str = as.string || '';
        if (!str) return null;
        const runs = as.attributes && as.attributes.length ? as.attributes : [{ location: 0, length: str.length, attributes: (l.style && l.style.textStyle && l.style.textStyle.encodedAttributes) || {} }];
        const fixed = l.textBehaviour === 1;
        const sb = StoryBuilder.create();
        if (fixed) sb.setToFrameTextDefaultStyle(doc.dpi, doc.rasterFormat); else sb.setToArtisticTextDefaultStyle(doc.dpi, doc.rasterFormat);
        let firstSize = 0, fauxOn = false;
        // Text stroke (Fireworks: a stroke on the glyphs, inside / centre / outside).
        const tb = ((l.style && l.style.borders) || []).find(b => b.isEnabled !== false && b.thickness > 0);
        if (tb) {
            const align = tb.position === 1 ? StrokeAlignment.Inside : tb.position === 2 ? StrokeAlignment.Outside : StrokeAlignment.Centre;
            sb.applyGlyphDelta(StoryDelta.createPenFill(FillDescriptor.createSolid(colour(tb.color, 1))));
            sb.applyGlyphDelta(StoryDelta.createGlyphLineStyleDescriptor(LineStyleDescriptor.create(
                LineStyle.create({ weight: tb.thickness, cap: LineCap.Butt, join: LineJoin.Round, type: LineType.Solid }), { strokeAlignment: align })));
        }
        for (const r of runs) {
            const a = r.attributes || {};
            const fd = a.MSAttributedStringFontAttribute && a.MSAttributedStringFontAttribute.attributes || {};
            const size = fd.size || 12;
            if (!firstSize) firstSize = size;
            if (fd.name) sb.applyGlyphDelta(StoryDelta.createPostscriptName(fd.name));
            sb.applyGlyphDelta(StoryDelta.createGlyphDouble(GlyphAttDoubleType.Height, size));
            sb.applyGlyphDelta(StoryDelta.createBrushFill(FillDescriptor.createSolid(colour(a.MSAttributedStringColorAttribute, 1))));
            if (a.kerning) sb.applyGlyphDelta(StoryDelta.createGlyphDouble(GlyphAttDoubleType.CharacterSpacing, a.kerning / size));
            if (!tb && (a._fauxBold || fauxOn)) {
                // Fake bold (the font has no bold face): a thin centred stroke in the text colour; off again after.
                if (a._fauxBold) sb.applyGlyphDelta(StoryDelta.createPenFill(FillDescriptor.createSolid(colour(a.MSAttributedStringColorAttribute, 1))));
                sb.applyGlyphDelta(StoryDelta.createGlyphLineStyleDescriptor(LineStyleDescriptor.create(
                    LineStyle.create({ weight: a._fauxBold || 0, cap: LineCap.Butt, join: LineJoin.Round, type: a._fauxBold ? LineType.Solid : LineType.None }),
                    { strokeAlignment: StrokeAlignment.Centre })));
                fauxOn = !!a._fauxBold;
            }
            const p = a.paragraphStyle || {};
            const al = p.alignment === 1 ? ParagraphAlignXType.Right : p.alignment === 2 ? ParagraphAlignXType.Centre
                : p.alignment === 3 ? ParagraphAlignXType.JustifyAll : ParagraphAlignXType.Left;
            sb.applyParagraphDelta(StoryDelta.createAlignX(al));
            sb.applyParagraphDelta(StoryDelta.createParagraphDouble(ParagraphAttDoubleType.SpaceBefore, p.paragraphSpacingBefore || 0));
            sb.applyParagraphDelta(StoryDelta.createParagraphDouble(ParagraphAttDoubleType.SpaceAfter, p.paragraphSpacing || 0));
            if (p.maximumLineHeight) {
                // Leading is a character attribute in Affinity.
                sb.applyParagraphDelta(StoryDelta.createLeadingType(ParagraphLeadingType.ExactlyAbsolute));
                sb.applyParagraphDelta(StoryDelta.createParagraphDouble(ParagraphAttDoubleType.AbsoluteLeading, p.maximumLineHeight));
                sb.applyGlyphDelta(StoryDelta.createGlyphDouble(GlyphAttDoubleType.AbsoluteLeading, p.maximumLineHeight));
            }
            const text = str.substr(r.location, r.length);
            const parts = text.split('\n');
            for (let i = 0; i < parts.length; i++) {
                if (i > 0) sb.addParagraphBreak();
                if (parts[i]) sb.addText(parts[i]);
            }
        }
        // Fireworks puts the first baseline 0.8 em below the top of the text box.
        const aff = l._aff || {};
        const base = aff.baseline != null ? aff.baseline : 0.8 * firstSize;
        if (fixed)
            return FrameTextNodeDefinition.createFromStoryBuilder({ x: fr[0], y: fr[1] + (aff.frameShift || 0), width: Math.max(1, fr[2]),
                height: Math.max(fr[3] * 1.5 + firstSize, fr[3] + 2 * firstSize) }, sb);
        const al = runs[0].attributes && runs[0].attributes.paragraphStyle ? runs[0].attributes.paragraphStyle.alignment : 0;
        const x = al === 2 ? fr[0] + fr[2] / 2 : al === 1 ? fr[0] + fr[2] : fr[0];
        return ArtTextNodeDefinition.createFromStoryBuilder({ x: x, y: fr[1] + base }, sb);
    }

    // ---------------------------------------------------------------- layers
    function rectCurve(fr) {
        const pc = PolyCurve.create();
        pc.addCurve(new CurveBuilder().beginXY(fr[0], fr[1]).lineToXY(fr[0] + fr[2], fr[1]).lineToXY(fr[0] + fr[2], fr[1] + fr[3])
            .lineToXY(fr[0], fr[1] + fr[3]).close().createCurve());
        return pc;
    }

    // The node definition for a layer, or null.
    function defOf(l, fr) {
        switch (l._class) {
            case 'group': case 'symbolInstance':
                return ContainerNodeDefinition.create(l.name || 'Group');
            case 'shapePath': case 'rectangle': case 'oval': case 'triangle': case 'polygon': case 'star': case 'shapeGroup': {
                const def = PolyCurveNodeDefinition.createDefault();
                def.setCurves(polyCurveOf(l, fr));
                applyStyleToDef(def, l.style, fr, false);
                return def;
            }
            case 'text':
                return textDef(l, fr);
            case 'bitmap': {
                const im = bitmap(l.image && l.image._ref);
                if (!im) return null;
                const def = ImageNodeDefinition.create(RasterFormat.RGBA8);
                def.bitmap = im.bm;
                def.transform = Transform.createTranslate(fr[0], fr[1]).multiply(Transform.createScale(fr[2] / im.w, fr[3] / im.h));
                return def;
            }
            case 'slice': {
                // Export slices can't be made by script: keep the area as a hidden, named rectangle.
                const def = PolyCurveNodeDefinition.createDefault();
                def.setCurves(rectCurve(fr));
                return def;
            }
            default:
                note('skipped ' + l._class);
                return null;
        }
    }

    function buildLayers(layers, parent, ox, oy) {
        const list = layers || [];
        const items = [], sliceItems = [];
        for (let i = 0; i < list.length; i++) {
            const l = list[i];
            const fr = absFrame(l, ox, oy);
            let def = null;
            try { def = defOf(l, fr); } catch (e) { note((l.name || l._class) + ': ' + e.message); }
            const it = { l, fr, def, clip: null };
            if (l.hasClippingMask) {
                // The mask clips the siblings above it: they go inside the mask shape.
                const rest = [];
                for (i++; i < list.length && !list[i].shouldBreakMaskChain; i++) rest.push(list[i]);
                i--;
                it.clip = rest;
                if (!def) { buildLayers(rest, parent, ox, oy); continue; }
            }
            if (!def) continue;
            if (l.name) def.userDescription = l._class === 'slice' ? 'Slice: ' + l.name : l.name;
            (l._class === 'slice' ? sliceItems : items).push(it);
        }
        addAll(items, parent);
        if (sliceItems.length) addAll(sliceItems, slicesLayer(parent));
        for (const it of items) {
            if (!it.node) continue;
            const l = it.l, fr = it.fr;
            if (l._class === 'group') {
                buildLayers(l.layers, it.node, fr[0], fr[1]);
                if (l._aff && l._aff.mask) {
                    try { addMask(l._aff.mask, it.node, fr); } catch (e) { note((l.name || 'group') + ' mask: ' + e.message); }
                }
            }
            else if (l._class === 'symbolInstance') {
                const m = FW.masters[l.symbolID];
                if (m) {
                    const sx = m.frame.width ? fr[2] / m.frame.width : 1, sy = m.frame.height ? fr[3] / m.frame.height : 1;
                    const prevScale = fxScale;
                    fxScale *= Math.sqrt(Math.abs(sx * sy)) || 1;
                    try { buildLayers(m.layers, it.node, fr[0], fr[1]); } finally { fxScale = prevScale; }
                    if (Math.abs(sx - 1) > 1e-6 || Math.abs(sy - 1) > 1e-6)
                        later(DocumentCommand.createTransform(sel(it.node), Transform.createTranslate(fr[0], fr[1])
                            .multiply(Transform.createScale(sx, sy)).multiply(Transform.createTranslate(-fr[0], -fr[1]))));
                }
            }
            if (it.clip) buildLayers(it.clip, it.node, ox, oy);
            if (l._aff && l._aff.adjust) {
                try { addAdjustments(l._aff.adjust, it.node, fr); } catch (e) { note((l.name || l._class) + ' adjustments: ' + e.message); }
            }
            finish(it.node, l);
            if (l.rotation) {
                const cx = fr[0] + fr[2] / 2, cy = fr[1] + fr[3] / 2;
                const r = -l.rotation * Math.PI / 180;
                later(DocumentCommand.createTransform(sel(it.node), Transform.createTranslate(cx, cy).multiply(Transform.createRotate(r)).multiply(Transform.createTranslate(-cx, -cy))));
            }
        }
    }

    // A grey bitmap mask (white shows) as a mask raster inside the group; nothing shows outside it.
    function addMask(mk, node, fr) {
        const im = FW.images[mk.ref];
        if (!im) return;
        const rgba = inflate(unbase64(im.z), im.w * im.h * 4);
        const pb = PixelBuffer.create(im.w, im.h, doc.maskFormat);
        const a = new Uint8Array(pb.buffer);
        const stride = a.length / im.h;
        for (let y = 0; y < im.h; y++)
            for (let x = 0; x < im.w; x++) a[y * stride + x] = rgba[(y * im.w + x) * 4];
        const def = MaskRasterNodeDefinition.create(pb.createCompatibleBitmap(true));
        def.extendEmpty = true;
        def.transform = Transform.createTranslate(fr[0] + mk.x, fr[1] + mk.y);
        def.userDescription = 'Mask (Fireworks bitmap mask)';
        const b = AddChildNodesCommandBuilder.create();
        b.setInsertionTarget(node);
        b.addNode(def);
        doc.executeCommand(b.createCommand(false, NodeChildType.Enclosure));
    }

    // Fireworks colour adjustments as adjustment layers inside the node (above its children, applied in order).
    function adjustmentDef(a) {
        switch (a.type) {
            case 'hsl': {
                const p = ADJ.HSLShiftAdjustmentParameters.create();
                const m = p.masterParameters;
                m.hueShift = -a.hue * Math.PI / 180; m.saturationShift = a.saturation; m.luminosityShift = 0;
                p.masterParameters = m;
                const d = ADJ.HSLShiftAdjustmentRasterNodeDefinition.create(p);
                d.userDescription = 'HSL (Fireworks Hue/Saturation)';
                return d;
            }
            case 'levels': {
                const p = ADJ.LevelsAdjustmentParameters.create();
                const m = p.masterParameters;
                m.blackLevel = a.inBlack; m.whiteLevel = a.inWhite; m.gamma = a.gamma;
                m.outputBlackLevel = a.outBlack; m.outputWhiteLevel = a.outWhite;
                p.masterParameters = m;
                // Channels 0-2 = red, green, blue: [black, white, gamma, output black, output white].
                (a.channels || []).forEach((v, i) => {
                    const ch = p.getChannelParameters(i);
                    ch.blackLevel = v[0]; ch.whiteLevel = v[1]; ch.gamma = v[2]; ch.outputBlackLevel = v[3]; ch.outputWhiteLevel = v[4];
                    p.setChannelParameters(i, ch);
                });
                const d = ADJ.LevelsAdjustmentRasterNodeDefinition.create(p, ColourSpaceType.RGB);
                d.userDescription = a.name || 'Levels (Fireworks adjustment)';
                return d;
            }
            case 'recolour': {
                const p = ADJ.RecolourAdjustmentParameters.create();
                p.hue = a.hue * 2 * Math.PI; p.saturation = a.saturation; p.lightness = 0;
                const d = ADJ.RecolourAdjustmentRasterNodeDefinition.create(p);
                d.userDescription = 'Recolour (Fireworks colorize)';
                return d;
            }
            case 'curves': {
                // Same natural cubic spline as Fireworks.
                const p = ADJ.CurvesAdjustmentParameters.create();
                const fill = (sp, pts) => { sp.clear(); for (const q of pts) sp.insertPointXY(q[0], q[1]); return sp; };
                if (a.master) p.masterSpline = fill(p.masterSpline, a.master);
                ['red', 'green', 'blue'].forEach((k, i) => { if (a[k]) p.setChannelSpline(i, fill(p.getChannelSpline(i), a[k])); });
                const d = ADJ.CurvesAdjustmentRasterNodeDefinition.create(p, ColourSpaceType.RGB);
                d.userDescription = 'Curves (Fireworks adjustment)';
                return d;
            }
            case 'invert': {
                const d = ADJ.InvertAdjustmentRasterNodeDefinition.create();
                d.userDescription = 'Invert (Fireworks adjustment)';
                return d;
            }
        }
        return null;
    }
    function addAdjustments(list, node, fr) {
        const b = AddChildNodesCommandBuilder.create();
        b.setInsertionTarget(node);
        const fills = [];   // [index, layer] of Color Fill rectangles, styled once added
        let n = 0;
        for (const a of list) {
            let d = null;
            if (a.type === 'colorFill' && a.layer) {
                // A rectangle inside the shape (which clips it) with the fill's colour, opacity and blend mode.
                d = defOf(a.layer, absFrame(a.layer, fr[0], fr[1]));
                if (d) { d.userDescription = a.layer.name; fills.push([n, a.layer]); }
            } else d = adjustmentDef(a);
            if (d) { b.addNode(d); n++; }
        }
        if (!n) return;
        const cmd = b.createCommand(false);
        doc.executeCommand(cmd);
        for (const [i, layer] of fills) finish(cmd.newNodes[n - 1 - i], layer);   // newNodes lists top first
    }

    // Adds sibling definitions with one command (bottom first) and records each item's node.
    function addAll(items, parent) {
        if (!items.length) return;
        const b = AddChildNodesCommandBuilder.create();
        if (parent) b.setInsertionTarget(parent);
        for (const it of items) b.addNode(it.def);
        const cmd = b.createCommand(false);
        doc.executeCommand(cmd);
        const nodes = cmd.newNodes;
        // newNodes lists the added nodes top first.
        for (let i = 0; i < items.length; i++) items[i].node = nodes[items.length - 1 - i];
    }

    let slices = null;
    function slicesLayer(parent) {
        if (!slices) slices = new Map();
        let s = slices.get(parent);
        if (!s) {
            s = add(ContainerNodeDefinition.create('Slices (Fireworks)'), parent);
            later(DocumentCommand.createSetVisibility(sel(s), false));
            slices.set(parent, s);
        }
        return s;
    }

    // ---------------------------------------------------------------- main
    function build() {
        const boards = [];
        let y = 0;
        for (const p of FW.pages) {
            let h = 0;
            for (const ab of p.layers || []) {
                if (ab._class !== 'artboard' && ab._class !== 'symbolMaster') continue;
                boards.push({ ab, x: ab.frame.x, y: y + ab.frame.y, page: p.name });
                h = Math.max(h, ab.frame.y + ab.frame.height);
            }
            y += h + 100;
        }
        if (boards.length === 0) throw new Error('nothing to build');
        const first = boards[0].ab.frame;
        const o = NewDocumentOptions.createDefault();
        o.units = UnitType.Pixel;
        o.dpi = 72;
        o.width = first.width;
        o.height = first.height;
        o.createArtboard = true;
        o.isTransparentBackground = true;
        doc = Document.create(o);
        for (let i = 1; i < boards.length; i++) {
            const b = boards[i];
            doc.addRectangularArtboard({ x: b.x, y: b.y, width: b.ab.frame.width, height: b.ab.frame.height }, false, false, false);
        }
        const nodes = [...doc.artboards].map(a => a.node);
        for (let i = 0; i < boards.length; i++) {
            const b = boards[i], n = nodes[i];
            run(DocumentCommand.createSetDescription(sel(n), b.ab.name || b.page));
            if (b.ab.hasBackgroundColor && b.ab.backgroundColor)
                doc.setBrushFillDescriptor(FillDescriptor.createSolid(colour(b.ab.backgroundColor, 1)), sel(n));
            buildLayers(b.ab.layers, n, b.x, b.y);
        }
        flush();
        return doc;
    }

    const d = build();
    if (log.length) console.log('Notes:\n' + log.join('\n'));
    try {
        const { Application } = require('/application.js');
        const { Environment } = require('/environment.js');
        if (FW.save && Environment.permissions.fileSystem) {
            const path = Application.userDesktopPath + '/' + FW.save;
            d.saveAs(path);
            console.log('Saved ' + path);
        }
    } catch (e) {
        console.log('Not saved: ' + e.message);
    }
    console.log('Built ' + FW.name + ' (image decoding ' + decodeMs + ' ms)');
})();
