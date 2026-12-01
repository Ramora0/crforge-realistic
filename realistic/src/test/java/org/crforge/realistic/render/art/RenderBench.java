/*
 * crforge-realistic - the game's own look for crforge's battle simulator
 * SPDX-License-Identifier: Apache-2.0
 */

package org.crforge.realistic.render.art;

import com.badlogic.gdx.ApplicationAdapter;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3Application;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3ApplicationConfiguration;
import com.badlogic.gdx.backends.lwjgl3.Lwjgl3NativesLoader;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.graphics.PixmapIO;
import com.badlogic.gdx.graphics.profiling.GLProfiler;
import com.badlogic.gdx.utils.BufferUtils;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.crforge.core.battle.data.GameTables;
import org.crforge.realistic.bridge.DataSelection;
import org.crforge.realistic.bridge.ReplayFile;
import org.lwjgl.glfw.GLFW;

/**
 * The picture's cost, and its proof: a replay drawn as {@link CinematicRecorder} draws it. {@code
 * time} takes a batch alone, state to pixels, by stage; {@code parity} draws two batches in step
 * and compares every frame's pixels; {@code empty} times a frame of nothing. {@code cpu} draws
 * without a GPU ({@link SoftBatch}), a window or a display, and {@code cpu diff} compares its fast
 * picture with its exact one.
 *
 * <p>{@code ./gradlew :realistic:renderBench -Pcrforge.assetSource=cdn --args="OUT_DIR [parity]
 * [time] [empty] [cpu [diff]] [--replay=FILE] [--size=WxH,...] [--frames=N] [--from=SECONDS]
 * [--fps=N] [--batch=plain,uber,soft]"}, with {@code -Pcrforge.softQuality=fast|exact} and {@code
 * -Pcrforge.softThreads=N}. Needs the art cache; all but {@code cpu} a display (a hidden window,
 * without a Dock icon). The images it writes are the game's art: never commit them.
 */
public final class RenderBench extends ApplicationAdapter {

  private static final int WARM = 400;
  private static final int COUNTED = 200;

  private final Path out;
  private final List<String> what;
  private final Path replay;
  private final List<int[]> sizes;
  private final List<String> batches;
  private final int frames;
  private final float from;
  private final int fps;
  private ReplayFile file;
  private GameTables tables;

  private RenderBench(
      Path out,
      List<String> what,
      Path replay,
      List<int[]> sizes,
      List<String> batches,
      int frames,
      float from,
      int fps) {
    this.out = out;
    this.what = what;
    this.replay = replay;
    this.sizes = sizes;
    this.batches = batches;
    this.frames = frames;
    this.from = from;
    this.fps = fps;
  }

  public static void main(String[] args) throws IOException {
    System.setProperty("java.awt.headless", "true");
    Path replay = Paths.get("crforge/examples/replays/ladder.json");
    List<int[]> sizes = new ArrayList<>();
    List<String> batches = List.of("plain", "uber");
    int frames = 1200, fps = 60;
    float from = 60;
    List<String> words = new ArrayList<>();
    String sizeList = "1080x2340,270x585";
    for (String a : args) {
      if (a.startsWith("--replay=")) replay = Paths.get(a.substring(9));
      else if (a.startsWith("--size=")) sizeList = a.substring(7);
      else if (a.startsWith("--frames=")) frames = Integer.parseInt(a.substring(9));
      else if (a.startsWith("--from=")) from = Float.parseFloat(a.substring(7));
      else if (a.startsWith("--fps=")) fps = Integer.parseInt(a.substring(6));
      else if (a.startsWith("--batch=")) batches = Arrays.asList(a.substring(8).split(","));
      else words.add(a);
    }
    for (String s : sizeList.split(",")) {
      String[] wh = s.split("x");
      sizes.add(new int[] {Integer.parseInt(wh[0]), Integer.parseInt(wh[1])});
    }
    Path out = Paths.get(words.isEmpty() ? "build/render-bench" : words.remove(0));
    Files.createDirectories(out);
    if (words.isEmpty()) words = List.of("parity", "time");
    RenderBench bench = new RenderBench(out, words, replay, sizes, batches, frames, from, fps);
    if (words.contains("cpu")) {
      // no window, no display, no OpenGL
      SoftGl.start();
      bench.load();
      for (int[] size : sizes) {
        if (words.contains("diff"))
          for (int places : new int[] {0, 16, 8, 4}) bench.diff(places, size[0], size[1]);
        else bench.cpu(size[0], size[1]);
      }
      return;
    }
    Lwjgl3NativesLoader.load();
    // no menu bar is what keeps GLFW from making this a Dock application on macOS
    GLFW.glfwInitHint(GLFW.GLFW_COCOA_MENUBAR, GLFW.GLFW_FALSE);
    Lwjgl3ApplicationConfiguration config = new Lwjgl3ApplicationConfiguration();
    config.setTitle("render bench");
    config.setWindowedMode(320, 240);
    config.setWindowPosition(0, 0);
    config.setInitialVisible(false);
    config.useVsync(false);
    new Lwjgl3Application(bench, config);
  }

