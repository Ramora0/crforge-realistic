/*
 * crforge-realistic - the game's own look for crforge's battle simulator
 * SPDX-License-Identifier: Apache-2.0
 */

package org.crforge.realistic.render.art;

import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Matrix4;
import java.util.Arrays;

/**
 * The renderer's batch without a GPU: a frame's draws are gathered, and at its end {@link
 * SoftRaster} draws them into a {@link SoftFrame}, in their order.
 *
 * <p>Only what changed is drawn. Each tile of the frame is drawn from a list of draws (their
 * corners, texture coordinates, texture and shading); a tile whose list is the one its pixels were
 * last drawn from keeps them. The ground ({@link #endGround}) is a picture of its own kept the same
 * way, and is where the tiles drawn start from. Both are exact: the picture is the one drawing
 * everything gives.
 */
public final class SoftBatch extends StateBatch {

  /** Threads that draw ({@code -Dcrforge.soft.threads}, 1): bands of the frame each. */
  public static final String THREADS = "crforge.soft.threads";

  /**
   * How the art is read ({@code -Dcrforge.soft.quality}): {@code fast}, the default, from one
   * mipmap, the objects placed to an eighth of a pixel and their finished pixels kept ({@link
   * SoftSprite}); {@code exact}, as a GPU would every frame.
   */
  public static final String QUALITY = "crforge.soft.quality";

  /** Places a pixel has for an object, each way ({@code -Dcrforge.soft.places}); 0: any. */
  public static final String PLACES = "crforge.soft.places";

  private final int places = Integer.getInteger(PLACES, 8);

  final boolean exact = "exact".equals(System.getProperty(QUALITY));

  private static final int CLEAR = 0xFF000000 | 28 | 33 << 8 | 31 << 16;

  float[] x = new float[16384];
  float[] y = new float[16384];
  float[] u = new float[16384];
  float[] v = new float[16384];
  int vertexCount;
  int[] indices = new int[65536];
  int indexCount;

  Draw[] draws = new Draw[1024];
  int drawCount;

  /** One draw gathered: its triangles, its texture and how its texels are shaded and blended. */
  static final class Draw {
    SoftGl.SoftTexture texture;
    int firstIndex, indexCount;
    int x0, y0, x1, y1; // pixels it can touch, the ends not included
    int kind, blend, color;
    boolean alphaKept, straight, dirty;
    float addR, addG, addB, gray;
    long hash, shade;

    /** Its finished pixels, pasted with their top left at {@code (spriteX, spriteY)}, or null. */
    SoftSprite sprite;

    int spriteX, spriteY;

    /** The command drawn and its place in pixels, its corners not worked out yet; or null. */
    ScScene.Command command;

    float m00, m01, m02, m10, m11, m12;
  }

  private SoftFrame target;
  private SoftFrame ground;
  private boolean grounded;
  private final SoftRaster[] rasters;
  private final java.util.concurrent.ExecutorService pool;

  private long[] tileHash = {};
  private boolean[] dirty = {};

  /** Tiles drawn and tiles there were, for the bench. */
  public long tilesDrawn, tilesSeen;

  public long rasterNanos;

  /** Of that, the ground's, and the working out of which tiles changed. */
  public long groundNanos, hashNanos;

  public long groundTiles;

  public SoftBatch() {
    int threads = Math.max(1, Integer.getInteger(THREADS, 1));
    rasters = new SoftRaster[threads];
    for (int i = 0; i < threads; i++) rasters[i] = new SoftRaster(exact);
    pool =
        threads == 1
            ? null
            : java.util.concurrent.Executors.newFixedThreadPool(
                threads - 1,
                r -> {
                  Thread t = new Thread(r, "soft raster");
                  t.setDaemon(true);
                  return t;
                });
    for (int i = 0; i < draws.length; i++) draws[i] = new Draw();
  }

  /** The frame drawn into from now on. */
  public void target(SoftFrame frame) {
    target = frame;
    if (ground == null || ground.width != frame.width || ground.height != frame.height) {
      ground = new SoftFrame(frame.width, frame.height);
    }
  }

