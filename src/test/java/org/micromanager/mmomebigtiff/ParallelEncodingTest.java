package org.micromanager.mmomebigtiff;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Planes and tiles are prepared (downsampled, compressed) on several threads and appended by one.
 * These tests write enough distinct images for a mix-up between them to show.
 */
class ParallelEncodingTest {

   private static short[] image(int w, int h, int seed) {
      short[] p = new short[w * h];
      for (int i = 0; i < p.length; i++) {
         p[i] = (short) (seed * 131 + i * 7 + (i % w) * seed);
      }
      return p;
   }

   private static Map<String, Object> axes(int position, int time) {
      Map<String, Object> a = new HashMap<>();
      a.put("position", position);
      a.put("time", time);
      return a;
   }

   @Test
   void manyCompressedImagesReadBackAsWritten(@TempDir Path dir) throws Exception {
      int w = 45;
      int h = 31;
      int positions = 3;
      int times = 120;
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .numResolutionLevels(3)
            .compression(Compression.DEFLATE)
            .savingQueueSize(4) // the producer outruns the writer: exercises back-pressure
            .axes(Arrays.asList(
                  AxisInfo.builder("position").type(DimensionType.POSITION).build(),
                  AxisInfo.builder("time").type(DimensionType.TIME).build()));
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "par", null, cfg);
      for (int t = 0; t < times; t++) {
         for (int p = 0; p < positions; p++) {
            store.putImage(image(w, h, t * positions + p), "{\"n\":" + (t * positions + p) + "}",
                  axes(p, t), false, 16, h, w);
            if (t % 17 == 0) {
               // Readable at once, whether still queued or already on disk.
               assertArrayEquals(image(w, h, t * positions + p),
                     (short[]) store.getImage(axes(p, t)).pix);
            }
         }
      }
      store.finishedWriting();
      store.checkForWritingException();
      store.close();

      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertEquals(positions * times, re.getAxesSet().size());
      for (int t = 0; t < times; t++) {
         for (int p = 0; p < positions; p++) {
            int seed = t * positions + p;
            short[] full = image(w, h, seed);
            OMEBigTiffImage img = re.getImage(axes(p, t));
            assertNotNull(img);
            assertArrayEquals(full, (short[]) img.pix, "position " + p + " time " + t);
            assertEquals("{\"n\":" + seed + "}", img.metadataJson);
            short[] level1 = (short[]) Downsampler.downsample(full, w, h, PixelType.GRAY16);
            assertArrayEquals(level1, (short[]) re.getImage(axes(p, t), 1).pix);
            short[] level2 = (short[]) Downsampler.downsample(level1, Downsampler.downWidth(w),
                  Downsampler.downHeight(h), PixelType.GRAY16);
            assertArrayEquals(level2, (short[]) re.getImage(axes(p, t), 2).pix);
         }
      }
      re.close();
   }

   private static short tiledValue(int channel, long x, long y) {
      return (short) ((x * 31 + y * 17 + channel * 1009) & 0xFFFF);
   }

   @Test
   void compressedTiledPyramidMatchesDownsampling(@TempDir Path dir) throws Exception {
      int cw = 700;
      int ch = 500;
      int tile = 64;
      int channels = 2;
      int levels = 4;
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .fullPlaneSize(cw, ch)
            .tileSize(tile, tile)
            .numResolutionLevels(levels)
            .compression(Compression.DEFLATE)
            .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).count(channels)
                  .build());
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "partiled", null, cfg);
      int across = (cw + tile - 1) / tile;
      int down = (ch + tile - 1) / tile;
      for (int c = 0; c < channels; c++) {
         Map<String, Object> a = new HashMap<>();
         a.put("channel", c);
         for (int tr = 0; tr < down; tr++) {
            for (int tc = 0; tc < across; tc++) {
               short[] t = new short[tile * tile];
               for (int ty = 0; ty < tile; ty++) {
                  for (int tx = 0; tx < tile; tx++) {
                     long x = (long) tc * tile + tx;
                     long y = (long) tr * tile + ty;
                     t[ty * tile + tx] = x < cw && y < ch ? tiledValue(c, x, y) : 0;
                  }
               }
               store.putTile(t, null, a, tc, tr, false, 16);
            }
         }
      }
      store.finishedWriting();
      store.checkForWritingException();
      store.close();

      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      for (int c = 0; c < channels; c++) {
         Map<String, Object> a = new HashMap<>();
         a.put("channel", c);
         short[] expected = new short[cw * ch];
         for (int y = 0; y < ch; y++) {
            for (int x = 0; x < cw; x++) {
               expected[y * cw + x] = tiledValue(c, x, y);
            }
         }
         int w = cw;
         int h = ch;
         for (int level = 0; level < levels; level++) {
            assertArrayEquals(expected, (short[]) re.getImage(a, level).pix,
                  "channel " + c + " level " + level);
            expected = (short[]) Downsampler.downsample(expected, w, h, PixelType.GRAY16);
            w = Downsampler.downWidth(w);
            h = Downsampler.downHeight(h);
         }
      }
      re.close();
   }
}
