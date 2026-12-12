package org.micromanager.mmomebigtiff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.micromanager.mmomebigtiff.tiff.PlaneLocation;
import org.micromanager.mmomebigtiff.tiff.TiffPyramidReader;
import org.micromanager.mmomebigtiff.tiff.TiffPyramidWriter;
import org.micromanager.mmomebigtiff.tiff.TiledTiffWriter;

import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Datasets left behind by an interrupted acquisition: position files that were never finalized
 * (no OME-XML), a torn file tail, a torn sidecar line, and a finish that fails part-way.
 */
public class UnfinalizedTest {

   private static short[] ramp16(int w, int h, int seed) {
      short[] p = new short[w * h];
      for (int i = 0; i < p.length; i++) {
         p[i] = (short) ((i + seed * 7) & 0xFFFF);
      }
      return p;
   }

   private static Map<String, Object> axes(Object... kv) {
      Map<String, Object> a = new HashMap<>();
      for (int i = 0; i < kv.length; i += 2) {
         a.put((String) kv[i], kv[i + 1]);
      }
      return a;
   }

   private static void awaitAll(List<Future<Void>> futures) throws Exception {
      for (Future<Void> f : futures) {
         f.get();
      }
   }

   /**
    * Simulate the process dying mid-acquisition: close every position file's channel so nothing
    * can be finalized, then release the store (whose finish attempt necessarily fails).
    */
   private static void crash(OMEBigTiffStorage store) {
      for (TiffPyramidWriter w : store.writers.values()) {
         w.close();
      }
      for (TiledTiffWriter w : store.tiledWriters.values()) {
         w.close();
      }
      assertThrows(RuntimeException.class, store::close);
   }

   // ---------------------------------------------------------------------------------------
   // Reader level
   // ---------------------------------------------------------------------------------------

   @Test
   void readerOpensFileThatWasNeverFinished(@TempDir Path dir) throws Exception {
      Path file = dir.resolve("unfinished.ome.tif");
      int w = 40;
      int h = 30;
      TiffPyramidWriter writer = new TiffPyramidWriter(file, PixelType.GRAY16, 2,
            Compression.NONE, ByteOrder.LITTLE_ENDIAN, 0.5);
      for (int i = 0; i < 3; i++) {
         writer.writePlane(ramp16(w, h, i), w, h, "{\"n\":" + i + "}");
      }
      writer.close(); // no finish(): no OME-XML

      try (TiffPyramidReader r = TiffPyramidReader.open(file)) {
         assertFalse(r.isFinalized());
         assertEquals(3, r.planeCount());
         assertEquals(PixelType.GRAY16, r.type());
         assertEquals(2, r.numLevels());
         assertNull(r.location(0, 0, 0), "no (z,c,t) mapping without OME-XML");
         for (int i = 0; i < 3; i++) {
            PlaneLocation loc = r.locationByIfd(i);
            assertNotNull(loc);
            assertArrayEquals(ramp16(w, h, i), (short[]) r.readLevel(loc, 0, false));
            assertArrayEquals(
                  (short[]) Downsampler.downsample(ramp16(w, h, i), w, h, PixelType.GRAY16),
                  (short[]) r.readLevel(loc, 1, false));
         }
         assertNull(r.locationByIfd(3));
      }
   }

   @Test
   void readerDerivesPixelTypeFromTags(@TempDir Path dir) throws Exception {
      Path gray8 = dir.resolve("gray8.ome.tif");
      TiffPyramidWriter w8 = new TiffPyramidWriter(gray8, PixelType.GRAY8, 1, Compression.NONE,
            ByteOrder.LITTLE_ENDIAN, 1);
      w8.writePlane(new byte[16 * 16], 16, 16, null);
      w8.close();
      Path rgb = dir.resolve("rgb.ome.tif");
      TiffPyramidWriter wRgb = new TiffPyramidWriter(rgb, PixelType.RGB8, 1, Compression.NONE,
            ByteOrder.LITTLE_ENDIAN, 1);
      wRgb.writePlane(new byte[16 * 16 * 3], 16, 16, null);
      wRgb.close();
      Path f32 = dir.resolve("float.ome.tif");
      TiffPyramidWriter wF = new TiffPyramidWriter(f32, PixelType.GRAY32, 1, Compression.NONE,
            ByteOrder.LITTLE_ENDIAN, 1);
      wF.writePlane(new float[16 * 16], 16, 16, null);
      wF.close();

      try (TiffPyramidReader r = TiffPyramidReader.open(gray8)) {
         assertEquals(PixelType.GRAY8, r.type());
      }
      try (TiffPyramidReader r = TiffPyramidReader.open(rgb)) {
         assertEquals(PixelType.RGB8, r.type());
      }
      try (TiffPyramidReader r = TiffPyramidReader.open(f32)) {
         assertEquals(PixelType.GRAY32, r.type());
      }
   }