  @Override
  public void beginFrame() {
    super.beginFrame();
    vertexCount = indexCount = drawCount = 0;
    grounded = false;
  }

  @Override
  public void endGround() {
    raster(ground, null);
    vertexCount = indexCount = drawCount = 0;
    grounded = true;
  }

  @Override
  public void endFrame() {
    super.endFrame();
    raster(target, grounded ? ground : null);
    vertexCount = indexCount = drawCount = 0;
  }

  /** The draws keep until the frame's end: nothing else draws here. */
  @Override
  protected void submit() {}

  /** The corners are placed as they are drawn. */
  @Override
  protected void matrixChanging() {}

  // ------------------------------------------------------------------------------------ gathering

  @Override
  public void draw(
      Texture texture,
      float[] polygon,
      int verticesOffset,
      int verticesCount,
      short[] polygonTriangles,
      int trianglesOffset,
      int trianglesCount) {
    int n = verticesCount / 5;
    reserve(n, trianglesCount);
    int base = vertexCount;
    if (!gather(texture, polygon, verticesOffset, n)) return;
    int o = indexCount;
    for (int i = trianglesOffset, e = trianglesOffset + trianglesCount; i < e; i++) {
      indices[o++] = base + polygonTriangles[i];
    }
    close(o);
  }

  /** Quads of four 5-float vertices each: glyphs. */
  @Override
  public void draw(Texture texture, float[] spriteVertices, int offset, int count) {
    for (int q = offset; q + 20 <= offset + count; q += 20) {
      reserve(4, 6);
      int base = vertexCount;
      if (!gather(texture, spriteVertices, q, 4)) continue;
      int o = indexCount;
      indices[o++] = base;
      indices[o++] = base + 1;
      indices[o++] = base + 2;
      indices[o++] = base + 2;
      indices[o++] = base + 3;
      indices[o++] = base;
      close(o);
    }
  }

  private void reserve(int n, int triangles) {
    if (vertexCount + n > x.length) {
      int to = Math.max(vertexCount + n, x.length * 2);
      x = Arrays.copyOf(x, to);
      y = Arrays.copyOf(y, to);
      u = Arrays.copyOf(u, to);
      v = Arrays.copyOf(v, to);
    }
    if (indexCount + triangles > indices.length) {
      indices = Arrays.copyOf(indices, Math.max(indexCount + triangles, indices.length * 2));
    }
    if (drawCount == draws.length) {
      draws = Arrays.copyOf(draws, drawCount * 2);
      for (int i = drawCount; i < draws.length; i++) draws[i] = new Draw();
    }
  }

  private static final long K = 0x9E3779B97F4A7C15L;

  private static long mix(long h, long value) {
    h = (h ^ value) * K;
    return h ^ h >>> 29;
  }

  /** Places the draw's corners in pixels; false when it is off the frame. */
  private boolean gather(Texture texture, float[] from, int offset, int n) {
    float[] m = getProjectionMatrix().val;
    float hw = target.width / 2f, hh = target.height / 2f;
    float ax = m[Matrix4.M00] * hw, bx = m[Matrix4.M01] * hw, cx = (m[Matrix4.M03] + 1f) * hw;
    float ay = m[Matrix4.M10] * -hh, by = m[Matrix4.M11] * -hh, cy = (1f - m[Matrix4.M13]) * hh;
    float minX = Float.POSITIVE_INFINITY, minY = minX, maxX = Float.NEGATIVE_INFINITY, maxY = maxX;
    int o = vertexCount;
    long h = K;
    for (int i = 0, f = offset; i < n; i++, f += 5, o++) {
      float px = from[f] * ax + from[f + 1] * bx + cx;
      float py = from[f] * ay + from[f + 1] * by + cy;
      x[o] = px;
      y[o] = py;
      u[o] = from[f + 3];
      v[o] = from[f + 4];
      if (px < minX) minX = px;
      if (px > maxX) maxX = px;
      if (py < minY) minY = py;
      if (py > maxY) maxY = py;
      h =
          mix(
              h,
              (long) Float.floatToRawIntBits(px) << 32 | Float.floatToRawIntBits(py) & 0xFFFFFFFFL);
      h =
          mix(
              h,
              (long) Float.floatToRawIntBits(u[o]) << 32
                  | Float.floatToRawIntBits(v[o]) & 0xFFFFFFFFL);
    }
    int x0 = Math.max(0, (int) Math.floor(minX));
    int y0 = Math.max(0, (int) Math.floor(minY));
    int x1 = Math.min(target.width, (int) Math.ceil(maxX) + 1);
    int y1 = Math.min(target.height, (int) Math.ceil(maxY) + 1);
    if (x0 >= x1 || y0 >= y1) return false;
    SoftGl.SoftTexture t = SoftGl.of(texture);
    if (t == null || t.levels.length == 0) return false;
    Draw d = describe(t, texture, Float.floatToRawIntBits(from[offset + 2]), x0, y0, x1, y1);
    d.command = null;
    d.hash = mix(h, d.shade);
    d.firstIndex = indexCount;
    vertexCount += n;
    return true;
  }

