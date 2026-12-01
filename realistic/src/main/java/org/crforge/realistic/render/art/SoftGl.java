/*
 * crforge-realistic - the game's own look for crforge's battle simulator
 * SPDX-License-Identifier: Apache-2.0
 */

package org.crforge.realistic.render.art;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.Graphics;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.utils.GdxNativesLoader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/**
 * The textures of a picture drawn without a GPU. libGDX's textures and fonts reach OpenGL through
 * {@link Gdx#gl}; {@link #start} puts something there that keeps what they upload and draws
 * nothing, so they work as they are on a machine with no display and no OpenGL. {@link #watch}
 * keeps the uploads and passes every call on to the OpenGL there is (to compare the two pictures).
 */
public final class SoftGl {

  private static SoftTexture[] byHandle = new SoftTexture[256];
  private static int names;
  private static int unit;
  private static final int[] bound = new int[64];

  private SoftGl() {}

  /** The kept image of a texture. */
  static SoftTexture of(Texture texture) {
    int handle = texture.getTextureObjectHandle();
    return handle < byHandle.length ? byHandle[handle] : null;
  }

  /** libGDX without a window, a display or OpenGL. */
  public static void start() {
    if (Gdx.gl != null) return;
    GdxNativesLoader.load();
    Gdx.gl = Gdx.gl20 = proxy(null);
    Gdx.app =
        (Application)
            Proxy.newProxyInstance(
                SoftGl.class.getClassLoader(),
                new Class<?>[] {Application.class},
                (p, m, a) ->
                    switch (m.getName()) {
                      case "getType" -> Application.ApplicationType.HeadlessDesktop;
                      case "hashCode" -> System.identityHashCode(p);
                      case "equals" -> p == a[0];
                      case "error" -> {
                        System.err.println(a[0] + ": " + a[1]);
                        yield null;
                      }
                      default -> nothing(m);
                    });
    Gdx.graphics =
        (Graphics)
            Proxy.newProxyInstance(
                SoftGl.class.getClassLoader(),
                new Class<?>[] {Graphics.class},
                (p, m, a) -> m.getName().equals("supportsExtension") ? true : nothing(m));
    Gdx.files = new com.badlogic.gdx.backends.lwjgl3.Lwjgl3Files();
  }

  /** Keeps the textures uploaded from now on, to OpenGL too. */
  public static void watch() {
    Gdx.gl = Gdx.gl20 = proxy(Gdx.gl20);
  }

  private static GL20 proxy(GL20 real) {
    return (GL20)
        Proxy.newProxyInstance(
            SoftGl.class.getClassLoader(),
            new Class<?>[] {GL20.class},
            (p, m, a) -> {
              keep(m.getName(), a);
              if (real == null) return answer(m, a);
              try {
                return m.invoke(real, a);
              } catch (InvocationTargetException e) {
                throw e.getCause();
              }
            });
  }

  private static SoftTexture current() {
    int handle = bound[unit];
    if (handle >= byHandle.length) {
      byHandle = java.util.Arrays.copyOf(byHandle, Math.max(handle + 1, byHandle.length * 2));
    }
    if (byHandle[handle] == null) byHandle[handle] = new SoftTexture();
    return byHandle[handle];
  }

  private static void keep(String call, Object[] a) {
    switch (call) {
      case "glActiveTexture" -> unit = (int) a[0] - GL20.GL_TEXTURE0;
      case "glBindTexture" -> {
        if ((int) a[0] == GL20.GL_TEXTURE_2D) bound[unit] = (int) a[1];
      }
      case "glTexImage2D" -> {
        if ((int) a[0] == GL20.GL_TEXTURE_2D && a[8] != null) {
          current()
              .upload((int) a[1], (int) a[3], (int) a[4], (int) a[6], (int) a[7], (Buffer) a[8]);
        }
      }
      case "glGenerateMipmap" -> current().generateMipmaps();
      case "glTexParameteri" -> current().parameter((int) a[1], (int) a[2]);
      case "glTexParameterf" -> current().parameter((int) a[1], (int) (float) a[2]);
      case "glDeleteTexture" -> {
        int handle = (int) a[0];
        if (handle < byHandle.length) byHandle[handle] = null;
      }
      default -> {}
    }
  }

  /**
   * What OpenGL would answer: names that count up, shaders that compile, buffers that are whole.
   */
  private static Object answer(Method m, Object[] a) {
    switch (m.getName()) {
      case "glGetShaderiv", "glGetProgramiv" -> {
        int what = (int) a[1];
        boolean status = what == GL20.GL_COMPILE_STATUS || what == GL20.GL_LINK_STATUS;
        IntBuffer out = (IntBuffer) a[2];
        out.put(out.position(), status ? 1 : 0);
        return null;
      }
      case "glCheckFramebufferStatus" -> {
        return GL20.GL_FRAMEBUFFER_COMPLETE;
      }
      case "glGenTexture",
          "glGenBuffer",
          "glGenFramebuffer",
          "glGenRenderbuffer",
          "glCreateShader",
          "glCreateProgram" -> {
        return ++names;
      }
      default -> {
        return nothing(m);
      }
    }
  }

