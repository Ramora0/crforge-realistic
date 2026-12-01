/*
 * crforge-realistic - the game's own look for crforge's battle simulator
 * SPDX-License-Identifier: Apache-2.0
 */

package org.crforge.realistic.render.art;

/**
 * A draw's finished pixels, textured and shaded, kept to be pasted: a row is {@code [left, right)}
 * of it with {@code [solidLeft, solidRight)} opaque, the rest blended.
 */
final class SoftSprite {

  final int width;
  final int height;
  final int[] pixels;
  final int[] left;
  final int[] right;
  final int[] solidLeft;
  final int[] solidRight;

  /** Where its top left pixel is from the whole pixel its draw's corners start in. */
  int dx, dy;

  SoftSprite(int width, int height) {
    this.width = width;
    this.height = height;
    pixels = new int[width * height];
    left = new int[height];
    right = new int[height];
    solidLeft = new int[height];
    solidRight = new int[height];
  }

  /** Finds each row's ends and its longest opaque stretch. */
  void close() {
    for (int y = 0; y < height; y++) {
      int row = y * width;
      int l = 0, r = width;
      while (l < r && pixels[row + l] == 0) l++;
      while (r > l && pixels[row + r - 1] == 0) r--;
      left[y] = l;
      right[y] = r;
      int best = 0, at = l;
      for (int x = l; x < r; ) {
        if (pixels[row + x] >>> 24 != 255) {
          x++;
          continue;
        }
        int from = x;
        while (x < r && pixels[row + x] >>> 24 == 255) x++;
        if (x - from > best) {
          best = x - from;
          at = from;
        }
      }
      solidLeft[y] = at;
      solidRight[y] = at + best;
    }
  }
}