  /** Fills the next draw in with the batch's state. */
  private Draw describe(
      SoftGl.SoftTexture t, Texture texture, int color, int x0, int y0, int x1, int y1) {
    Draw d = draws[drawCount];
    d.texture = t;
    d.x0 = x0;
    d.y0 = y0;
    d.x1 = x1;
    d.y1 = y1;
    d.kind = kind;
    d.blend = blend;
    d.alphaKept = alphaKept;
    d.straight = straight;
    d.color = color;
    d.addR = addR;
    d.addG = addG;
    d.addB = addB;
    d.gray = gray;
    long shade = mix(K, (long) d.color << 32 | texture.getTextureObjectHandle());
    shade = mix(shade, kind | blend << 4 | (alphaKept ? 256 : 0) | (straight ? 512 : 0));
    shade =
        mix(
            shade,
            (long) Float.floatToRawIntBits(addR) << 32
                | Float.floatToRawIntBits(addG) & 0xFFFFFFFFL);
    shade =
        mix(
            shade,
            (long) Float.floatToRawIntBits(addB) << 32
                | Float.floatToRawIntBits(gray) & 0xFFFFFFFFL);
    d.shade = shade;
    return d;
  }

  @Override
  boolean shape(Texture texture, ScScene.Command c, com.badlogic.gdx.math.Affine2 m, float color) {
    float[] p = getProjectionMatrix().val;
    float hw = target.width / 2f, hh = target.height / 2f;
    float ax = p[Matrix4.M00] * hw, cx = (p[Matrix4.M03] + 1f) * hw;
    float ay = p[Matrix4.M11] * -hh, cy = (1f - p[Matrix4.M13]) * hh;
    float m00 = m.m00 * ax, m01 = m.m01 * ax, m02 = m.m02 * ax + cx;
    float m10 = m.m10 * ay, m11 = m.m11 * ay, m12 = m.m12 * ay + cy;
    float mx = m00 * c.midX + m01 * c.midY + m02, my = m10 * c.midX + m11 * c.midY + m12;
    float ex = Math.abs(m00) * c.halfX + Math.abs(m01) * c.halfY;
    float ey = Math.abs(m10) * c.halfX + Math.abs(m11) * c.halfY;
    int x0 = Math.max(0, (int) Math.floor(mx - ex));
    int y0 = Math.max(0, (int) Math.floor(my - ey));
    int x1 = Math.min(target.width, (int) Math.ceil(mx + ex) + 1);
    int y1 = Math.min(target.height, (int) Math.ceil(my + ey) + 1);
    if (x0 >= x1 || y0 >= y1) return true;
    SoftGl.SoftTexture t = SoftGl.of(texture);
    if (t == null || t.levels.length == 0) return true;
    if (drawCount == draws.length) reserve(0, 0);
    Draw d = describe(t, texture, Float.floatToRawIntBits(color), x0, y0, x1, y1);
    d.command = c;
    d.m00 = m00;
    d.m01 = m01;
    d.m02 = m02;
    d.m10 = m10;
    d.m11 = m11;
    d.m12 = m12;
    // what it looks like but for where it is, then where
    long look = mix(d.shade ^ c.id * K, two(m00, m01));
    d.shade = look = mix(look, two(m10, m11));
    d.hash = mix(look, two(m02, m12));
    drawCount++;
    return true;
  }

