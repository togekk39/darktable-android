<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Android release notes

## Unreleased

- Fujifilm X-Trans previews and full-size exports skip work on overlapping
  rows. DNG and RAF exports can avoid an extra image copy during color
  conversion. Undo and Redo spend less time looking up lens corrections.

- The development build's RAW quick check shows more detail for color
  conversion, demosaicing, blending and control updates. It lists time
  spent on parallel tiles separately from elapsed time.

- Full-size DNG and RAF exports can use less memory during rotation,
  demosaicing and color processing. Fujifilm X-Trans previews reuse
  sampling positions across rows. Undo and Redo can skip decoding
  unchanged editing controls.

- In the development build, tap a module in the RAW quick check to
  inspect its processing steps. You can also compare how long Undo
  and Redo spend refreshing the editing controls. Save `b1.json` for
  detailed timings and cache reuse information.

- Opening a RAW photo takes less time with the bundled white balance
  presets. Fujifilm X-Trans RAF previews and full-size exports use less
  memory. The editor can reuse crop dimensions from the first preview,
  and 8-bit PNG exports can reuse the finished image buffer.

- Undo and Redo can reuse unchanged editing controls and the last
  preview for simple edits. X-Trans previews reuse working memory
  across image bands. Full-size exports distribute color processing
  across CPU cores in smaller batches.

- Development builds can run a RAW performance test from the empty editor
  and save the results as `b1.json` without a computer. The quick check
  processes three samples once each. Tests stop on heat or memory warnings
  and can resume completed work on the same build. The first run downloads
  a 31 MB test image from GitHub. Diagnostic results now show how much
  time each export spends processing pixels, encoding PNG and saving
  the file. Expand a quick check to compare processing time per module
  for the first preview and export. The saved report also includes
  module times and preview reuse for exposure changes, Undo and Redo.

- Scaled previews of Fujifilm X-Trans RAF photos can use less memory
  with Markesteijn demosaicing. The editor can reuse the processed
  sensor data for exposure changes, Undo and Redo.
- Full-size RAW exports use less memory when writing 8-bit images.
  The default PNG export is faster and remains lossless.
- Fixed two memory leaks that made the editor use more memory each time
  you closed one photo and opened another.
- Fixed a color shift between the first scaled PNG preview and later
  previews of the same photo.
- Canceling an export keeps the photo open with its edits and Undo history.
  If the encoder or storage provider is busy, cancellation may take a moment.
- The editor now uses darktable `932be3daa0` and its updated RawSpeed decoder.
  This includes fixes for flipped masks, rotated overlays and color mapping
  in black pixels, plus noise profiles for the OM-5 Mark II and Lumix DC-L10.
- White balance and color calibration have + and − temperature buttons.
  Each step is one mired, so a step at 10000 K has a similar visual effect
  to a step at 2000 K. Arrow keys and mouse wheels use the same steps.
- **Invert mask** works before you add the first drawn shape and after you
  finish a group. Touch handles on flipped images follow the preview pixels
  when you resize the editor.
- Opening another document after closing the last one keeps the engine's
  signal handlers working.
- Export can suggest a name based on the original document and selected
  format. For example, `$(FILE.BASE_NAME).$(EXPORT.EXTENSION^^)` gives
  `IMG_1234.JPG` for `IMG_1234.dng` with JPEG selected.
- The sidecar reader finds numbered XMP files for extensionless images,
  including files inside folders with dots in their names.
