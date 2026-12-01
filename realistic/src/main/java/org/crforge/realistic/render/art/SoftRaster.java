/*
 * crforge-realistic - the game's own look for crforge's battle simulator
 * SPDX-License-Identifier: Apache-2.0
 */

package org.crforge.realistic.render.art;

/**
 * Draws a {@link SoftBatch}'s draws into the tiles of a {@link SoftFrame} that changed, as OpenGL
 * would: a pixel is drawn where its centre is inside, shared edges drawn once; textures are read
 * bilinearly, between two mipmaps where they shrink; the sums are those of {@link UberBatch}'s
 * shader and of its blending, on 8 bit channels.
 *
 * <p>A triangle's rows are cut to the tiles to draw, and each piece goes through four loops: the
 * texels, the second mipmap's, the shading where there is any, the blending.
 */
final class SoftRaster {

  private static final int M = 0xFF00FF;

  private final boolean exact;

  /** How far (texels) a corner may be from where the shape's one mapping puts it. */
  private final double off;

  SoftRaster(boolean exact) {
    this.exact = exact;
    off = exact ? 0.03 : 0.1;
  }

  private SoftFrame to;
  private boolean[] dirty;
  private int minY, maxY;

  /** The stretches of pixels to draw in each row of tiles: {@code [start, end)} pairs. */
  private int[] runs = {};

  private int[] runOf = {};
  private int firstRow;

  private int[] texels = {};
  private int[] texels2 = {};

  /** Readies rows of tiles {@code [firstRow, lastRow)}. */
  void target(SoftFrame to, boolean[] dirty, int firstRow, int lastRow) {
    this.to = to;
    this.dirty = dirty;
    this.firstRow = firstRow;
    minY = firstRow << SoftFrame.TILE;
    maxY = Math.min(to.height, lastRow << SoftFrame.TILE);
    scratch(to.width);
    int rows = lastRow - firstRow;
    if (runOf.length < rows + 1) runOf = new int[rows + 1];
    if (runs.length < rows * (to.tilesX + 2)) runs = new int[rows * (to.tilesX + 2)];
    int n = 0;
    for (int r = 0; r < rows; r++) {
      runOf[r] = n;
      int at = (firstRow + r) * to.tilesX;
      for (int c = 0; c < to.tilesX; c++) {
        if (!dirty[at + c]) continue;
        int from = c;
        while (c + 1 < to.tilesX && dirty[at + c + 1]) c++;
        runs[n++] = from << SoftFrame.TILE;
        runs[n++] = Math.min(to.width, (c + 1) << SoftFrame.TILE);
      }
    }
    runOf[rows] = n;
  }

  private void scratch(int n) {
    if (texels.length >= n) return;
    texels = new int[n];
    texels2 = new int[n];
    source = new int[n];
    under = new int[n];
  }

  /** Fills the tiles to draw with what is under them. */
  void base(SoftFrame under, int clear) {
    for (int y = minY; y < maxY; y++) {
      int r = (y >> SoftFrame.TILE) - firstRow;
      int row = y * to.width;
      for (int k = runOf[r]; k < runOf[r + 1]; k += 2) {
        if (under != null) {
          System.arraycopy(
              under.pixels, row + runs[k], to.pixels, row + runs[k], runs[k + 1] - runs[k]);
        } else {
          java.util.Arrays.fill(to.pixels, row + runs[k], row + runs[k + 1], clear);
        }
      }
    }
  }

  // ------------------------------------------------------------------------------------ the draw

  private SoftGl.SoftTexture texture;

  // the shading: out = texel * mul + texel alpha * add, in 16.16
  private boolean shaded;
  private int mr, mg, mb, ma, kr, kg, kb;
  private boolean silhouette, hud, straight, additive, saturate;
  private int gray;
  private int blend;

  // the level of detail of the last triangle, kept while its texture scale is
  private double lastRho = -1;
  private int level, level2, between;

  void draw(SoftBatch b, SoftBatch.Draw d) {
    int top = Math.max(d.y0, minY), bottom = Math.min(d.y1, maxY);
    if (top >= bottom) return;
    shading(d);
    if (d.sprite != null) {
      paste(d, top, bottom);
      return;
    }
    lastRho = -1;
    if (polygon(b, d, top, bottom)) return;
    int[] idx = b.indices;
    for (int i = d.firstIndex, e = d.firstIndex + d.indexCount; i + 2 < e; i += 3) {
      tx[0] = snap(b.x[idx[i]]);
      ty[0] = snap(b.y[idx[i]]);
      tx[1] = snap(b.x[idx[i + 1]]);
      ty[1] = snap(b.y[idx[i + 1]]);
      tx[2] = snap(b.x[idx[i + 2]]);
      ty[2] = snap(b.y[idx[i + 2]]);
      if (plane(b, idx[i], idx[i + 1], idx[i + 2])) fill(3, top, bottom);
    }
  }