  private static long two(float a, float b) {
    return (long) Float.floatToRawIntBits(a) << 32 | Float.floatToRawIntBits(b) & 0xFFFFFFFFL;
  }

  /** Works a command's corners out, {@code (dx, dy)} pixels away from where it is. */
  private void corners(Draw d, float dx, float dy) {
    float[] xy = d.command.xy(), uv = d.command.uv();
    int n = xy.length / 2;
    reserve(n, (n - 2) * 3);
    int base = vertexCount;
    for (int i = 0, o = base; i < n; i++, o++) {
      float px = xy[i * 2], py = xy[i * 2 + 1];
      x[o] = d.m00 * px + d.m01 * py + dx;
      y[o] = d.m10 * px + d.m11 * py + dy;
      u[o] = uv[i * 2];
      v[o] = uv[i * 2 + 1];
    }
    vertexCount += n;
    d.firstIndex = indexCount;
    for (int i = 0; i + 2 < n; i++) {
      indices[indexCount++] = base + i;
      indices[indexCount++] = base + i + 1;
      indices[indexCount++] = base + i + 2;
    }
    d.indexCount = indexCount - d.firstIndex;
  }

  /** {@link #paste} of a command, known by what it is rather than by its corners. */
  private void pasteCommand(Draw d) {
    // its place to a 256th of a pixel, as the corners are drawn to
    int qx = (int) Math.rint(d.m02 * 256.0), qy = (int) Math.rint(d.m12 * 256.0);
    int px = qx >> 8, py = qy >> 8;
    float ex = Math.abs(d.m00) * d.command.halfX + Math.abs(d.m01) * d.command.halfY;
    float ey = Math.abs(d.m10) * d.command.halfX + Math.abs(d.m11) * d.command.halfY;
    if (4.0 * ex * ey > Math.max(LARGEST, target.width * target.height / 2)) return;
    long key = mix(d.shade, (qx & 255) << 8 | qy & 255);
    if (key == 0) key = 1;
    int at = slot(key);
    if (keys[at] == 0) {
      missed++;
      keys[at] = key;
      if (++kept > MOST) forget();
      else if (kept * 2 > keys.length) grow();
      return;
    }
    SoftSprite s = sprites[at];
    if (s == null) {
      made++;
      float fx = (qx & 255) / 256f, fy = (qy & 255) / 256f;
      float mx = d.m00 * d.command.midX + d.m01 * d.command.midY + fx;
      float my = d.m10 * d.command.midX + d.m11 * d.command.midY + fy;
      int left = (int) Math.floor(mx - ex), top = (int) Math.floor(my - ey);
      corners(d, fx, fy);
      s =
          rasters[0].sprite(
              this,
              d,
              left,
              top,
              (int) Math.ceil(mx + ex) + 1 - left,
              (int) Math.ceil(my + ey) + 1 - top);
      if (s == null) {
        s = NONE;
      } else {
        s.dx = left;
        s.dy = top;
      }
      sprites[at] = s;
      keptPixels += s.pixels.length;
      if (keptPixels > KEPT) forget();
    }
    if (s == NONE) return;
    pasted++;
    d.sprite = s;
    d.spriteX = px + s.dx;
    d.spriteY = py + s.dy;
  }

  private void close(int lastIndex) {
    Draw d = draws[drawCount++];
    d.indexCount = lastIndex - d.firstIndex;
    indexCount = lastIndex;
  }

  // -------------------------------------------------------------------------------------- drawing

