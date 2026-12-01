/*
 * crforge-realistic - the game's own look for crforge's battle simulator
 * SPDX-License-Identifier: Apache-2.0
 */

package org.crforge.realistic.render.art;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Mesh;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.VertexAttribute;
import com.badlogic.gdx.graphics.VertexAttributes;
import com.badlogic.gdx.graphics.g2d.PolygonSpriteBatch;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Matrix4;

/**
 * The renderer's batch with everything that used to end a draw call carried by the vertices
 * instead: the texture (one of {@value #UNITS} bound at once), the added colour, the grey, the
 * shading ({@link #kind}) and the blending, so a frame of hundreds of draw calls becomes a handful.
 * The sums are those of the shaders it stands in for ({@link ScDrawer}'s, {@link EffectDrawer}'s
 * and {@link HudArt}'s), over the same textures, so the picture is the same.
 *
 * <p>Blending is premultiplied ({@code ONE, ONE_MINUS_SRC_ALPHA}) for all that can be said in it:
 * additive is an alpha of 0 ({@code s + d}), straight alpha is multiplied in the shader. Screen and
 * multiply, which cannot, are real blend states and end the draw call.
 */
public final class UberBatch extends StateBatch {

  /**
   * {@code -Dcrforge.batch}: {@code uber}, {@code plain} to compare with, or {@code soft} (no GPU).
   */
  public static final String PROPERTY = "crforge.batch";

  /** Textures a draw call can read (OpenGL's least, and Apple's most). */
  static final int UNITS = 16;

  private static final int VERTEX_FLOATS = 10;
  private static final int MAX_VERTICES = 32000;
  private static final int MAX_INDICES = 96000;

  private static final String VERTEX =
      """
      #version 120
      attribute vec4 a_position;
      attribute vec4 a_color;
      attribute vec2 a_texCoord0;
      attribute vec4 a_add;
      attribute vec4 a_mode;
      uniform mat4 u_projTrans;
      varying vec4 v_color;
      varying vec2 v_texCoords;
      varying vec4 v_add;
      varying vec4 v_mode;
      void main() {
        v_color = a_color;
        v_color.a = v_color.a * (255.0 / 254.0);
        v_texCoords = a_texCoord0;
        v_add = a_add;
        v_mode = floor(a_mode * 255.0 + 0.5);
        gl_Position = u_projTrans * a_position;
      }
      """;

  /**
   * v_add: the added colour and the grey (a mask's: its tap offset); v_mode: the texture unit, the
   * kind, whether the alpha is kept (0: additive) and whether the colour is straight alpha.
   */
  private static String fragment() {
    StringBuilder samplers = new StringBuilder();
    for (int i = 0; i < UNITS; i++)
      samplers.append("uniform sampler2D u_t").append(i).append(";\n");
    return "#version 120\n"
        + samplers
        + """
          varying vec4 v_color;
          varying vec2 v_texCoords;
          varying vec4 v_add;
          varying vec4 v_mode;
          vec4 tex(float u, vec2 p) {
          """
        + select(0, UNITS)
        + """
          }
          void main() {
            vec4 t = tex(v_mode.x, v_texCoords);
            if (v_mode.y > 2.5) {
              vec2 o = v_add.xy;
              float s = tex(v_mode.x, v_texCoords + o).r
                  + tex(v_mode.x, v_texCoords + vec2(-o.x, o.y)).r
                  + tex(v_mode.x, v_texCoords - o).r
                  + tex(v_mode.x, v_texCoords + vec2(o.x, -o.y)).r;
              gl_FragColor = v_color * min(s, 1.0);
              return;
            }
            float hud = v_mode.y > 0.5 && v_mode.y < 1.5 ? 1.0 : 0.0;
            vec4 c = v_color * (v_mode.y > 1.5 ? vec4(t.a) : t);
            c.rgb += v_add.rgb * c.a;
            if (hud > 0.5) {
              c.rgb = min(c.rgb, vec3(c.a));
              c.rgb = mix(c.rgb, vec3(dot(c.rgb, vec3(0.299, 0.587, 0.114))), v_add.a);
            }
            if (v_mode.w > 0.5) c.rgb *= c.a;
            gl_FragColor = vec4(c.rgb, c.a * v_mode.z);
          }
          """;
  }

