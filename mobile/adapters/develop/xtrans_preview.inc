/* SPDX-License-Identifier: GPL-3.0-or-later */
#include "common/interpolation.h"
#include "imageio/xtrans_preview.h"
#include "imageio/export_timing.h"

// time a node on the dispatching thread, excluding recursion into its input
static inline void _mobile_module_elapsed(dt_mobile_export_timing_t *timing,
                                         const dt_iop_module_t *module,
                                         const gint64 start, const gboolean reused)
{
  if(timing && timing->module)
  {
    timing->module(timing->context, module->op, module->multi_priority,
                   g_get_monotonic_time() - start, reused, &timing->current);
    timing->current = (dt_mobile_module_timing_t){ 0 };
  }
}

/* only bypass the known, unmasked raw pipeline. Other modules can depend
 * on external data or produce masks needed later in the pipe */
static gboolean _mobile_xtrans_source(const dt_dev_pixelpipe_t *pipe,
                                      const dt_dev_pixelpipe_iop_t *piece,
                                      uint8_t source[32])
{
  const dt_iop_buffer_dsc_t *raw = &pipe->image.buf_dsc;
  if(!dt_pipe_is_export(pipe) || piece->module->dev->gui_attached
     || pipe->want_detail_mask || pipe->store_all_raster_masks || !dt_pipe_no_mask_display(pipe)
     || !pipe->input || raw->filters != 9u || raw->channels != 1 || raw->datatype != TYPE_UINT16
     || pipe->iwidth <= 0 || pipe->iheight <= 0 || pipe->iscale != 1.0f
     || (size_t)pipe->iwidth > SIZE_MAX / sizeof(uint16_t) / pipe->iheight
     || piece->processed_roi_out.scale >= 1.0f || !dt_mobile_xtrans_bytes(&piece->processed_roi_out))
    return FALSE;

  static const char *const order[] = { "rawprepare", "temperature", "highlights", "demosaic" };
  const dt_dev_pixelpipe_iop_t *stages[G_N_ELEMENTS(order)];
  size_t n = 0;
  for(GList *it = pipe->nodes; it; it = g_list_next(it))
  {
    const dt_dev_pixelpipe_iop_t *node = it->data;
    if(_skip_piece_on_tags(node)) continue;
    if(n == G_N_ELEMENTS(order) || !dt_iop_module_is(node->module, order[n])
       || _piece_wants_blending(node) || node->hash == DT_INVALID_HASH)
      return FALSE;
    stages[n++] = node;
    if(node == piece) break;
  }
  if(n != G_N_ELEMENTS(order) || stages[n - 1] != piece) return FALSE;

  /* the session owns one image. Check all decoded samples and committed
   * upstream settings before skipping normalization and reconstruction */
  uint8_t samples[DT_MOBILE_XTRANS_CHUNKS][32];
  dt_mobile_xtrans_hash_bytes(samples, pipe->input,
                             (size_t)pipe->iwidth * pipe->iheight * sizeof(uint16_t));
  const int64_t memory = dt_get_available_mem();
  const dt_interpolation_t *itor = dt_interpolation_new(DT_INTERPOLATION_USERPREF);
  GChecksum *sum = g_checksum_new(G_CHECKSUM_SHA256);
#define HASH_FIELD(field) g_checksum_update(sum, (const guchar *)&(field), sizeof(field))
  HASH_FIELD(samples);
  HASH_FIELD(pipe->image.id);
  HASH_FIELD(pipe->image.flags);
  HASH_FIELD(pipe->iwidth);
  HASH_FIELD(pipe->iheight);
  HASH_FIELD(raw->xtrans);
  HASH_FIELD(raw->rawprepare);
  HASH_FIELD(raw->processed_maximum);
  HASH_FIELD(raw->temperature.enabled);
  HASH_FIELD(raw->temperature.coeffs);
  HASH_FIELD(pipe->wb.coeffs);
  HASH_FIELD(pipe->wb.D65coeffs);
  HASH_FIELD(pipe->wb.late_correction);
  HASH_FIELD(pipe->wb.camera_reference);
  HASH_FIELD(memory);
  HASH_FIELD(itor->id);
  for(size_t k = 0; k < n; k++)
  {
    const dt_iop_module_t *module = stages[k]->module;
    HASH_FIELD(stages[k]->hash);
    HASH_FIELD(module->params_size);
    g_checksum_update(sum, (const guchar *)module->params, module->params_size);
  }
#undef HASH_FIELD
  gsize len = 32;
  g_checksum_get_digest(sum, source, &len);
  g_checksum_free(sum);
  return TRUE;
}

static gboolean _mobile_xtrans_reuse(dt_dev_pixelpipe_t *pipe, dt_dev_pixelpipe_iop_t *piece)
{
  uint8_t source[32];
  const gboolean eligible = _mobile_xtrans_source(pipe, piece, source);
  return dt_mobile_xtrans_select(pipe->xtrans_preview, eligible ? source : NULL,
                                 &piece->processed_roi_in, &piece->processed_roi_out);
}
