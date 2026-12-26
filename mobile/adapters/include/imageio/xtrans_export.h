/* SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once

#include "common/colorspaces.h"
#include "develop/imageop.h"
#include "imageio/xtrans_preview.h"

// capture the unscaled input before preview processing changes the ROIs
static inline void dt_mobile_xtrans_crop_input(const dt_dev_pixelpipe_t *pipe,
                                               int *width, int *height)
{
  *width = *height = 0;
  if(pipe->iscale != 1.0f || pipe->iwidth != pipe->image.width
     || pipe->iheight != pipe->image.height)
    return;
  const dt_iop_roi_t *input = NULL;
  for(const GList *node = pipe->nodes; node; node = node->next)
  {
    const dt_dev_pixelpipe_iop_t *piece = node->data;
    if(strcmp(piece->module->op, "crop")) continue;
    if(input || piece->module->multi_priority || piece->buf_in.scale != 1.0f) return;
    input = &piece->buf_in;
  }
  if(input && input->width > 0 && input->height > 0)
  {
    *width = input->width;
    *height = input->height;
  }
}

// only the completed, disposable export frame may be overwritten
static inline gboolean dt_mobile_xtrans_pack(dt_dev_pixelpipe_t *pipe, const size_t pixels)
{
  const dt_dev_pixelpipe_cache_t *cache = &pipe->cache;
  const int active = cache->calls & 1;
  if(!pipe->mobile_xtrans_export || !pixels || !pipe->backbuf || pipe->backbuf == pipe->input
     || cache->entries != DT_PIPECACHE_MIN || cache->data[active] != pipe->backbuf
     || pipe->dsc.channels != 4 || pipe->dsc.datatype != TYPE_FLOAT
     || pixels > cache->size[active] / (4 * sizeof(float)))
    return FALSE;

  const float *src = pipe->backbuf;
  uint8_t *dst = pipe->backbuf;
  uint8_t head[4 * 1024] DT_ALIGNED_ARRAY;
  size_t first = MIN(pixels, sizeof(head) / 4);
  dt_display_to_8bit_pixels(src, head, first, FALSE);
  memcpy(dst, head, 4 * first);

  // each pass writes exclusively into the floats consumed by earlier passes
  // the implicit barrier keeps the next pass from overtaking any readers
  while(first < pixels)
  {
    const size_t end = MIN(pixels, first * sizeof(float));
    DT_OMP_FOR()
    for(size_t i = first; i < end; i += 8192)
      dt_display_to_8bit_pixels(src + 4 * i, dst + 4 * i, MIN((size_t)8192, end - i), FALSE);
    first = end;
  }
  return TRUE;
}
