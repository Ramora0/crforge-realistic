/*
 * crforge-realistic - the game's own look for crforge's battle simulator
 * SPDX-License-Identifier: Apache-2.0
 */

package org.crforge.realistic.render.art;

/** A picture drawn without a GPU: RGBA8 pixels (R lowest), top row first. */
public final class SoftFrame {

  /** Tiles are {@code 1 << TILE} pixels square. */
  static final int TILE = 5;

  public final int width;
  public final int height;
  public final int[] pixels;

  final int tilesX;
  final int tilesY;

  /** What each tile's pixels were drawn from, as a hash; 0: never drawn. */
  final long[] drawn;

  public SoftFrame(int width, int height) {
    this.width = width;
    this.height = height;
    pixels = new int[width * height];
    tilesX = (width + (1 << TILE) - 1) >> TILE;
    tilesY = (height + (1 << TILE) - 1) >> TILE;
    drawn = new long[tilesX * tilesY];
  }

  /** Forgets what the tiles hold: the next frame draws them all. */
  public void invalidate() {
    java.util.Arrays.fill(drawn, 0);
  }
}
