/* SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once

#include <glib.h>
#include <stdint.h>
#include <string.h>

/* Paeth leaves long runs of zeroes on flat areas. Check a sparse grid
 * of RGB neighbors before paying for run detection across a large photo */
static inline gboolean dt_mobile_png_use_huffman(const uint8_t *pixels,
                                                const int width,
                                                const int height)
{
  if(!pixels || width < 128 || height < 128) return FALSE;
  const size_t stride = (size_t)width * 4;
  int repeated = 0, samples = 0;
  for(size_t y = 1; y < (size_t)height; y += 1 + height / 128)
    for(size_t x = 1; x < (size_t)width; x += 1 + width / 128)
    {
      const uint8_t *p = pixels + stride * y + x * 4;
      if(!memcmp(p, p - 4, 3) || !memcmp(p, p - stride, 3)) repeated++;
      samples++;
    }
  return repeated * 16 < samples;
}