  private static Object nothing(Method m) {
    Class<?> r = m.getReturnType();
    if (r == boolean.class) return false;
    if (r == int.class) return 0;
    if (r == float.class) return 0f;
    if (r == long.class) return 0L;
    if (r == double.class) return 0.0;
    if (r == String.class) return "";
    return null;
  }

  /** An uploaded texture: RGBA8 texels (R lowest) and their mipmaps. */
  static final class SoftTexture {
    int[][] levels = {};
    int[] widths = {};
    int[] heights = {};
    boolean mipmapped;

    private void upload(int level, int w, int h, int format, int type, Buffer buffer) {
      if (level != 0) return;
      if (type != GL20.GL_UNSIGNED_BYTE) {
        throw new UnsupportedOperationException("texture type " + type);
      }
      int[] px = new int[w * h];
      ByteBuffer b = (ByteBuffer) buffer;
      int p = b.position();
      switch (format) {
        case GL20.GL_RGBA -> {
          ByteBuffer le = b.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN);
          le.position(p);
          le.asIntBuffer().get(px);
        }
        case GL20.GL_RGB -> {
          for (int i = 0; i < px.length; i++, p += 3) {
            px[i] =
                0xFF000000
                    | (b.get(p) & 255)
                    | (b.get(p + 1) & 255) << 8
                    | (b.get(p + 2) & 255) << 16;
          }
        }
        default -> throw new UnsupportedOperationException("texture format " + format);
      }
      levels = new int[][] {px};
      widths = new int[] {w};
      heights = new int[] {h};
    }

    private void parameter(int name, int value) {
      if (name == GL20.GL_TEXTURE_MIN_FILTER) {
        mipmapped = value != GL20.GL_LINEAR && value != GL20.GL_NEAREST;
      }
    }

    private void generateMipmaps() {
      int w = widths[0], h = heights[0];
      int count = 1;
      for (int s = Math.max(w, h); s > 1; s >>= 1) count++;
      int[] base = levels[0];
      levels = new int[count][];
      widths = new int[count];
      heights = new int[count];
      levels[0] = base;
      widths[0] = w;
      heights[0] = h;
      for (int l = 1; l < count; l++) {
        int pw = widths[l - 1], ph = heights[l - 1];
        int nw = Math.max(1, pw >> 1), nh = Math.max(1, ph >> 1);
        levels[l] = half(levels[l - 1], pw, ph, nw, nh);
        widths[l] = nw;
        heights[l] = nh;
      }
    }

    /**
     * The next level of one whose size is odd: each texel read bilinearly at its own centre, as
     * GPUs make it. Averaging pairs would slide the picture along by up to a texel.
     */
    private static int[] resampled(int[] from, int pw, int ph, int w, int h, int[] to) {
      for (int y = 0; y < h; y++) {
        double cy = Math.max(0, (y + 0.5) * ph / h - 0.5);
        int y0 = (int) cy;
        int fy = (int) Math.rint((cy - y0) * 256);
        int r0 = y0 * pw, r1 = Math.min(y0 + 1, ph - 1) * pw;
        for (int x = 0; x < w; x++) {
          double cx = Math.max(0, (x + 0.5) * pw / w - 0.5);
          int x0 = (int) cx;
          int x1 = Math.min(x0 + 1, pw - 1);
          int fx = (int) Math.rint((cx - x0) * 256);
          int a = from[r0 + x0], b = from[r0 + x1], c = from[r1 + x0], d = from[r1 + x1];
          if ((a | b | c | d) == 0) continue;
          to[y * w + x] = SoftRaster.mix(a, b, c, d, fx, fy);
        }
      }
      return to;
    }

    private static int[] half(int[] from, int pw, int ph, int w, int h) {
      int[] to = new int[w * h];
      if ((pw & 1 | ph & 1) != 0) return resampled(from, pw, ph, w, h, to);
      for (int y = 0; y < h; y++) {
        int r0 = Math.min(y * 2, ph - 1) * pw;
        int r1 = Math.min(y * 2 + 1, ph - 1) * pw;
        for (int x = 0; x < w; x++) {
          int x0 = Math.min(x * 2, pw - 1), x1 = Math.min(x * 2 + 1, pw - 1);
          int a = from[r0 + x0], b = from[r0 + x1], c = from[r1 + x0], d = from[r1 + x1];
          if ((a | b | c | d) == 0) continue;
          int even = (a & 0xFF00FF) + (b & 0xFF00FF) + (c & 0xFF00FF) + (d & 0xFF00FF) + 0x20002;
          int odd =
              (a >>> 8 & 0xFF00FF)
                  + (b >>> 8 & 0xFF00FF)
                  + (c >>> 8 & 0xFF00FF)
                  + (d >>> 8 & 0xFF00FF)
                  + 0x20002;
          to[y * w + x] = (even >>> 2 & 0xFF00FF) | (odd >>> 2 & 0xFF00FF) << 8;
        }
      }
      return to;
    }
  }
}