  /** The sprite being made, whose top left is the pixel {@code (ox, oy)}; null while drawing. */
  private SoftSprite making;

  private int ox, oy;

  /** The draw's finished pixels, or null when it is not one polygon, or is a flat one. */
  SoftSprite sprite(SoftBatch b, SoftBatch.Draw d, int px, int py, int w, int h) {
    shading(d);
    lastRho = -1;
    making = new SoftSprite(w, h);
    ox = px;
    oy = py;
    flatMade = false;
    scratch(w);
    boolean one = polygon(b, d, 0, h);
    SoftSprite made = making;
    making = null;
    ox = oy = 0;
    if (!one || flatMade) return null;
    made.close();
    return made;
  }

  private boolean flatMade;

  /** Pastes the draw's finished pixels over the tiles to draw. */
  private void paste(SoftBatch.Draw d, int top, int bottom) {
    SoftSprite s = d.sprite;
    int[] dst = to.pixels;
    int[] runs = this.runs;
    top = Math.max(top, d.spriteY);
    bottom = Math.min(bottom, d.spriteY + s.height);
    boolean plain = blend == StateBatch.BLEND_NORMAL && !saturate;
    for (int y = top; y < bottom; y++) {
      int sy = y - d.spriteY;
      int l = Math.max(0, d.spriteX + s.left[sy]), r = Math.min(to.width, d.spriteX + s.right[sy]);
      if (l >= r) continue;
      int from = sy * s.width - d.spriteX;
      int row = y * to.width;
      int sl = d.spriteX + s.solidLeft[sy], sr = d.spriteX + s.solidRight[sy];
      int t = (y >> SoftFrame.TILE) - firstRow;
      for (int k = runOf[t], e = runOf[t + 1]; k < e; k += 2) {
        int p = Math.max(l, runs[k]), q = Math.min(r, runs[k + 1]);
        if (p >= q) {
          if (runs[k] >= r) break;
          continue;
        }
        if (!plain) {
          blend(s.pixels, from + p, row + p, q - p);
          continue;
        }
        int a = Math.max(p, Math.min(q, sl)), b = Math.max(a, Math.min(q, sr));
        if (p < a) over(s.pixels, from + p, dst, row + p, a - p);
        if (a < b) System.arraycopy(s.pixels, from + a, dst, row + a, b - a);
        if (b < q) over(s.pixels, from + b, dst, row + b, q - b);
      }
    }
  }

  /** Reads how the draw's texels are shaded and blended. */
  private void shading(SoftBatch.Draw d) {
    texture = d.texture;
    float vr = (d.color & 255) / 255f;
    float vg = (d.color >>> 8 & 255) / 255f;
    float vb = (d.color >>> 16 & 255) / 255f;
    float va = Math.min(1f, (d.color >>> 24) / 254f);
    silhouette = d.kind == StateBatch.KIND_SILHOUETTE;
    hud = d.kind == StateBatch.KIND_HUD;
    straight = d.straight;
    additive = !d.alphaKept;
    blend = d.blend;
    gray = hud ? Math.round(d.gray * 65536) : 0;
    mr = Math.round(vr * 65536);
    mg = Math.round(vg * 65536);
    mb = Math.round(vb * 65536);
    ma = Math.round(va * 65536);
    kr = Math.round(d.addR * va * 65536);
    kg = Math.round(d.addG * va * 65536);
    kb = Math.round(d.addB * va * 65536);
    boolean adds = (kr | kg | kb) != 0;
    saturate = (adds && !hud) || additive;
    shaded =
        adds
            || silhouette
            || straight
            || additive
            || gray != 0
            || (mr & mg & mb & ma) != 65536
            || (mr | mg | mb | ma) != 65536;
  }

  private static double snap(float p) {
    return Math.rint(p * 256.0) / 256.0;
  }

  // ------------------------------------------------------------------------------------- shapes

  /** The corners of the shape being drawn, in order around it. */
  private double[] tx = new double[16];

  private double[] ty = new double[16];

  /** The texel at a pixel, level 0: {@code (ux x + uy y + uc, vx x + vy y + vc)}. */
  private double ux, uy, uc, vx, vy, vc;