   @Test
   void readerKeepsPlanesBeforeATornTail(@TempDir Path dir) throws Exception {
      Path file = dir.resolve("torn.ome.tif");
      int w = 40;
      int h = 30;
      TiffPyramidWriter writer = new TiffPyramidWriter(file, PixelType.GRAY16, 2,
            Compression.NONE, ByteOrder.LITTLE_ENDIAN, 0.5);
      for (int i = 0; i < 3; i++) {
         writer.writePlane(ramp16(w, h, i), w, h, null);
      }
      writer.close();
      // Cut into the last plane's pixel data, as if the final write never fully reached disk.
      try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "rw")) {
         raf.setLength(raf.length() - 10);
      }

      try (TiffPyramidReader r = TiffPyramidReader.open(file)) {
         assertFalse(r.isFinalized());
         assertEquals(2, r.planeCount());
         assertArrayEquals(ramp16(w, h, 1), (short[]) r.readLevel(r.locationByIfd(1), 0, false));
      }
   }

   @Test
   void readerOpensEmptyFile(@TempDir Path dir) throws Exception {
      Path file = Files.createFile(dir.resolve("empty.ome.tif"));
      try (TiffPyramidReader r = TiffPyramidReader.open(file)) {
         assertFalse(r.isFinalized());
         assertEquals(0, r.planeCount());
      }
   }

   // ---------------------------------------------------------------------------------------
   // Dataset level
   // ---------------------------------------------------------------------------------------

   @Test
   void loadRecoversCrashedMultiPositionDataset(@TempDir Path dir) throws Exception {
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .numResolutionLevels(2)
            .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).build())
            .addAxis(AxisInfo.builder("z").type(DimensionType.SPACE).build());
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "crash", "{\"s\":1}", cfg);
      int w = 48;
      int h = 36;
      String[] channels = {"DAPI", "FITC"};
      List<Future<Void>> futures = new ArrayList<>();
      // Interleave positions so each file's plane order differs from the global write order.
      for (int z = 0; z < 2; z++) {
         for (int c = 0; c < channels.length; c++) {
            for (int p = 0; p < 2; p++) {
               int seed = p * 100 + c * 10 + z;
               futures.add(store.putImage(ramp16(w, h, seed), "{\"seed\":" + seed + "}",
                     axes("position", p, "channel", channels[c], "z", z), false, 16, h, w));
            }
         }
      }
      awaitAll(futures);
      // The descriptor a real crash leaves behind is the one written with the first image, before
      // the string channel names were known.
      Path descriptor = Paths.get(store.getDiskLocation(), "mm-bigtiff.json");
      byte[] descriptorAtCrash = Files.readAllBytes(descriptor);
      crash(store);
      Files.write(descriptor, descriptorAtCrash);

      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertFalse(re.isComplete());
      assertEquals("{\"s\":1}", re.getSummaryMetadata());
      assertEquals(8, re.getAxesSet().size());
      for (int p = 0; p < 2; p++) {
         for (int c = 0; c < channels.length; c++) {
            for (int z = 0; z < 2; z++) {
               int seed = p * 100 + c * 10 + z;
               Map<String, Object> a = axes("position", p, "channel", channels[c], "z", z);
               OMEBigTiffImage img = re.getImage(a);
               assertNotNull(img, "missing " + a);
               assertArrayEquals(ramp16(w, h, seed), (short[]) img.pix, "pixels of " + a);
               assertEquals("{\"seed\":" + seed + "}", img.metadataJson);
               OMEBigTiffImage low = re.getImage(a, 1);
               assertNotNull(low, "missing level 1 of " + a);
               assertArrayEquals((short[]) Downsampler.downsample(ramp16(w, h, seed), w, h,
                     PixelType.GRAY16), (short[]) low.pix);
            }
         }
      }
      re.close();
   }

   @Test
   void loadRecoversCrashedTiledDataset(@TempDir Path dir) throws Exception {
      int cw = 200;
      int ch = 150;
      int tw = 64;
      int th = 64;
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .fullPlaneSize(cw, ch)
            .tileSize(tw, th)
            .numResolutionLevels(2)
            .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).count(2).build());
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "tiledcrash", null, cfg);
      List<Future<Void>> futures = new ArrayList<>();
      // Only channel 1 is written, so the plane is not simply the first IFD of the file.
      Map<String, Object> a = axes("channel", 1);
      short[] full = new short[cw * ch];
      for (int tr = 0; tr * th < ch; tr++) {
         for (int tc = 0; tc * tw < cw; tc++) {
            short[] tile = new short[tw * th];
            for (int ty = 0; ty < th; ty++) {
               for (int tx = 0; tx < tw; tx++) {
                  int x = tc * tw + tx;
                  int y = tr * th + ty;
                  if (x < cw && y < ch) {
                     short v = (short) ((x * 31 + y * 17) & 0xFFFF);
                     tile[ty * tw + tx] = v;
                     full[y * cw + x] = v;
                  }
               }
            }
            futures.add(store.putTile(tile, "{\"t\":1}", a, tc, tr, false, 16));
         }
      }
      awaitAll(futures);
      crash(store);

      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertFalse(re.isComplete());
      OMEBigTiffImage whole = re.getImage(a);
      assertNotNull(whole);
      assertArrayEquals(full, (short[]) whole.pix);
      assertEquals("{\"t\":1}", whole.metadataJson);
      OMEBigTiffImage region = re.getRegion(a, 0, 60, 60, 10, 10);
      assertEquals(full[60 * cw + 60], ((short[]) region.pix)[0]);
      // The pyramid is only built at finish, so it is reported missing rather than served blank.
      assertFalse(re.hasImage(a, 1));
      assertNull(re.getImage(a, 1));
      assertNull(re.getImage(axes("channel", 0)), "a plane that was never written");
      re.close();
   }

   @Test
   void loadIgnoresTornLastSidecarLine(@TempDir Path dir) throws Exception {
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .addAxis(AxisInfo.builder("time").type(DimensionType.TIME).build());
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "torn", null, cfg);
      for (int t = 0; t < 3; t++) {
         store.putImage(ramp16(16, 16, t), null, axes("time", t), false, 16, 16, 16);
      }
      store.close();
      Files.write(Paths.get(store.getDiskLocation(), "ome-metadata.ndjson"),
            "{\"axes\":{\"ti".getBytes(StandardCharsets.UTF_8), StandardOpenOption.APPEND);

      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertTrue(re.isComplete());
      assertEquals(3, re.getAxesSet().size());
      assertArrayEquals(ramp16(16, 16, 2), (short[]) re.getImage(axes("time", 2)).pix);
      re.close();
   }

   // ---------------------------------------------------------------------------------------
   // finishedWriting
   // ---------------------------------------------------------------------------------------

   @Test
   void finishedWritingFinalizesRemainingPositionsAfterAFailure(@TempDir Path dir)
         throws Exception {
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .numResolutionLevels(2)
            .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).build());
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "partial", null, cfg);
      int w = 40;
      int h = 40;
      List<Future<Void>> futures = new ArrayList<>();
      for (int p = 0; p < 3; p++) {
         for (int c = 0; c < 2; c++) {
            futures.add(store.putImage(ramp16(w, h, p * 10 + c), null,
                  axes("position", p, "channel", c), false, 16, h, w));
         }
      }
      awaitAll(futures);
      store.setCustomMetadata("note", "{\"k\":1}");
      Files.delete(Paths.get(store.getDiskLocation(), "mm-bigtiff.json"));

      // Position 0 cannot be finalized; positions 1 and 2 (and the descriptor) still must be.
      store.writers.get(0).close();
      RuntimeException ex = assertThrows(RuntimeException.class, store::finishedWriting);
      assertTrue(String.valueOf(ex.getCause().getMessage()).contains("partial_p0.ome.tif"),
            "failure should name the file: " + ex.getCause());
      assertTrue(store.isFinished());
      assertFalse(store.isComplete());
      assertDoesNotThrow(store::close);

      String location = store.getDiskLocation();
      try (TiffPyramidReader r0 = TiffPyramidReader.open(Paths.get(location, "partial_p0.ome.tif"));
           TiffPyramidReader r1 = TiffPyramidReader.open(Paths.get(location, "partial_p1.ome.tif"));
           TiffPyramidReader r2 = TiffPyramidReader.open(Paths.get(location, "partial_p2.ome.tif"))) {
         assertFalse(r0.isFinalized());
         assertTrue(r1.isFinalized());
         assertTrue(r2.isFinalized());
      }

      OMEBigTiffStorage re = OMEBigTiffStorage.load(location);
      assertFalse(re.isComplete());
      assertEquals("{\"k\":1}", re.getCustomMetadata("note"));
      for (int p = 0; p < 3; p++) {
         for (int c = 0; c < 2; c++) {
            OMEBigTiffImage img = re.getImage(axes("position", p, "channel", c));
            assertNotNull(img, "missing p" + p + " c" + c);
            assertArrayEquals(ramp16(w, h, p * 10 + c), (short[]) img.pix);
         }
      }
      re.close();
   }

   @Test
   void finishedWritingFinalizesRemainingTiledPositionsAfterAFailure(@TempDir Path dir)
         throws Exception {
      int tile = 64;
      int size = 2 * tile;
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .fullPlaneSize(size, size)
            .tileSize(tile, tile)
            .numResolutionLevels(2)
            .addAxis(AxisInfo.builder("position").type(DimensionType.POSITION).build())
            .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).count(1).build());
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "tiledpartial", null, cfg);
      List<Future<Void>> futures = new ArrayList<>();
      for (int p = 0; p < 2; p++) {
         for (int tr = 0; tr < 2; tr++) {
            for (int tc = 0; tc < 2; tc++) {
               futures.add(store.putTile(ramp16(tile, tile, p * 10 + tr * 2 + tc), null,
                     axes("position", p, "channel", 0), tc, tr, false, 16));
            }
         }
      }
      awaitAll(futures);

      // Position 0 cannot be finalized; position 1 still must be, pyramid included.
      store.tiledWriters.get(0).close();
      RuntimeException ex = assertThrows(RuntimeException.class, store::finishedWriting);
      assertTrue(String.valueOf(ex.getCause().getMessage()).contains("tiledpartial_p0.ome.tif"),
            "failure should name the file: " + ex.getCause());
      assertTrue(store.isFinished());
      assertDoesNotThrow(store::close);

      String location = store.getDiskLocation();
      try (TiffPyramidReader r0 =
                 TiffPyramidReader.open(Paths.get(location, "tiledpartial_p0.ome.tif"));
           TiffPyramidReader r1 =
                 TiffPyramidReader.open(Paths.get(location, "tiledpartial_p1.ome.tif"))) {
         assertFalse(r0.isFinalized());
         assertTrue(r1.isFinalized());
      }

      OMEBigTiffStorage re = OMEBigTiffStorage.load(location);
      assertFalse(re.isComplete());
      for (int p = 0; p < 2; p++) {
         OMEBigTiffImage region = re.getRegion(axes("position", p, "channel", 0), 0,
               tile, tile, tile, tile); // the tile at column 1, row 1
         assertNotNull(region, "missing position " + p);
         assertArrayEquals(ramp16(tile, tile, p * 10 + 3), (short[]) region.pix);
      }
      assertFalse(re.hasImage(axes("position", 0, "channel", 0), 1));
      assertTrue(re.hasImage(axes("position", 1, "channel", 0), 1));
      re.close();
   }
}