  /** The unit's lookup as a binary search over units {@code [from, to)}. */
  private static String select(int from, int to) {
    if (to - from == 1) return "return texture2D(u_t" + from + ", p);\n";
    int mid = (from + to) / 2;
    return "if (u < "
        + (mid - 0.5f)
        + ") {\n"
        + select(from, mid)
        + "} else {\n"
        + select(mid, to)
        + "}\n";
  }

  private final ShaderProgram uber;
  private final Mesh stream;
  private final float[] vertices = new float[MAX_VERTICES * VERTEX_FLOATS];
  private final short[] indices = new short[MAX_INDICES];
  private int vertexCount;
  private int indexCount;
  private final Texture[] slots = new Texture[UNITS];
  private int slotCount;
  private int lastSlot;
  private final Matrix4 combined = new Matrix4();

  /** The blending of what is batched. */
  private int group = BLEND_NORMAL;

  /** Draw calls made, and why each was: for the bench. */
  public long drawCalls;

  public long fullTextures, blendChanges, matrixChanges, syncs;
  public long verticesDrawn;
  public long submitNanos;

  public UberBatch() {
    ShaderProgram.pedantic = false;
    uber = new ShaderProgram(VERTEX, fragment());
    if (!uber.isCompiled()) throw new IllegalStateException("uber shader: " + uber.getLog());
    stream =
        new Mesh(
            Mesh.VertexDataType.VertexBufferObject,
            false,
            MAX_VERTICES,
            MAX_INDICES,
            new VertexAttribute(VertexAttributes.Usage.Position, 2, "a_position"),
            new VertexAttribute(VertexAttributes.Usage.ColorPacked, 4, "a_color"),
            new VertexAttribute(VertexAttributes.Usage.TextureCoordinates, 2, "a_texCoord0"),
            new VertexAttribute(VertexAttributes.Usage.Generic, 4, "a_add"),
            new VertexAttribute(
                VertexAttributes.Usage.Generic, 4, GL20.GL_UNSIGNED_BYTE, true, "a_mode"));
    uber.bind();
    for (int i = 0; i < UNITS; i++) uber.setUniformi("u_t" + i, i);
  }

  /** The renderer's batch: this one, or the plain or the software one the property asks for. */
  public static PolygonSpriteBatch create() {
    return switch (System.getProperty(PROPERTY, "uber")) {
      case "plain" -> new PolygonSpriteBatch(8000);
      case "soft" -> new SoftBatch();
      default -> new UberBatch();
    };
  }