  /**
   * The draw as one convex polygon with one mapping of its texture, as the art's triangle strips
   * and the glyphs' quads are: a row of it is then one piece, not one a triangle. False when it is
   * not.
   */
  private boolean polygon(SoftBatch b, SoftBatch.Draw d, int top, int bottom) {
    int count = d.indexCount;
    int[] idx = b.indices;
    int at = d.firstIndex;
    int base = idx[at];
    int n;
    boolean quad =
        count == 6
            && idx[at + 1] == base + 1
            && idx[at + 2] == base + 2
            && (idx[at + 3] == base + 2 && idx[at + 4] == base + 3 && idx[at + 5] == base
                || idx[at + 3] == base && idx[at + 4] == base + 2 && idx[at + 5] == base + 3);
    if (quad) {
      n = 4;
    } else {
      n = count / 3 + 2;
      for (int i = 0, k = at; i < n - 2; i++, k += 3) {
        if (idx[k] != base + i || idx[k + 1] != base + i + 1 || idx[k + 2] != base + i + 2) {
          return false;
        }
      }
    }
    if (tx.length < n) {
      tx = new double[n * 2];
      ty = new double[n * 2];
    }
    float[] bx = b.x, by = b.y;
    if (quad) {
      for (int i = 0; i < 4; i++) {
        tx[i] = snap(bx[base + i]) - ox;
        ty[i] = snap(by[base + i]) - oy;
      }
    } else {
      // around the strip: its even corners on, its odd ones back
      int o = 0;
      for (int i = 0; i < n; i += 2, o++) {
        tx[o] = snap(bx[base + i]) - ox;
        ty[o] = snap(by[base + i]) - oy;
      }
      for (int i = (n & 1) == 0 ? n - 1 : n - 2; i > 0; i -= 2, o++) {
        tx[o] = snap(bx[base + i]) - ox;
        ty[o] = snap(by[base + i]) - oy;
      }
    }
    boolean left = false, right = false;
    for (int i = 0; i < n; i++) {
      int j = i + 1 == n ? 0 : i + 1, k = j + 1 == n ? 0 : j + 1;
      double turn = (tx[j] - tx[i]) * (ty[k] - ty[j]) - (ty[j] - ty[i]) * (tx[k] - tx[j]);
      // less than a hundredth of a pixel over the edges is the snap's
      double slack =
          0.01
              * (Math.abs(tx[j] - tx[i])
                  + Math.abs(ty[j] - ty[i])
                  + Math.abs(tx[k] - tx[j])
                  + Math.abs(ty[k] - ty[j]));
      if (turn > slack) left = true;
      else if (turn < -slack) right = true;
    }
    if (left && right) return false;
    // the mapping of its largest triangle
    int best = base;
    float bestArea = -1;
    for (int i = 0; i < n - 2; i++) {
      int p = base + i;
      float area =
          Math.abs(
              (bx[p + 1] - bx[p]) * (by[p + 2] - by[p])
                  - (bx[p + 2] - bx[p]) * (by[p + 1] - by[p]));
      if (area > bestArea) {
        bestArea = area;
        best = p;
      }
    }
    if (!plane(b, best, best + 1, best + 2)) return bestArea == 0;
    if (n > 3) {
      double w = texture.widths[0], h = texture.heights[0];
      for (int p = base; p < base + n; p++) {
        double eu = uc + ux * (bx[p] - ox) + uy * (by[p] - oy) - b.u[p] * w;
        double ev = vc + vx * (bx[p] - ox) + vy * (by[p] - oy) - b.v[p] * h;
        if (eu > off || eu < -off || ev > off || ev < -off) return false;
      }
    }
    fill(n, top, bottom);
    return true;
  }

