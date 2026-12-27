/* SPDX-License-Identifier: GPL-3.0-or-later */

/* the two-line export pipe consumes its input exactly once. Point
 * operations work on independent bands. A vertical flip needs a pair */
static int _mobile_export_rows(dt_dev_pixelpipe_iop_t *piece,
                               const void *input,
                               const dt_iop_buffer_dsc_t *format,
                               const dt_iop_roi_t *in,
                               const dt_iop_roi_t *out)
{
  const dt_dev_pixelpipe_t *pipe = piece->pipe;
  const dt_iop_module_t *module = piece->module;
  if(!dt_pipe_is_export(pipe) || pipe->devid != DT_DEVICE_CPU || module->dev->gui_attached
     || pipe->store_all_raster_masks || pipe->want_detail_mask || !dt_pipe_no_mask_display(pipe)
     || _piece_wants_blending(piece) || darktable.dump_pfm_pipe || darktable.bench_module
     || ((piece->request_histogram & DT_REQUEST_ON)
         && !(piece->request_histogram & DT_REQUEST_ONLY_IN_GUI))
     || input == pipe->input
     || piece->colors != 4 || piece->dsc_in.channels != 4 || piece->dsc_out.channels != 4
     || piece->dsc_in.datatype != TYPE_FLOAT || piece->dsc_out.datatype != TYPE_FLOAT
     || in->x || in->y || in->scale != 1.0f || in->width < 1 || in->height < 1
     || memcmp(in, out, sizeof(*in)))
    return 0;

  if(dt_iop_module_is(module, "flip"))
  {
    // restrict flips to the whole image. A transpose or a crop can
    // read rows beyond the two bands held in scratch
    if(piece->buf_in.width != in->width || piece->buf_in.height != in->height
       || format->cst != IOP_CS_RGB || in->height < 64
       || (size_t)in->height * in->width * sizeof(dt_aligned_pixel_t) % DT_CACHELINE_BYTES)
      return 0;
    const dt_iop_roi_t top = { 0, 0, in->width, 16, 1.0f };
    dt_iop_roi_t source;
    module->modify_roi_in(piece->module, piece, &top, &source);
    if(source.x || source.width != in->width || source.height != top.height
       || (source.y && source.y != in->height - top.height))
      return 0;
  }
  else if(!dt_iop_module_is(module, "exposure") && !dt_iop_module_is(module, "colorin")
     && !dt_iop_module_is(module, "channelmixerrgb") && !dt_iop_module_is(module, "sigmoid")
     && !dt_iop_module_is_finalscale(module) && !dt_iop_module_is(module, "colorout"))
    return 0;

  const int rows = dt_mobile_xtrans_export_rows(&pipe->cache, input, format, in);
  return dt_iop_module_is(module, "flip") ? (rows / 2) & ~15 : rows;
}

static gboolean _mobile_process_bands(dt_dev_pixelpipe_iop_t *piece,
                                      dt_develop_t *dev,
                                      float *input,
                                      dt_iop_buffer_dsc_t *input_format,
                                      const int rows,
                                      const int pos)
{
  dt_dev_pixelpipe_t *pipe = piece->pipe;
  dt_iop_module_t *module = piece->module;
  const dt_iop_roi_t *full = &piece->processed_roi_out;
  module->position = pos;
  // at 1:1 with identical extents finalscale only copies RGB
  if(dt_iop_module_is_finalscale(module) && input_format->cst == IOP_CS_RGB)
    return FALSE;
  const int other = (pipe->cache.calls & 1) ^ 1;
  pipe->cache.hash[other] = DT_INVALID_HASH;
  float *scratch = pipe->cache.data[other];
  const gboolean flip = dt_iop_module_is(module, "flip");
  const gboolean colorout = dt_iop_module_is(module, "colorout") && input_format->cst == IOP_CS_RGB;
  dt_mobile_module_timing_t *parts = dt_mobile_module_timing();
  dt_times_t start;
  dt_get_perf_times(&start);
  for(int y = 0, end = full->height; y < end;)
  {
    if(_pipe_has_shutdown(pipe)) return TRUE;
    const int count = flip && end - y > 2 * rows ? 2 : 1;
    const int height = count == 2 ? rows : MIN(flip ? 2 * rows : rows, end - y);
    gboolean direct = FALSE;
    const size_t stride = (size_t)full->width * 4;
    // finish reading both ends before replacing either one. A final
    // unpaired strip fits in the combined scratch space
    for(int i = 0; i < count; i++)
    {
      const dt_iop_roi_t roi = { 0, i ? end - height : y, full->width, height, 1.0f };
      dt_iop_roi_t source = roi;
      if(flip) module->modify_roi_in(module, piece, &roi, &source);
      if(source.x || source.width != roi.width || source.height != height
         || (source.y != roi.y && source.y != full->height - roi.y - height))
        return TRUE;
      float *band = input + stride * source.y;
      void *target = scratch + stride * height * i;
      // exposure and white balance update the descriptor once per image
      pipe->dsc = piece->dsc_out;
      dt_iop_buffer_dsc_t *format = &pipe->dsc;
      dt_develop_tiling_t tiling = { .factor_cl = -1.0f, .maxbuf_cl = -1.0f };
      module->tiling_callback(module, piece, &source, &roi, &tiling);
      dt_pixelpipe_flow_t flow = PIXELPIPE_FLOW_NONE | PIXELPIPE_FLOW_HISTOGRAM_NONE;
      if(_pixelpipe_process_on_CPU(pipe, dev, band, input_format, &source, &target,
                                   &format, &roi, module, piece, &tiling, &flow, pos, colorout))
        return TRUE;
      direct = target == band;
    }
    if(direct)
    {
      if(parts)
      {
        parts->bands++;
        parts->direct_bands++;
      }
      y += height;
      continue;
    }
    const gint64 copy_start = parts ? g_get_monotonic_time() : 0;
    dt_iop_image_copy_by_size(input + stride * y, scratch, full->width, height, 4);
    if(count == 2)
    {
      end -= height;
      dt_iop_image_copy_by_size(input + stride * end, scratch + stride * height, full->width, height, 4);
    }
    if(parts)
    {
      parts->bands += count;
      parts->copy_us += g_get_monotonic_time() - copy_start;
    }
    y += height;
  }
  dt_show_times_f(&start, "[dev_pixelpipe]", "processed %s in %d-row bands", module->op, rows);
  return FALSE;
}