  @Override
  public void sync() {
    if (indexCount > 0) syncs++;
    submit();
  }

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
    room(n, trianglesCount);
    int slot = slot(texture);
    int base = vertexCount;
    short[] idx = indices;
    int o = indexCount;
    for (int i = trianglesOffset, e = trianglesOffset + trianglesCount; i < e; i++) {
      idx[o++] = (short) (polygonTriangles[i] + base);
    }
    indexCount = o;
    copy(polygon, verticesOffset, n, slot);
  }

  /** Quads of four 5-float vertices each: glyphs. */
  @Override
  public void draw(Texture texture, float[] spriteVertices, int offset, int count) {
    int quads = count / 20;
    for (int done = 0; done < quads; ) {
      int some = Math.min(quads - done, MAX_VERTICES / 4);
      room(some * 4, some * 6);
      int slot = slot(texture);
      int o = indexCount;
      for (int q = 0; q < some; q++) {
        int v = vertexCount + q * 4;
        indices[o++] = (short) v;
        indices[o++] = (short) (v + 1);
        indices[o++] = (short) (v + 2);
        indices[o++] = (short) (v + 2);
        indices[o++] = (short) (v + 3);
        indices[o++] = (short) v;
      }
      indexCount = o;
      copy(spriteVertices, offset + done * 20, some * 4, slot);
      done += some;
    }
  }

  private void copy(float[] from, int offset, int n, int slot) {
    float[] to = vertices;
    int o = vertexCount * VERTEX_FLOATS;
    float mode =
        Float.intBitsToFloat(
            slot
                | kind << 8
                | (kind == KIND_MASK || alphaKept ? 1 << 16 : 0)
                | (straight ? 1 << 24 : 0));
    float r = addR, g = addG, b = addB, y = gray;
    for (int i = 0, f = offset; i < n; i++, f += 5, o += VERTEX_FLOATS) {
      to[o] = from[f];
      to[o + 1] = from[f + 1];
      to[o + 2] = from[f + 2];
      to[o + 3] = from[f + 3];
      to[o + 4] = from[f + 4];
      to[o + 5] = r;
      to[o + 6] = g;
      to[o + 7] = b;
      to[o + 8] = y;
      to[o + 9] = mode;
    }
    vertexCount += n;
  }

  /**
   * Readies the next draw: the blend state changes here, so one undone in between costs nothing.
   */
  private void room(int moreVertices, int moreIndices) {
    if (blend != group) {
      if (indexCount > 0) {
        blendChanges++;
        submit();
      }
      group = blend;
    }
    if (vertexCount + moreVertices > MAX_VERTICES || indexCount + moreIndices > MAX_INDICES) {
      submit();
    }
  }

  /** The texture's unit in this draw call, starting another when every unit is taken. */
  private int slot(Texture texture) {
    if (slotCount > 0 && slots[lastSlot] == texture) return lastSlot;
    for (int i = 0; i < slotCount; i++) if (slots[i] == texture) return lastSlot = i;
    if (slotCount == UNITS) {
      fullTextures++;
      submit();
    }
    slots[slotCount] = texture;
    return lastSlot = slotCount++;
  }

  @Override
  protected void matrixChanging() {
    if (indexCount > 0) matrixChanges++;
    submit();
  }

  @Override
  protected void submit() {
    if (indexCount > 0) {
      long start = System.nanoTime();
      GL20 gl = Gdx.gl;
      gl.glDepthMask(false);
      gl.glEnable(GL20.GL_BLEND);
      switch (group) {
        case BLEND_SCREEN -> gl.glBlendFunc(GL20.GL_ONE, GL20.GL_ONE_MINUS_SRC_COLOR);
        case BLEND_MULTIPLY -> gl.glBlendFunc(GL20.GL_DST_COLOR, GL20.GL_ONE_MINUS_SRC_ALPHA);
        default -> gl.glBlendFunc(GL20.GL_ONE, GL20.GL_ONE_MINUS_SRC_ALPHA);
      }
      for (int i = slotCount - 1; i >= 0; i--) slots[i].bind(i);
      uber.bind();
      uber.setUniformMatrix(
          "u_projTrans", combined.set(getProjectionMatrix()).mul(getTransformMatrix()));
      stream.setVertices(vertices, 0, vertexCount * VERTEX_FLOATS);
      stream.setIndices(indices, 0, indexCount);
      stream.render(uber, GL20.GL_TRIANGLES, 0, indexCount);
      gl.glDepthMask(true);
      drawCalls++;
      verticesDrawn += vertexCount;
      vertexCount = indexCount = 0;
      submitNanos += System.nanoTime() - start;
    }
    java.util.Arrays.fill(slots, 0, slotCount, null);
    slotCount = lastSlot = 0;
  }

  @Override
  public ShaderProgram getShader() {
    return uber;
  }

  @Override
  public void dispose() {
    stream.dispose();
    uber.dispose();
    super.dispose();
  }
}