  @Override
  public void create() {
    try {
      load();
      if (batches.contains("soft")) SoftGl.watch();
      System.out.println(
          "GL "
              + Gdx.gl.glGetString(GL20.GL_VERSION)
              + " | "
              + Gdx.gl.glGetString(GL20.GL_RENDERER)
              + " | dual source: "
              + Gdx.graphics.supportsExtension("GL_ARB_blend_func_extended"));
      for (int[] size : sizes) {
        if (what.contains("empty")) empty(size[0], size[1]);
        if (what.contains("parity")) parity(size[0], size[1]);
        if (what.contains("time")) for (String b : batches) time(b, size[0], size[1]);
      }
    } catch (Throwable t) {
      t.printStackTrace();
    } finally {
      Gdx.app.exit();
    }
  }

  private void load() throws IOException {
    Path built = Paths.get(System.getProperty("crforge.gameTables"));
    tables = GameTables.load(built);
    file = ReplayFile.read(replay, tables);
    // a replay of another data version is played on that version's tables, as the launcher does
    for (String v : DataSelection.versions(built.getParent())) {
      if (file.playable()) break;
      tables = GameTables.load(built.resolveSibling(v));
      file = ReplayFile.read(replay, tables);
    }
    if (!file.playable()) {
      throw new IllegalStateException(
          "the replay cannot be played: " + String.join("; ", file.describe()));
    }
  }

  private CinematicRecorder open(String batch, int w, int h) {
    System.setProperty(UberBatch.PROPERTY, batch);
    CinematicRecorder r =
        new CinematicRecorder(
            file,
            tables,
            new CinematicRecorder.Settings(
                out.resolve("none.mp4"), w, h, fps, from, 600, 0, false));
    r.setUp();
    return r;
  }

  private static void draw(CinematicRecorder r, float alpha, ByteBuffer into, int w, int h) {
    if (r.frame() != null) {
      r.drawScene(alpha);
      into.clear();
      return;
    }
    r.target().begin();
    r.drawScene(alpha);
    if (into != null) {
      into.clear();
      Gdx.gl.glPixelStorei(GL20.GL_PACK_ALIGNMENT, 1);
      Gdx.gl.glReadPixels(0, 0, w, h, GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE, into);
    }
    r.target().end();
  }

  private void parity(int w, int h) {
    CinematicRecorder a = open(batches.get(0), w, h);
    CinematicRecorder b = open(batches.get(1), w, h);
    if (b.frame() != null) a.models(false);
    ByteBuffer pa = BufferUtils.newByteBuffer(w * h * 4);
    ByteBuffer pb = BufferUtils.newByteBuffer(w * h * 4);
    byte[] ba = new byte[w * h * 4];
    byte[] bb = new byte[w * h * 4];
    int perTick = Math.max(1, fps / 20);
    long[] histogram = new long[256];
    int worst = -1;
    long worstOver = -1;
    int framesOver = 0;
    int farthest = -1;
    long far = 0;
    String where = "";
    byte[] farA = null, farB = null;
    int n = 0;
    for (; n < frames; n++) {
      int sub = n % perTick;
      if (n > 0 && sub == 0 && (!a.advance() | !b.advance())) break;
      float alpha = (sub + 1f) / perTick;
      draw(a, alpha, pa, w, h);
      draw(b, alpha, pb, w, h);
      pa.get(ba);
      if (b.frame() == null) {
        pb.get(bb);
      } else {
        for (int y = 0; y < h; y++) {
          pb.asIntBuffer().put((h - 1 - y) * w, b.frame().pixels, y * w, w);
        }
        pb.get(bb);
      }
      long over = 0;
      for (int i = 0; i < ba.length; i += 4) {
        int d = 0;
        for (int c = 0; c < 3; c++)
          d = Math.max(d, Math.abs((ba[i + c] & 255) - (bb[i + c] & 255)));
        histogram[d]++;
        if (d > farthest) {
          farthest = d;
          where = "frame " + n + " at " + i / 4 % w + "," + (h - 1 - i / 4 / w);
          farA = ba.clone();
          farB = bb.clone();
        }
        if (d > 16) far++;
        if (d > 2) over++;
      }
      if (over > 0) framesOver++;
      if (over > worstOver) {
        worstOver = over;
        worst = n;
        if (over > 0) {
          write("worst_" + batches.get(0) + "_" + w + ".png", ba, w, h);
          write("worst_" + batches.get(1) + "_" + w + ".png", bb, w, h);
        }
      }
    }
    long total = Arrays.stream(histogram).sum();
    write("far_a_" + w + ".png", farA, w, h);
    write("far_b_" + w + ".png", farB, w, h);
    System.out.println(
        "  farthest: "
            + farthest
            + " in "
            + where
            + "; pixels off by more than 16: "
            + far
            + " in all");
    StringBuilder s = new StringBuilder();
    int max = 0;
    for (int d = 0; d < 256; d++) {
      if (histogram[d] == 0) continue;
      max = d;
      if (d <= 6)
        s.append(String.format(Locale.ROOT, " %d:%.5f%%", d, 100.0 * histogram[d] / total));
    }
    System.out.printf(
        Locale.ROOT,
        "PARITY %dx%d over %d frames: max difference %d, frames with any pixel off by more than 2:"
            + " %d, worst frame %d (%d pixels); by difference%s%n",
        w,
        h,
        n,
        max,
        framesOver,
        worst,
        worstOver,
        s);
    a.dispose();
    b.dispose();
  }

