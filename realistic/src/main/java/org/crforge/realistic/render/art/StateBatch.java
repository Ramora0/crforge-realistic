/*
 * crforge-realistic - the game's own look for crforge's battle simulator
 * SPDX-License-Identifier: Apache-2.0
 */

package org.crforge.realistic.render.art;

import com.badlogic.gdx.graphics.Color;
import com.badlogic.gdx.graphics.GL20;
import com.badlogic.gdx.graphics.Texture;
import com.badlogic.gdx.graphics.g2d.PolygonSpriteBatch;
import com.badlogic.gdx.graphics.glutils.ShaderProgram;
import com.badlogic.gdx.math.Matrix4;

/**
 * A batch whose draws each carry their own shading: the kind, the added colour, the grey and the
 * blending are fields read by every draw rather than shader uniforms and GL state that end a draw
 * call. {@link UberBatch} draws them with OpenGL, {@link SoftBatch} without any. The plain batch,
 * which the phone's draw lists record ({@code DrawRecorder}), is not one of these.
 *
 * <p>Inside {@link #beginFrame} and {@link #endFrame}, {@link #end} does not draw either: whoever
 * draws by other means in between, or changes the frame buffer, calls {@link #sync} first. Outside
 * of a frame it is an ordinary batch.
 */
public abstract class StateBatch extends PolygonSpriteBatch {

  /** Shadings: the colour transform's, the HUD's (clamped, greyed), a silhouette, a shadow mask. */
  static final int KIND_ART = 0;

  static final int KIND_HUD = 1;
  static final int KIND_SILHOUETTE = 2;
  static final int KIND_MASK = 3;

  static final int BLEND_NORMAL = 0;
  static final int BLEND_SCREEN = 1;
  static final int BLEND_MULTIPLY = 2;

  protected int kind = KIND_ART;
  protected int blend = BLEND_NORMAL;

  /** Whether the alpha is kept; not: additive, which premultiplied is an alpha of 0. */
  protected boolean alphaKept = true;

  /** Whether the shaded colour is straight alpha (the fonts), to be multiplied by it. */
  protected boolean straight;

  protected float addR, addG, addB, gray;

  private boolean drawing;
  private boolean frame;
  private int src = GL20.GL_ONE;
  private int dst = GL20.GL_ONE_MINUS_SRC_ALPHA;

  protected StateBatch() {
    super(1, 1, null);
  }

  /** Draws what is batched. */
  protected abstract void submit();

  /** {@link #beginFrame} on such a batch; nothing on a plain one. */
  public static void beginFrame(PolygonSpriteBatch batch) {
    if (batch instanceof StateBatch u) u.beginFrame();
  }

  /** {@link #endFrame} on such a batch; nothing on a plain one. */
  public static void endFrame(PolygonSpriteBatch batch) {
    if (batch instanceof StateBatch u) u.endFrame();
  }

  /** {@link #sync} on such a batch; nothing on a plain one, which holds nothing between draws. */
  public static void sync(PolygonSpriteBatch batch) {
    if (batch instanceof StateBatch u) u.sync();
  }

  /** From now on {@link #end} keeps what is batched, until {@link #sync} or {@link #endFrame}. */
  public void beginFrame() {
    frame = true;
  }

  public void endFrame() {
    submit();
    frame = false;
  }

  /** Draws what is batched now: before anything else draws, or the frame buffer changes. */
  public void sync() {
    submit();
  }

  /**
   * What was drawn so far this frame is the ground everything else stands on, the same from frame
   * to frame more often than not: a batch may keep it.
   */
  public void endGround() {}

  /**
   * Draws a command's triangle strip at {@code m} in a premultiplied colour, if the batch works its
   * corners out itself; false when they are to be given to {@link #draw}.
   */
  boolean shape(
      com.badlogic.gdx.graphics.Texture texture,
      ScScene.Command c,
      com.badlogic.gdx.math.Affine2 m,
      float color) {
    return false;
  }

