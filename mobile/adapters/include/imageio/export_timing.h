/* SPDX-License-Identifier: GPL-3.0-or-later */
#pragma once

#include <stdint.h>

// CPU calls accumulate over all bands. The demosaic details are nested
// inside process_us, which also includes setup and any unclassified work
typedef struct dt_mobile_module_timing_t
{
  int64_t input_us, process_us, finish_us, copy_us, lookup_us;
  int64_t interpolate_us, border_us, resample_us, store_us;
  // Subsets of input, process and finish respectively.
  int64_t transform_us, histogram_us, kernel_us, blend_us;
  int64_t profile_us, look_us, encode_us;
  // Elapsed time summed over parallel Markesteijn tiles, not wall time.
  int64_t tile_load_us, tile_green_us, tile_refine_us, tile_derivative_us, tile_select_us;
  int calls, bands, direct_bands, skipped_rows;
} dt_mobile_module_timing_t;

// the synchronous benchmark caller owns this record for one preview or export
typedef struct dt_mobile_export_timing_t
{
  int64_t pipeline_us, pack_us, png_us, write_us;
  int64_t geometry_us, scalar_us, blending_us, detail_us;
  int packed, png_workers;
  void (*module)(void *context, const char *op, int instance, int64_t elapsed_us, int reused,
                 const dt_mobile_module_timing_t *parts);
  void *context;
  dt_mobile_module_timing_t current;
} dt_mobile_export_timing_t;

dt_mobile_export_timing_t *dt_mobile_set_export_timing(dt_mobile_export_timing_t *next);
dt_mobile_export_timing_t *dt_mobile_current_export_timing(void);

static inline dt_mobile_module_timing_t *dt_mobile_module_timing(void)
{
  dt_mobile_export_timing_t *timing = dt_mobile_current_export_timing();
  return timing && timing->module ? &timing->current : NULL;
}