  /** The mapping of the triangle's texture; false when it has no area. */
  private boolean plane(SoftBatch b, int i0, int i1, int i2) {
    double x0 = snap(b.x[i0]) - ox, x1 = snap(b.x[i1]) - ox - x0, x2 = snap(b.x[i2]) - ox - x0;
    double y0 = snap(b.y[i0]) - oy, y1 = snap(b.y[i1]) - oy - y0, y2 = snap(b.y[i2]) - oy - y0;
    double area = x1 * y2 - x2 * y1;
    if (area == 0) return false;
    double w = texture.widths[0] / area, h = texture.heights[0] / area;
    double u0 = b.u[i0], u1 = b.u[i1] - u0, u2 = b.u[i2] - u0;
    double v0 = b.v[i0], v1 = b.v[i1] - v0, v2 = b.v[i2] - v0;
    ux = (u1 * y2 - u2 * y1) * w;
    uy = (u2 * x1 - u1 * x2) * w;
    vx = (v1 * y2 - v2 * y1) * h;
    vy = (v2 * x1 - v1 * x2) * h;
    uc = u0 * texture.widths[0] - ux * x0 - uy * y0;
    vc = v0 * texture.heights[0] - vx * x0 - vy * y0;
    double rho = Math.max(ux * ux + vx * vx, uy * uy + vy * vy);
    if (Math.abs(rho - lastRho) > lastRho * 1e-4) lod(rho);
    one.set(texture, level, this);
    if (between > 0) two.set(texture, level2, this);
    return true;
  }

  /** The mipmaps a shape is read from: {@code between} 256ths of the way from one to the next. */
  private void lod(double rho) {
    lastRho = rho;
    level = level2 = between = 0;
    if (!texture.mipmapped || rho <= 1) return;
    double lod = 0.5 * Math.log(rho) / Math.log(2);
    int most = texture.levels.length - 1;
    if (!exact) {
      level = level2 = Math.min(most, (int) Math.rint(lod));
      return;
    }
    level = Math.min(most, (int) lod);
    level2 = Math.min(most, level + 1);
    between = level2 == level ? 0 : (int) Math.round((lod - level) * 256);
    if (between >= 256) {
      level = level2;
      between = 0;
    }
  }

  /** A mipmap and the mapping into it, 16.16, from pixels to the texels' corners. */
  private static final class Mip {
    int[] px;
    int w, h, du, dv;
    double ux, uy, uc, vx, vy, vc;

    void set(SoftGl.SoftTexture t, int level, SoftRaster r) {
      px = t.levels[level];
      w = t.widths[level];
      h = t.heights[level];
      double su = 65536.0 * w / t.widths[0], sv = 65536.0 * h / t.heights[0];
      ux = r.ux * su;
      uy = r.uy * su;
      uc = r.uc * su - 32768.0;
      vx = r.vx * sv;
      vy = r.vy * sv;
      vc = r.vc * sv - 32768.0;
      du = (int) Math.rint(ux);
      dv = (int) Math.rint(vx);
    }
  }

  private final Mip one = new Mip();
  private final Mip two = new Mip();

  private int[] lefts = {};
  private int[] rights = {};

  /** The first row whose centre is below {@code y}. */
  private static int row(double y) {
    return (int) Math.floor(y - 0.5) + 1;
  }