  /** An object is about to be drawn at that place: a batch may move it by a fraction of a pixel. */
  void place(com.badlogic.gdx.math.Affine2 transform) {}

  // ------------------------------------------------------------------------------ draw state

  void kind(int kind) {
    this.kind = kind;
  }

  void add(float r, float g, float b) {
    addR = r;
    addG = g;
    addB = b;
  }

  void gray(float amount) {
    gray = amount;
  }

  @Override
  public void begin() {
    if (drawing) throw new IllegalStateException("end must be called before begin");
    drawing = true;
  }

  @Override
  public void end() {
    if (!drawing) throw new IllegalStateException("begin must be called before end");
    drawing = false;
    if (!frame) submit();
  }

  @Override
  public boolean isDrawing() {
    return drawing;
  }

  @Override
  public void flush() {
    submit();
  }

  @Override
  public void setBlendFunction(int srcFunc, int dstFunc) {
    setBlendFunctionSeparate(srcFunc, dstFunc, srcFunc, dstFunc);
  }

  @Override
  public void setBlendFunctionSeparate(int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
    src = srcColor;
    dst = dstColor;
    blend = BLEND_NORMAL;
    alphaKept = true;
    straight = false;
    if (srcColor == GL20.GL_ONE && dstColor == GL20.GL_ONE) alphaKept = false;
    else if (srcColor == GL20.GL_SRC_ALPHA && dstColor == GL20.GL_ONE_MINUS_SRC_ALPHA) {
      straight = true;
    } else if (srcColor == GL20.GL_ONE && dstColor == GL20.GL_ONE_MINUS_SRC_COLOR) {
      blend = BLEND_SCREEN;
    } else if (srcColor == GL20.GL_DST_COLOR && dstColor == GL20.GL_ONE_MINUS_SRC_ALPHA) {
      blend = BLEND_MULTIPLY;
    } else if (srcColor != GL20.GL_ONE || dstColor != GL20.GL_ONE_MINUS_SRC_ALPHA) {
      throw new IllegalArgumentException("blending " + srcColor + ", " + dstColor);
    }
  }

  @Override
  public int getBlendSrcFunc() {
    return src;
  }

  @Override
  public int getBlendDstFunc() {
    return dst;
  }

  @Override
  public int getBlendSrcFuncAlpha() {
    return src;
  }

  @Override
  public int getBlendDstFuncAlpha() {
    return dst;
  }

  @Override
  public void setProjectionMatrix(Matrix4 projection) {
    if (!same(getProjectionMatrix(), projection)) matrixChanging();
    getProjectionMatrix().set(projection);
  }

  @Override
  public void setTransformMatrix(Matrix4 transform) {
    if (!same(getTransformMatrix(), transform)) matrixChanging();
    getTransformMatrix().set(transform);
  }

  /** The projection or the transform is about to change. */
  protected void matrixChanging() {
    submit();
  }

  private static boolean same(Matrix4 a, Matrix4 b) {
    return java.util.Arrays.equals(a.val, b.val);
  }

  /** The shadings are kinds of one shader here: there is no other to set. */
  @Override
  public void setShader(ShaderProgram shader) {
    if (shader != null) throw new UnsupportedOperationException("a state batch has one shader");
  }

  @Override
  public void disableBlending() {
    throw new UnsupportedOperationException("a state batch blends");
  }

  @Override
  public void enableBlending() {}

  @Override
  public boolean isBlendingEnabled() {
    return true;
  }

  /** What the shapes of the inherited methods that nothing here uses would need. */
  @Override
  public void draw(Texture texture, float x, float y, float width, float height) {
    float c = Color.WHITE_FLOAT_BITS;
    float[] q = {
      x, y, c, 0, 1, x, y + height, c, 0, 0, x + width, y + height, c, 1, 0, x + width, y, c, 1, 1
    };
    draw(texture, q, 0, 20);
  }
}