  private void write(String name, byte[] rgba, int w, int h) {
    Pixmap p = new Pixmap(w, h, Pixmap.Format.RGBA8888);
    ByteBuffer to = p.getPixels();
    for (int y = h - 1; y >= 0; y--) {
      for (int x = 0; x < w; x++) {
        int o = (y * w + x) * 4;
        to.put(rgba[o]).put(rgba[o + 1]).put(rgba[o + 2]).put((byte) 255);
      }
    }
    to.rewind();
    PixmapIO.writePNG(new FileHandle(out.resolve(name).toFile()), p);
    p.dispose();
  }

  /** What a frame of nothing costs: a clear, the wait for it and the read back. */
  private void empty(int w, int h) {
    com.badlogic.gdx.graphics.glutils.FrameBuffer fbo =
        new com.badlogic.gdx.graphics.glutils.FrameBuffer(Pixmap.Format.RGBA8888, w, h, false);
    ByteBuffer pixels = BufferUtils.newByteBuffer(w * h * 4);
    long finish = 0, read = 0;
    for (int n = 0; n < 600; n++) {
      fbo.begin();
      Gdx.gl.glClearColor(0.1f, 0.2f, n % 2, 1f);
      Gdx.gl.glClear(GL20.GL_COLOR_BUFFER_BIT);
      long t0 = System.nanoTime();
      Gdx.gl.glFinish();
      long t1 = System.nanoTime();
      pixels.clear();
      Gdx.gl.glReadPixels(0, 0, w, h, GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE, pixels);
      long t2 = System.nanoTime();
      fbo.end();
      if (n < 100) continue;
      finish += t1 - t0;
      read += t2 - t1;
    }
    System.out.printf(
        Locale.ROOT,
        "EMPTY %dx%d: gpu wait %.0f + readback %.0f us%n",
        w,
        h,
        finish / 500e3,
        read / 500e3);
    fbo.dispose();
  }