  private void raster(SoftFrame to, SoftFrame under) {
    long start = System.nanoTime();
    int tx = to.tilesX, ty = to.tilesY;
    int tiles = tx * ty;
    if (tileHash.length < tiles) {
      tileHash = new long[tiles];
      dirty = new boolean[tiles];
    }
    if (under != null) System.arraycopy(under.drawn, 0, tileHash, 0, tiles);
    else Arrays.fill(tileHash, 0, tiles, K);
    int s = SoftFrame.TILE;
    for (int i = 0; i < drawCount; i++) {
      Draw d = draws[i];
      int c0 = d.x0 >> s, c1 = (d.x1 - 1) >> s;
      for (int r = d.y0 >> s, r1 = (d.y1 - 1) >> s; r <= r1; r++) {
        for (int c = r * tx + c0, e = r * tx + c1; c <= e; c++) {
          tileHash[c] = mix(tileHash[c], d.hash);
        }
      }
    }
    int count = 0;
    for (int i = 0; i < tiles; i++) {
      boolean changed = tileHash[i] != to.drawn[i];
      dirty[i] = changed;
      if (changed) {
        count++;
        to.drawn[i] = tileHash[i];
      }
    }
    hashNanos += System.nanoTime() - start;
    if (under == null) groundTiles += count;
    if (under != null) {
      tilesDrawn += count;
      tilesSeen += tiles;
    }
    if (count > 0) {
      for (int i = 0; i < drawCount; i++) {
        Draw d = draws[i];
        d.dirty = touches(d, tx);
        d.sprite = null;
        if (!d.dirty) continue;
        if (d.command == null) {
          if (!exact) paste(d);
        } else {
          if (!exact) pasteCommand(d);
          if (d.sprite == null) corners(d, d.m02, d.m12);
        }
      }
      int bands = Math.min(rasters.length, ty);
      if (bands == 1) {
        band(0, 0, ty, to, under);
      } else {
        // bands of rows of tiles with about as many to draw each
        java.util.concurrent.Future<?>[] running = new java.util.concurrent.Future<?>[bands];
        int row = 0, done = 0;
        for (int b = 0; b < bands; b++) {
          int first = row;
          int want = (int) ((long) count * (b + 1) / bands);
          while (row < ty && (b == bands - 1 || done < want)) {
            for (int c = row * tx; c < (row + 1) * tx; c++) if (dirty[c]) done++;
            row++;
          }
          int last = row, at = b;
          if (first == last) continue;
          if (b == bands - 1) band(at, first, last, to, under);
          else running[b] = pool.submit(() -> band(at, first, last, to, under));
        }
        for (java.util.concurrent.Future<?> f : running) {
          if (f == null) continue;
          try {
            f.get();
          } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e);
          }
        }
      }
    }
    long took = System.nanoTime() - start;
    rasterNanos += took;
    if (under == null) groundNanos += took;
  }

  // -------------------------------------------------------------------------------------- sprites

  /** Pixels of sprites kept before all are let go. */
  private static final long KEPT = 48L << 20;

  /** Draws remembered, those never seen again among them, before all are let go. */
  private static final int MOST = 1 << 18;

  /** The largest sprite kept, or half the frame where that is more. */
  private static final int LARGEST = 1 << 16;

  private static final SoftSprite NONE = new SoftSprite(0, 0);

  private long[] keys = new long[1 << 14];
  private SoftSprite[] sprites = new SoftSprite[1 << 14];
  private int kept;
  private long keptPixels;

  /** Sprites pasted, made and not had, for the bench. */
  public long pasted, made, missed;

  /**
   * Finds the draw's finished pixels, of which only its whole pixel matters. One seen for the
   * second time is made then: what never comes back, as a spinning particle, is drawn as it is.
   */
  private void paste(Draw d) {
    int[] idx = indices;
    int first = idx[d.firstIndex];
    int last = first;
    for (int i = d.firstIndex, e = d.firstIndex + d.indexCount; i < e; i++) {
      if (idx[i] < first) first = idx[i];
      if (idx[i] > last) last = idx[i];
    }
    float minX = x[first], minY = y[first], maxX = minX, maxY = minY;
    for (int i = first + 1; i <= last; i++) {
      minX = Math.min(minX, x[i]);
      maxX = Math.max(maxX, x[i]);
      minY = Math.min(minY, y[i]);
      maxY = Math.max(maxY, y[i]);
    }
    int px = (int) Math.floor(minX), py = (int) Math.floor(minY);
    int w = (int) Math.ceil(maxX) + 1 - px, h = (int) Math.ceil(maxY) + 1 - py;
    if ((long) w * h > Math.max(LARGEST, target.width * target.height / 2)) return;
    long key = d.shade;
    for (int i = first; i <= last; i++) {
      key =
          mix(
              key,
              (long) Math.rint((x[i] - px) * 256.0) << 32
                  | (long) Math.rint((y[i] - py) * 256.0) & 0xFFFFFFFFL);
      key =
          mix(
              key,
              (long) Float.floatToRawIntBits(u[i]) << 32
                  | Float.floatToRawIntBits(v[i]) & 0xFFFFFFFFL);
    }
    if (key == 0) key = 1;
    int at = slot(key);
    if (keys[at] == 0) {
      missed++;
      keys[at] = key;
      if (++kept > MOST) forget();
      else if (kept * 2 > keys.length) grow();
      return;
    }
    SoftSprite s = sprites[at];
    if (s == null) {
      made++;
      s = rasters[0].sprite(this, d, px, py, w, h);
      if (s == null) s = NONE;
      sprites[at] = s;
      keptPixels += s.pixels.length;
      if (keptPixels > KEPT) forget();
    }
    if (s == NONE) return;
    pasted++;
    d.sprite = s;
    d.spriteX = px;
    d.spriteY = py;
  }

  private void forget() {
    Arrays.fill(keys, 0);
    Arrays.fill(sprites, null);
    kept = 0;
    keptPixels = 0;
  }

  private int slot(long key) {
    int mask = keys.length - 1;
    int at = (int) (key >>> 32) & mask;
    while (keys[at] != 0 && keys[at] != key) at = at + 1 & mask;
    return at;
  }

  private void grow() {
    long[] k = keys;
    SoftSprite[] s = sprites;
    keys = new long[k.length * 2];
    sprites = new SoftSprite[k.length * 2];
    for (int i = 0; i < k.length; i++) {
      if (k[i] == 0) continue;
      int at = slot(k[i]);
      keys[at] = k[i];
      sprites[at] = s[i];
    }
  }

  /** Objects are placed to a part of a pixel ({@link #PLACES}). */
  @Override
  void place(com.badlogic.gdx.math.Affine2 t) {
    if (exact || !grounded || places == 0) return;
    float[] m = getProjectionMatrix().val;
    float ax = m[Matrix4.M00] * target.width / 2f, ay = m[Matrix4.M11] * target.height / 2f;
    float px = t.m02 * ax, py = t.m12 * ay;
    float cx = (m[Matrix4.M03] + 1f) * target.width / 2f;
    float cy = (m[Matrix4.M13] + 1f) * target.height / 2f;
    t.m02 = ((float) Math.rint((px + cx) * places) / places - cx) / ax;
    t.m12 = ((float) Math.rint((py + cy) * places) / places - cy) / ay;
  }

  private boolean touches(Draw d, int tx) {
    int s = SoftFrame.TILE;
    for (int r = d.y0 >> s, r1 = (d.y1 - 1) >> s; r <= r1; r++) {
      for (int c = r * tx + (d.x0 >> s), e = r * tx + ((d.x1 - 1) >> s); c <= e; c++) {
        if (dirty[c]) return true;
      }
    }
    return false;
  }

  private void band(int worker, int firstRow, int lastRow, SoftFrame to, SoftFrame under) {
    SoftRaster raster = rasters[worker];
    raster.target(to, dirty, firstRow, lastRow);
    raster.base(under, CLEAR);
    for (int i = 0; i < drawCount; i++) if (draws[i].dirty) raster.draw(this, draws[i]);
  }

  @Override
  public ShaderProgram getShader() {
    return null;
  }

  @Override
  public void dispose() {
    if (pool != null) pool.shutdown();
    super.dispose();
  }
}
