/* SPDX-License-Identifier: GPL-3.0-or-later */
#include "common/whitebalance.h"

typedef struct dt_mobile_wb_row_t
{
  uint16_t make, model, name;
  int16_t tuning;
  double channels[4];
} dt_mobile_wb_row_t;

#include "mobile_wb_presets.h"

/* Rows share make and model strings. Track allocations as they are parsed
 * so an empty model or an incomplete row also gets cleaned up exactly once. */
static GPtrArray *_wb_preset_strings;

static char *_own_wb_string(char *text)
{
  g_ptr_array_add(_wb_preset_strings, text);
  return text;
}

// a different runtime catalog must still go through the upstream JSON reader
static gboolean _load_bundled_wb(const char *filename)
{
  g_autofree char *contents = NULL;
  gsize size = 0;
  if(!g_file_get_contents(filename, &contents, &size, NULL)) return FALSE;
  g_autofree char *digest = g_compute_checksum_for_data(G_CHECKSUM_SHA256, (guchar *)contents, size);
  if(g_strcmp0(digest, _wb_digest)) return FALSE;

  dt_wb_data *presets = calloc(G_N_ELEMENTS(_wb_rows), sizeof(dt_wb_data));
  if(!presets) return FALSE;
  for(size_t k = 0; k < G_N_ELEMENTS(_wb_rows); k++)
  {
    const dt_mobile_wb_row_t *row = &_wb_rows[k];
    presets[k].make = _wb_strings[row->make];
    presets[k].model = _wb_strings[row->model];
    presets[k].name = _own_wb_string(g_utf8_strdown(_wb_strings[row->name], -1));
    presets[k].tuning = row->tuning;
    memcpy(presets[k].channels, row->channels, sizeof(row->channels));
  }
  free(wb_presets);
  wb_presets = presets;
  wb_presets_count = wb_presets_size = G_N_ELEMENTS(_wb_rows);
  return TRUE;
}

void dt_mobile_wb_presets_cleanup(void)
{
  g_clear_pointer(&_wb_preset_strings, g_ptr_array_unref);
  g_clear_pointer(&wb_presets, free);
  wb_presets_count = 0;
  wb_presets_size = 0;
}