  /** The fast picture beside the exact one, both without a GPU. */
  private void diff(int places, int w, int h) {
    System.setProperty(SoftBatch.PLACES, "" + places);
    System.setProperty(SoftBatch.QUALITY, "exact");
    CinematicRecorder a = open("soft", w, h);
    System.setProperty(SoftBatch.QUALITY, "fast");
    CinematicRecorder b = open("soft", w, h);
    long[] over = new long[256];
    int perTick = Math.max(1, fps / 20);
    List<Long> took = new ArrayList<>();
    for (int n = 0; n < frames; n++) {
      if (n > 0 && n % perTick == 0 && (!a.advance() | !b.advance())) break;
      float alpha = (n % perTick + 1f) / perTick;
      a.drawScene(alpha);
      long t0 = System.nanoTime();
      b.drawScene(alpha);
      if (n > 300) took.add(System.nanoTime() - t0);
      int[] pa = a.frame().pixels, pb = b.frame().pixels;
      for (int i = 0; i < pa.length; i++) {
        int x = pa[i], y = pb[i];
        int d =
            Math.max(
                Math.abs((x & 255) - (y & 255)),
                Math.max(
                    Math.abs((x >> 8 & 255) - (y >> 8 & 255)),
                    Math.abs((x >> 16 & 255) - (y >> 16 & 255))));
        over[d]++;
      }
      if (n >= 600 && n < 640) {
        for (CinematicRecorder r : new CinematicRecorder[] {a, b}) {
          byte[] px = new byte[w * h * 4];
          ByteBuffer bb = ByteBuffer.wrap(px).order(java.nio.ByteOrder.LITTLE_ENDIAN);
          for (int y = h - 1; y >= 0; y--)
            bb.asIntBuffer().put((h - 1 - y) * w, r.frame().pixels, y * w, w);
          if (r == b || places == 0)
            write("m_" + (r == a ? "exact" : "p" + places) + "_" + w + "_" + n + ".png", px, w, h);
        }
      }
    }
    long total = Arrays.stream(over).sum(), o16 = 0, o48 = 0;
    for (int d = 17; d < 256; d++) o16 += over[d];
    for (int d = 49; d < 256; d++) o48 += over[d];
    took.sort(null);
    System.out.printf(
        Locale.ROOT,
        "DIFF places %d %dx%d: over 16: %.3f%%, over 48: %.4f%%; median draw %.0f us%n",
        places,
        w,
        h,
        100.0 * o16 / total,
        100.0 * o48 / total,
        took.get(took.size() / 2) / 1e3);
    a.dispose();
    b.dispose();
  }

  /** The picture without a GPU: the frames in their order, then each drawn whole. */
  private void cpu(int w, int h) {
    for (boolean whole : new boolean[] {false, true}) {
      CinematicRecorder r = open("soft", w, h);
      SoftBatch soft = (SoftBatch) r.batch();
      int perTick = Math.max(1, fps / 20);
      long read = 0, draw = 0, raster0 = 0, drawn0 = 0, seen0 = 0;
      int n = 0, timed = 0;
      long[] all = new long[frames], rasters = new long[frames];
      for (; n < WARM + frames; n++) {
        if (n == WARM) {
          raster0 = soft.rasterNanos;
          soft.groundNanos = soft.hashNanos = soft.groundTiles = 0;
          soft.pasted = soft.made = soft.missed = 0;
          drawn0 = soft.tilesDrawn;
          seen0 = soft.tilesSeen;
        }
        int sub = n % perTick;
        if (n > 0 && sub == 0) {
          boolean stepped = r.step();
          long t0 = System.nanoTime();
          if (!r.read(stepped)) break;
          if (n >= WARM) read += System.nanoTime() - t0;
        }
        if (whole) r.frame().invalidate();
        long rasterBefore = soft.rasterNanos;
        long t0 = System.nanoTime();
        r.drawScene((sub + 1f) / perTick);
        if (n >= WARM) {
          long took = System.nanoTime() - t0;
          draw += took;
          all[timed] = took;
          rasters[timed] = soft.rasterNanos - rasterBefore;
          timed++;
        }
      }
      long[] a = Arrays.copyOf(all, timed), b2 = Arrays.copyOf(rasters, timed);
      Arrays.sort(a);
      Arrays.sort(b2);
      if (timed > 0) {
        System.out.printf(
            Locale.ROOT,
            "MEDIAN %s %dx%d: draw %.0f us (%.0f fps), raster of it %.0f; 90th %.0f, 99th %.0f%n",
            whole ? "whole" : "in order",
            w,
            h,
            a[timed / 2] / 1e3,
            1e9 / a[timed / 2],
            b2[timed / 2] / 1e3,
            a[timed * 9 / 10] / 1e3,
            a[timed * 99 / 100] / 1e3);
      }
      double k = 1e3 * Math.max(1, timed);
      double raster = (soft.rasterNanos - raster0) / k;
      System.out.printf(
          Locale.ROOT,
          "CPU %s %dx%d (%d frames, %s thread(s)): read %.0f + walk %.0f + raster %.0f = %.0f us"
              + " (%.0f fps); pasted %.0f, made %.1f, new %.1f; %.0f%% of tiles drawn; ground %.0f us, %.0f tiles; hashing %.0f us%n",
          whole ? "whole" : "in order",
          w,
          h,
          timed,
          System.getProperty(SoftBatch.THREADS, "1"),
          read / k,
          draw / k - raster,
          raster,
          (read + draw) / k,
          1e6 * k / (read + draw),
          (double) soft.pasted / Math.max(1, timed),
          (double) soft.made / Math.max(1, timed),
          (double) soft.missed / Math.max(1, timed),
          100.0 * (soft.tilesDrawn - drawn0) / Math.max(1, soft.tilesSeen - seen0),
          soft.groundNanos / k,
          (double) soft.groundTiles / Math.max(1, timed),
          soft.hashNanos / k);
      if (whole) {
        byte[] px = new byte[w * h * 4];
        ByteBuffer b = ByteBuffer.wrap(px).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (int y = h - 1; y >= 0; y--)
          b.asIntBuffer().put((h - 1 - y) * w, r.frame().pixels, y * w, w);
        write("cpu_" + w + ".png", px, w, h);
      }
      r.dispose();
    }
  }

