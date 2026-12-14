package org.micromanager.mmomebigtiff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.micromanager.mmomebigtiff.tiff.TiffPyramidWriter;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Loading datasets that were renamed, calibrated or not, newer than the library, or cut short. */
public class DatasetLoadingTest {

   private static final String DESCRIPTOR = "mm-bigtiff.json";

   private static short[] ramp16(int n, int seed) {
      short[] p = new short[n];
      for (int i = 0; i < n; i++) {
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

   /** Two positions, two channels, 8x8; returns the dataset folder. */
   private static Path writeTwoPositions(Path dir, String name) {
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), name, null,
            new OMEBigTiffStorageConfig()
                  .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).build()));
      for (int p = 0; p < 2; p++) {
         for (int c = 0; c < 2; c++) {
            store.putImage(ramp16(64, p * 10 + c), null, axes("position", p, "channel", c),
                  false, 16, 8, 8);
         }
      }
      store.close();
      return Paths.get(store.getDiskLocation());
   }

   private static void assertTwoPositionsReadable(Path folder) {
      OMEBigTiffStorage re = OMEBigTiffStorage.load(folder.toString());
      assertTrue(re.isComplete());
      for (int p = 0; p < 2; p++) {
         for (int c = 0; c < 2; c++) {
            OMEBigTiffImage img = re.getImage(axes("position", p, "channel", c));
            assertNotNull(img, "missing p" + p + " c" + c);
            assertArrayEquals(ramp16(64, p * 10 + c), (short[]) img.pix);
         }
      }
      re.close();
   }

   private static void editDescriptor(Path folder, String from, String to) throws Exception {
      Path file = folder.resolve(DESCRIPTOR);
      String json = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
      assertTrue(json.contains(from), "descriptor has no " + from + ": " + json);
      Files.write(file, json.replace(from, to).getBytes(StandardCharsets.UTF_8));
   }

   @Test
   void renamedDatasetFolderStillLoads(@TempDir Path dir) throws Exception {
      Path folder = writeTwoPositions(dir, "acq");
      Path renamed = dir.resolve("experiment 7 - good one");
      Files.move(folder, renamed);
      assertTwoPositionsReadable(renamed);
   }

   @Test
   void renamedDatasetWithoutRecordedBaseNameStillLoads(@TempDir Path dir) throws Exception {
      // A dataset written before the descriptor recorded the base name.
      Path folder = writeTwoPositions(dir, "old");
      editDescriptor(folder, "\"baseName\":\"old\",", "");
      Path renamed = dir.resolve("renamed.ome.tiff");
      Files.move(folder, renamed);
      assertTwoPositionsReadable(renamed);
   }

   @Test
   void datasetFromANewerFormatIsRefused(@TempDir Path dir) throws Exception {
      Path folder = writeTwoPositions(dir, "future");
      editDescriptor(folder, "\"formatMajor\":" + Version.MAJOR, "\"formatMajor\":99");
      RuntimeException e = assertThrows(RuntimeException.class,
            () -> OMEBigTiffStorage.load(folder.toString()));
      assertTrue(String.valueOf(e.getCause().getMessage()).contains("newer than this library"),
            String.valueOf(e.getCause()));
   }

   @Test
   void pixelSizeIsOnlyWrittenWhenGiven(@TempDir Path dir) throws Exception {
      for (boolean calibrated : new boolean[]{false, true}) {
         OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
               .addAxis(AxisInfo.builder("time").type(DimensionType.TIME).build());
         if (calibrated) {
            cfg.pixelSize(0.5, 0.25);
         }
         String name = calibrated ? "calibrated" : "uncalibrated";
         OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), name, null, cfg);
         store.putImage(ramp16(64, 1), null, axes("time", 0), false, 16, 8, 8);
         store.close();
         Path file = Paths.get(store.getDiskLocation(), name + ".ome.tif");
         String content = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
         assertEquals(calibrated, content.contains("PhysicalSizeX=\"0.25\""), name);
         assertEquals(calibrated, content.contains("PhysicalSizeY=\"0.5\""), name);
         assertEquals(calibrated, content.contains("PhysicalSize"), name);
      }
   }

   @Test
   void zStepAndIntervalAreOnlyWrittenWhenGiven(@TempDir Path dir) throws Exception {
      for (boolean calibrated : new boolean[]{false, true}) {
         AxisInfo.Builder time = AxisInfo.builder("time").type(DimensionType.TIME);
         AxisInfo.Builder z = AxisInfo.builder("z").type(DimensionType.SPACE);
         if (calibrated) {
            time.unit("second").scale(2.5);
            z.unit("micrometer").scale(0.75);
         }
         OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
               .addAxis(time.build()).addAxis(z.build());
         String name = calibrated ? "zt-calibrated" : "zt-uncalibrated";
         OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), name, null, cfg);
         for (int t = 0; t < 2; t++) {
            for (int s = 0; s < 2; s++) {
               store.putImage(ramp16(64, t * 2 + s), null, axes("time", t, "z", s),
                     false, 16, 8, 8);
            }
         }
         store.close();
         Path file = Paths.get(store.getDiskLocation(), name + ".ome.tif");
         String content = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
         assertEquals(calibrated, content.contains(
               "PhysicalSizeZ=\"0.75\" PhysicalSizeZUnit=\"\u00b5m\""), name);
         assertEquals(calibrated, content.contains(
               "TimeIncrement=\"2.5\" TimeIncrementUnit=\"s\""), name);
         assertEquals(calibrated, content.contains("PhysicalSizeZ"), name);
         assertEquals(calibrated, content.contains("TimeIncrement"), name);

         // The descriptor carries the step too, so a reload still knows it.
         OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
         assertArrayEquals(ramp16(64, 3), (short[]) re.getImage(axes("time", 1, "z", 1)).pix);
         re.close();
      }
   }

   @Test
   void crashedDatasetLoadsFromThePositionFilesAlone(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "nosidecar", null,
            new OMEBigTiffStorageConfig()
                  .numResolutionLevels(2)
                  .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).build()));
      String[] channels = {"DAPI", "FITC"};
      List<Future<Void>> futures = new ArrayList<>();
      for (int c = 0; c < 2; c++) {
         for (int p = 0; p < 2; p++) {
            int seed = p * 10 + c;
            futures.add(store.putImage(ramp16(64, seed), "{\"seed\":" + seed + "}",
                  axes("position", p, "channel", channels[c]), false, 16, 8, 8));
         }
      }
      for (Future<Void> f : futures) {
         f.get();
      }
      // The process dies: nothing is finalized. Then the sidecar is lost as well.
      for (TiffPyramidWriter w : store.writers.values()) {
         w.close();
      }
      assertThrows(RuntimeException.class, store::close);
      Files.delete(Paths.get(store.getDiskLocation(), "ome-metadata.ndjson"));

      // Each plane names its own axes, so the files are enough.
      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertFalse(re.isComplete());
      assertEquals(4, re.getAxesSet().size());
      for (int c = 0; c < 2; c++) {
         for (int p = 0; p < 2; p++) {
            int seed = p * 10 + c;
            Map<String, Object> a = axes("position", p, "channel", channels[c]);
            OMEBigTiffImage img = re.getImage(a);
            assertNotNull(img, "missing " + a);
            assertArrayEquals(ramp16(64, seed), (short[]) img.pix, "pixels of " + a);
            assertEquals("{\"seed\":" + seed + "}", img.metadataJson);
            assertNotNull(re.getImage(a, 1));
         }
      }
      re.close();
   }
}