  /** Draws the convex polygon of the first {@code n} corners. */
  private void fill(int n, int top, int bottom) {
    double lo = ty[0], hi = ty[0], minX = tx[0], maxX = tx[0];
    for (int i = 1; i < n; i++) {
      lo = Math.min(lo, ty[i]);
      hi = Math.max(hi, ty[i]);
      minX = Math.min(minX, tx[i]);
      maxX = Math.max(maxX, tx[i]);
    }
    // a row whose centre is on the shape's top is out and on its bottom in: OpenGL's rows run up
    int from = Math.max(top, row(lo));
    int end = Math.min(bottom, row(hi));
    if (from >= end) return;
    if (lefts.length < end) {
      lefts = new int[end * 2];
      rights = new int[end * 2];
    }
    java.util.Arrays.fill(lefts, from, end, Integer.MAX_VALUE);
    java.util.Arrays.fill(rights, from, end, Integer.MIN_VALUE);
    for (int i = 0; i < n; i++) {
      int j = i + 1 == n ? 0 : i + 1;
      // an edge's crossing of a row is worked out from its ends alone, top first, so the shapes on
      // either side of it agree
      int a = ty[i] < ty[j] ? i : j, c = a == i ? j : i;
      double ya = ty[a], xa = tx[a];
      int first = Math.max(from, row(ya));
      int last = Math.min(end, row(ty[c]));
      if (first >= last) continue;
      double slope = (tx[c] - xa) / (ty[c] - ya);
      double x = xa - 0.5 + (0.5 - ya) * slope;
      for (int y = first; y < last; y++) {
        int cross = (int) Math.ceil(x + y * slope);
        if (cross < lefts[y]) lefts[y] = cross;
        if (cross > rights[y]) rights[y] = cross;
      }
    }
    boolean flat = flat(minX, lo, maxX, hi);
    int colour = flat && making == null ? flatColour() : 0;
    if (flat && making == null && colour == 0 && blend != StateBatch.BLEND_MULTIPLY) return;
    if (making != null) {
      flatMade = flat;
      if (flat) return;
      for (int y = from; y < end; y++) {
        int left = Math.max(0, lefts[y]), right = Math.min(making.width, rights[y]);
        if (left >= right) continue;
        texels(y, left, right - left);
        System.arraycopy(texels, 0, making.pixels, y * making.width + left, right - left);
      }
      return;
    }
    int[] runs = this.runs;
    for (int y = from; y < end; y++) {
      int left = Math.max(0, lefts[y]), right = Math.min(to.width, rights[y]);
      if (left >= right) continue;
      int r = (y >> SoftFrame.TILE) - firstRow;
      for (int k = runOf[r], e = runOf[r + 1]; k < e; k += 2) {
        int p = Math.max(left, runs[k]);
        int q = Math.min(right, runs[k + 1]);
        if (p < q) {
          if (flat) flatSpan(y, p, q - p, colour);
          else span(y, p, q - p);
        } else if (runs[k] >= right) {
          break;
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------- flats

  /** Texels looked at for a shape of one colour: a panel stretched out of a few. */
  private static final int FLAT = 64;

  /** Whether all the texels the shape reads are the same. */
  private boolean flat(double x0, double y0, double x1, double y1) {
    if (!flat(one, x0, y0, x1, y1)) return false;
    return between == 0 || flat(two, x0, y0, x1, y1) && first(two) == first(one);
  }

  private int flatTexel;

  private int first(Mip m) {
    return m == one ? flatTexel : m.px[flatAt];
  }

  private int flatAt;

  private boolean flat(Mip m, double x0, double y0, double x1, double y1) {
    double au = m.ux * x0, bu = m.ux * x1, cu = m.uy * y0, du = m.uy * y1;
    double av = m.vx * x0, bv = m.vx * x1, cv = m.vy * y0, dv = m.vy * y1;
    double lu = m.uc + Math.min(au, bu) + Math.min(cu, du);
    double hu = m.uc + Math.max(au, bu) + Math.max(cu, du);
    double lv = m.vc + Math.min(av, bv) + Math.min(cv, dv);
    double hv = m.vc + Math.max(av, bv) + Math.max(cv, dv);
    if ((hu - lu) * (hv - lv) > FLAT * 65536.0 * 65536.0) return false;
    int l = clamp((int) Math.floor(lu / 65536.0), m.w), r = clamp((int) (hu / 65536.0) + 1, m.w);
    int t = clamp((int) Math.floor(lv / 65536.0), m.h), b = clamp((int) (hv / 65536.0) + 1, m.h);
    if ((r - l + 1) * (b - t + 1) > FLAT * 2) return false;
    int want = m.px[t * m.w + l];
    for (int y = t; y <= b; y++) {
      for (int x = l; x <= r; x++) if (m.px[y * m.w + x] != want) return false;
    }
    flatAt = t * m.w + l;
    if (m == one) flatTexel = want;
    return true;
  }

  private static int clamp(int v, int size) {
    return Math.max(0, Math.min(size - 1, v));
  }

  private int flatColour() {
    texels[0] = flatTexel;
    if (shaded) shade(texels, 1);
    return texels[0];
  }

  private void flatSpan(int y, int x, int n, int s) {
    int at = y * to.width + x;
    int[] dst = to.pixels;
    int ia = 255 - (s >>> 24);
    if (blend != StateBatch.BLEND_NORMAL || saturate && ia != 0) {
      java.util.Arrays.fill(texels, 0, n, s);
      blend(texels, 0, at, n);
    } else if (ia == 0) {
      java.util.Arrays.fill(dst, at, at + n, s);
    } else {
      for (int i = at; i < at + n; i++) dst[i] = over(s, dst[i]);
    }
  }

  // ---------------------------------------------------------------------------------------- spans

  private void span(int y, int x, int n) {
    texels(y, x, n);
    blend(texels, 0, y * to.width + x, n);
  }

  /** The row's finished texels. */
  private void texels(int y, int x, int n) {
    fetch(texels, n, one, x + 0.5, y + 0.5);
    if (between > 0) {
      fetch(texels2, n, two, x + 0.5, y + 0.5);
      lerp(texels, texels2, n, between);
    }
    if (shaded) shade(texels, n);
  }

  private void blend(int[] src, int from, int at, int n) {
    if (blend == StateBatch.BLEND_SCREEN) screen(src, from, to.pixels, at, n);
    else if (blend == StateBatch.BLEND_MULTIPLY) multiply(src, from, to.pixels, at, n);
    else if (saturate) overHeld(src, from, to.pixels, at, n);
    else over(src, from, to.pixels, at, n);
  }

  // --------------------------------------------------------------------------------------- texels

  private static void fetch(int[] out, int n, Mip m, double x, double y) {
    int iu = (int) Math.floor(m.uc + m.ux * x + m.uy * y);
    int iv = (int) Math.floor(m.vc + m.vx * x + m.vy * y);
    int du = m.du, dv = m.dv;
    long eu = iu + (long) du * (n - 1), ev = iv + (long) dv * (n - 1);
    int maxU = (m.w - 1) << 16, maxV = (m.h - 1) << 16;
    // all four texels of every pixel inside: no sign bit, nothing at the last texel or over
    if ((iu | iv | eu | ev) >= 0 && iu < maxU && iv < maxV && eu < maxU && ev < maxV) {
      if (dv == 0) straightRow(out, n, m.px, m.w, iu, iv, du);
      else inside(out, n, m.px, m.w, iu, iv, du, dv);
    } else {
      clamped(out, n, m.px, m.w, m.h, iu, iv, du, dv);
    }
  }

  private static void straightRow(int[] out, int n, int[] px, int w, int iu, int iv, int idu) {
    int row = (iv >> 16) * w;
    int below = row + w;
    int fy = iv >> 8 & 255;
    for (int i = 0; i < n; i++) {
      int x = iu >> 16;
      int a = px[row + x], b = px[row + x + 1], c = px[below + x], d = px[below + x + 1];
      out[i] = (a | b | c | d) == 0 ? 0 : mix(a, b, c, d, iu >> 8 & 255, fy);
      iu += idu;
    }
  }

  private static void inside(int[] out, int n, int[] px, int w, int iu, int iv, int idu, int idv) {
    for (int i = 0; i < n; i++) {
      int p = (iv >> 16) * w + (iu >> 16);
      int a = px[p], b = px[p + 1], c = px[p + w], d = px[p + w + 1];
      out[i] = (a | b | c | d) == 0 ? 0 : mix(a, b, c, d, iu >> 8 & 255, iv >> 8 & 255);
      iu += idu;
      iv += idv;
    }
  }

  private static void clamped(
      int[] out, int n, int[] px, int w, int h, int iu, int iv, int idu, int idv) {
    for (int i = 0; i < n; i++) {
      int x = iu >> 16, y = iv >> 16;
      int x0 = Math.max(0, Math.min(w - 1, x)), x1 = Math.max(0, Math.min(w - 1, x + 1));
      int y0 = Math.max(0, Math.min(h - 1, y)) * w, y1 = Math.max(0, Math.min(h - 1, y + 1)) * w;
      out[i] =
          mix(px[y0 + x0], px[y0 + x1], px[y1 + x0], px[y1 + x1], iu >> 8 & 255, iv >> 8 & 255);
      iu += idu;
      iv += idv;
    }
  }

  /** Four texels by their shares, 256ths that sum to 256. */
  static int mix(int a, int b, int c, int d, int fx, int fy) {
    int wd = fx * fy + 128 >> 8;
    int wc = fy - wd, wb = fx - wd, wa = 256 - fx - fy + wd;
    int even = (a & M) * wa + (b & M) * wb + (c & M) * wc + (d & M) * wd + 0x800080;
    int odd =
        (a >>> 8 & M) * wa
            + (b >>> 8 & M) * wb
            + (c >>> 8 & M) * wc
            + (d >>> 8 & M) * wd
            + 0x800080;
    return even >>> 8 & M | odd & 0xFF00FF00;
  }

  private static void lerp(int[] buf, int[] other, int n, int f) {
    int g = 256 - f;
    for (int i = 0; i < n; i++) {
      int a = buf[i], b = other[i];
      int even = (a & M) * g + (b & M) * f + 0x800080;
      int odd = (a >>> 8 & M) * g + (b >>> 8 & M) * f + 0x800080;
      buf[i] = even >>> 8 & M | odd & 0xFF00FF00;
    }
  }

  // -------------------------------------------------------------------------------------- shading

  private void shade(int[] buf, int n) {
    if (n >= 8 && !straight && gray == 0) {
      if (hud && additive) shadeHudAdd(buf, n);
      else if (hud) shadeHud(buf, n, mr, mg, mb, ma, kr, kg, kb);
      else if (silhouette && !additive) shadeShadow(buf, n, mr, mg, mb, ma);
      else if (!silhouette) shadeArt(buf, n, mr, mg, mb, ma, kr, kg, kb, additive ? 0 : -1);
      else shadeAny(buf, n);
      return;
    }
    shadeAny(buf, n);
  }

  private void shadeAny(int[] buf, int n) {
    for (int i = 0; i < n; i++) {
      int p = buf[i];
      if (p == 0) continue;
      int ta = p >>> 24;
      int r = silhouette ? ta : p & 255;
      int g = silhouette ? ta : p >>> 8 & 255;
      int b = silhouette ? ta : p >>> 16 & 255;
      int a = ta * ma + 32768 >>> 16;
      r = Math.min(255, r * mr + ta * kr + 32768 >> 16);
      g = Math.min(255, g * mg + ta * kg + 32768 >> 16);
      b = Math.min(255, b * mb + ta * kb + 32768 >> 16);
      if (hud) {
        r = Math.min(r, a);
        g = Math.min(g, a);
        b = Math.min(b, a);
        if (gray != 0) {
          int l = r * 19595 + g * 38470 + b * 7471 >> 16;
          r += (l - r) * gray + 32768 >> 16;
          g += (l - g) * gray + 32768 >> 16;
          b += (l - b) * gray + 32768 >> 16;
        }
      }
      if (straight) {
        r = div255(r * a);
        g = div255(g * a);
        b = div255(b * a);
      }
      buf[i] = r | g << 8 | b << 16 | (additive ? 0 : a) << 24;
    }
  }

  private static void shadeArt(
      int[] buf, int n, int mr, int mg, int mb, int ma, int kr, int kg, int kb, int keep) {
    for (int i = 0; i < n; i++) {
      int p = buf[i];
      int ta = p >>> 24;
      int a = ta * ma + 32768 >>> 16;
      int r = Math.min(255, (p & 255) * mr + ta * kr + 32768 >> 16);
      int g = Math.min(255, (p >>> 8 & 255) * mg + ta * kg + 32768 >> 16);
      int b = Math.min(255, (p >>> 16 & 255) * mb + ta * kb + 32768 >> 16);
      buf[i] = r | g << 8 | b << 16 | (a & keep) << 24;
    }
  }

  private static void shadeHud(
      int[] buf, int n, int mr, int mg, int mb, int ma, int kr, int kg, int kb) {
    for (int i = 0; i < n; i++) {
      int p = buf[i];
      int ta = p >>> 24;
      int a = ta * ma + 32768 >>> 16;
      int r = Math.min(a, (p & 255) * mr + ta * kr + 32768 >> 16);
      int g = Math.min(a, (p >>> 8 & 255) * mg + ta * kg + 32768 >> 16);
      int b = Math.min(a, (p >>> 16 & 255) * mb + ta * kb + 32768 >> 16);
      buf[i] = r | g << 8 | b << 16 | a << 24;
    }
  }

  private void shadeHudAdd(int[] buf, int n) {
    shadeHud(buf, n, mr, mg, mb, ma, kr, kg, kb);
    for (int i = 0; i < n; i++) buf[i] &= 0xFFFFFF;
  }

  private static void shadeShadow(int[] buf, int n, int mr, int mg, int mb, int ma) {
    for (int i = 0; i < n; i++) {
      int ta = buf[i] >>> 24;
      int a = ta * ma + 32768 >>> 16;
      int r = ta * mr + 32768 >>> 16;
      int g = ta * mg + 32768 >>> 16;
      int b = ta * mb + 32768 >>> 16;
      buf[i] = r | g << 8 | b << 16 | a << 24;
    }
  }

  private static int div255(int v) {
    v += 128;
    return v + (v >> 8) >> 8;
  }

  // ------------------------------------------------------------------------------------- blending

  // Java turns a loop over arrays that start at the same place into vector code, and one that reads
  // at one offset and writes at another not: so a row worth it is copied out, blended and copied
  // back, at under half the cost a pixel.

  /** Rows from here are copied out. */
  private static final int ROW = 16;

  private int[] source = {};
  private int[] under = {};

  /** The stretch of the source at index 0 of an array. */
  private int[] sourceRow(int[] src, int from, int n) {
    if (from == 0) return src;
    System.arraycopy(src, from, source, 0, n);
    return source;
  }

  /** {@code s + d (1 - a)}, premultiplied: never over 255. */
  private void over(int[] src, int from, int[] dst, int at, int n) {
    if (n < ROW) {
      for (int i = 0; i < n; i++) dst[at + i] = over(src[from + i], dst[at + i]);
      return;
    }
    int[] s = sourceRow(src, from, n);
    int[] d = under;
    System.arraycopy(dst, at, d, 0, n);
    overRow(s, d, n);
    System.arraycopy(d, 0, dst, at, n);
  }

  private static void overRow(int[] src, int[] dst, int n) {
    for (int i = 0; i < n; i++) {
      int s = src[i];
      int d = dst[i];
      int ia = 255 - (s >>> 24);
      int even = (d & M) * ia + 0x800080;
      even = even + (even >>> 8 & M) >>> 8 & M;
      int odd = (d >>> 8 & M) * ia + 0x800080;
      odd = odd + (odd >>> 8 & M) & 0xFF00FF00;
      dst[i] = s + (even | odd);
    }
  }

  private static int over(int s, int d) {
    int ia = 255 - (s >>> 24);
    int even = (d & M) * ia + 0x800080;
    even = even + (even >>> 8 & M) >>> 8 & M;
    int odd = (d >>> 8 & M) * ia + 0x800080;
    odd = odd + (odd >>> 8 & M) & 0xFF00FF00;
    return s + (even | odd);
  }

  /** The same for colours that can be more than their alpha (added ones): held at 255. */
  private void overHeld(int[] src, int from, int[] dst, int at, int n) {
    if (n < ROW) {
      for (int i = 0; i < n; i++) dst[at + i] = overHeld(src[from + i], dst[at + i]);
      return;
    }
    int[] s = sourceRow(src, from, n);
    int[] d = under;
    System.arraycopy(dst, at, d, 0, n);
    overHeldRow(s, d, n);
    System.arraycopy(d, 0, dst, at, n);
  }

  private static void overHeldRow(int[] src, int[] dst, int n) {
    for (int i = 0; i < n; i++) {
      int s = src[i];
      int d = dst[i];
      int ia = 255 - (s >>> 24);
      int even = (d & M) * ia + 0x800080;
      even = (even + (even >>> 8 & M) >>> 8 & M) + (s & M);
      int odd = (d >>> 8 & M) * ia + 0x800080;
      odd = (odd + (odd >>> 8 & M) >>> 8 & M) + (s >>> 8 & M);
      // a lane over 255 has its ninth bit set: all ones there
      int over = even & 0x1000100;
      even = (even | over - (over >>> 8)) & M;
      over = odd & 0x1000100;
      odd = (odd | over - (over >>> 8)) & M;
      dst[i] = even | odd << 8;
    }
  }

  private static int overHeld(int s, int d) {
    int ia = 255 - (s >>> 24);
    int even = (d & M) * ia + 0x800080;
    even = (even + (even >>> 8 & M) >>> 8 & M) + (s & M);
    int odd = (d >>> 8 & M) * ia + 0x800080;
    odd = (odd + (odd >>> 8 & M) >>> 8 & M) + (s >>> 8 & M);
    int over = even & 0x1000100;
    even = (even | over - (over >>> 8)) & M;
    over = odd & 0x1000100;
    odd = (odd | over - (over >>> 8)) & M;
    return even | odd << 8;
  }

  /** {@code s + d (1 - s)}. */
  private static void screen(int[] src, int from, int[] dst, int at, int n) {
    for (int i = 0; i < n; i++) {
      int s = src[from + i];
      if (s == 0) continue;
      int d = dst[at + i];
      int r = s & 255, g = s >>> 8 & 255, b = s >>> 16 & 255;
      r += div255((d & 255) * (255 - r));
      g += div255((d >>> 8 & 255) * (255 - g));
      b += div255((d >>> 16 & 255) * (255 - b));
      dst[at + i] = r | g << 8 | b << 16 | 0xFF000000;
    }
  }

  /** {@code d s + d (1 - a)}. */
  private static void multiply(int[] src, int from, int[] dst, int at, int n) {
    for (int i = 0; i < n; i++) {
      int s = src[from + i];
      if (s == 0) continue;
      int d = dst[at + i];
      int ia = 255 - (s >>> 24);
      int r = Math.min(255, div255((d & 255) * ((s & 255) + ia)));
      int g = Math.min(255, div255((d >>> 8 & 255) * ((s >>> 8 & 255) + ia)));
      int b = Math.min(255, div255((d >>> 16 & 255) * ((s >>> 16 & 255) + ia)));
      dst[at + i] = r | g << 8 | b << 16 | 0xFF000000;
    }
  }
}