  private void time(String batch, int w, int h) {
    CinematicRecorder r = open(batch, w, h);
    ByteBuffer pixels = BufferUtils.newByteBuffer(w * h * 4);
    int perTick = Math.max(1, fps / 20);
    long[] t = new long[4];
    int n = 0;
    int timed = 0;
    int counted = 0;
    GLProfiler gl = new GLProfiler(Gdx.graphics);
    long calls = 0, draws = 0, binds = 0, shaders = 0;
    long submit0 = 0;
    long u0 = 0, u1 = 0, u2 = 0, u3 = 0, u4 = 0, u5 = 0;
    UberBatch uber = r.batch() instanceof UberBatch u ? u : null;
    for (; n < WARM + frames + COUNTED; n++) {
      int sub = n % perTick;
      if (n == WARM && uber != null) submit0 = uber.submitNanos;
      if (n == WARM + frames && uber != null) {
        System.out.printf(
            Locale.ROOT,
            "     submit %.0f us a frame%n",
            (uber.submitNanos - submit0) / 1e3 / frames);
      }
      boolean time = n >= WARM && n < WARM + frames;
      if (n == WARM + frames) {
        gl.enable();
        if (uber != null) {
          u0 = uber.drawCalls;
          u1 = uber.fullTextures;
          u2 = uber.blendChanges;
          u3 = uber.matrixChanges;
          u4 = uber.syncs;
          u5 = uber.verticesDrawn;
        }
      }
      if (n > 0 && sub == 0) {
        boolean stepped = r.step();
        long t0 = System.nanoTime();
        if (!r.read(stepped)) break;
        if (time) t[0] += System.nanoTime() - t0;
      }
      float alpha = (sub + 1f) / perTick;
      if (gl.isEnabled()) gl.reset();
      long t0 = System.nanoTime();
      r.target().begin();
      r.drawScene(alpha);
      long t1 = System.nanoTime();
      Gdx.gl.glFinish();
      long t2 = System.nanoTime();
      if (gl.isEnabled()) {
        calls += gl.getCalls();
        draws += gl.getDrawCalls();
        binds += gl.getTextureBindings();
        shaders += gl.getShaderSwitches();
        counted++;
      }
      pixels.clear();
      Gdx.gl.glPixelStorei(GL20.GL_PACK_ALIGNMENT, 1);
      Gdx.gl.glReadPixels(0, 0, w, h, GL20.GL_RGBA, GL20.GL_UNSIGNED_BYTE, pixels);
      long t3 = System.nanoTime();
      r.target().end();
      if (time) {
        t[1] += t1 - t0;
        t[2] += t2 - t1;
        t[3] += t3 - t2;
        timed++;
      }
    }
    gl.disable();
    double k = 1e3 * Math.max(1, timed);
    double sum = (t[0] + t[1] + t[2] + t[3]) / k;
    System.out.printf(
        Locale.ROOT,
        "TIME %-6s %dx%d (%d frames): read %.0f + draw %.0f + gpu %.0f + readback %.0f = %.0f us"
            + " (%.0f fps)%n",
        batch,
        w,
        h,
        timed,
        t[0] / k,
        t[1] / k,
        t[2] / k,
        t[3] / k,
        sum,
        1e6 / sum);
    if (counted > 0) {
      double c = counted;
      System.out.printf(
          Locale.ROOT,
          "     a frame: %.0f GL calls, %.1f draw calls, %.1f texture binds, %.1f shader switches%n",
          calls / c,
          draws / c,
          binds / c,
          shaders / c);
      if (uber != null) {
        System.out.printf(
            Locale.ROOT,
            "     batch: %.1f draws (ended by textures %.1f, blending %.1f, matrix %.1f, sync %.1f),"
                + " %.0f vertices%n",
            (uber.drawCalls - u0) / c,
            (uber.fullTextures - u1) / c,
            (uber.blendChanges - u2) / c,
            (uber.matrixChanges - u3) / c,
            (uber.syncs - u4) / c,
            (uber.verticesDrawn - u5) / c);
      }
    }
    r.dispose();
  }
}
