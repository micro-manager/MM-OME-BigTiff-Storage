package org.micromanager.mmomebigtiff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Images and tiles that do not fit the dataset are rejected on the caller's thread, before they
 * are queued, and a failed write does not leave later writes or phantom images behind.
 */
public class InputValidationTest {

   private static Map<String, Object> axes(Object... kv) {
      Map<String, Object> a = new HashMap<>();
      for (int i = 0; i < kv.length; i += 2) {
         a.put((String) kv[i], kv[i + 1]);
      }
      return a;
   }

   private static OMEBigTiffStorage channelZStore(Path dir, String name) {
      return new OMEBigTiffStorage(dir.toString(), name, null, new OMEBigTiffStorageConfig()
            .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).build())
            .addAxis(AxisInfo.builder("z").type(DimensionType.SPACE).build()));
   }

   private static void assertRejected(String expectedInMessage, Runnable call) {
      IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call::run);
      assertTrue(e.getMessage().contains(expectedInMessage),
            "expected \"" + expectedInMessage + "\" in: " + e.getMessage());
   }

   @Test
   void putImageRejectsWhatDoesNotFitTheDataset(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = channelZStore(dir, "valid");
      short[] pix = new short[16 * 12];
      store.putImage(pix, null, axes("channel", 0, "z", 0), false, 16, 12, 16).get();

      // An axis the dataset does not have would be ignored and collide with another plane.
      assertRejected("not one of this dataset's axes", () -> store.putImage(pix, null,
            axes("channel", 0, "z", 1, "time", 3), false, 16, 12, 16));
      // The position axis cannot appear after the dataset started as single-position.
      assertRejected("position axis", () -> store.putImage(pix, null,
            axes("channel", 0, "z", 1, "position", 1), false, 16, 12, 16));
      assertRejected("non-negative", () -> store.putImage(pix, null,
            axes("channel", 0, "z", -1), false, 16, 12, 16));
      assertRejected("position of type", () -> store.putImage(pix, null,
            axes("channel", 0, "z", 1.5), false, 16, 12, 16));
      // Pixel array of the wrong length or type; a different image size; a different pixel type.
      assertRejected("length 192", () -> store.putImage(new short[100], null,
            axes("channel", 0, "z", 1), false, 16, 12, 16));
      assertRejected("short[]", () -> store.putImage(new byte[16 * 12], null,
            axes("channel", 0, "z", 1), false, 16, 12, 16));
      assertRejected("differs from the dataset's 16x12", () -> store.putImage(new short[8 * 8],
            null, axes("channel", 0, "z", 1), false, 16, 8, 8));
      assertRejected("pixel type", () -> store.putImage(new byte[16 * 12], null,
            axes("channel", 0, "z", 1), false, 8, 12, 16));
      // Too large for a single strip: rejected by size alone, before anything is allocated.
      assertRejected("too large", () -> store.putImage(new short[1], null,
            axes("channel", 0, "z", 1), false, 16, 30_000, 40_000));

      // None of the rejected images left a trace, and the dataset is still writable.
      assertEquals(1, store.getAxesSet().size());
      assertFalse(store.hasImage(axes("channel", 0, "z", 1)));
      store.putImage(pix, null, axes("channel", 0, "z", 1), false, 16, 12, 16).get();
      store.checkForWritingException();
      store.close();
      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertEquals(2, re.getAxesSet().size());
      re.close();
   }

   @Test
   void positionAxisDeclaredInConfigAllowsFirstImageWithoutIt(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "pos", null,
            new OMEBigTiffStorageConfig()
                  .addAxis(AxisInfo.builder("position").type(DimensionType.POSITION).build())
                  .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).build()));
      short[] p0 = new short[64];
      short[] p1 = new short[64];
      p1[0] = 7;
      store.putImage(p0, null, axes("channel", 0), false, 16, 8, 8).get();
      store.putImage(p1, null, axes("channel", 0, "position", 1), false, 16, 8, 8).get();
      store.close();
      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertArrayEquals(p0, (short[]) re.getImage(axes("channel", 0)).pix);
      assertArrayEquals(p1, (short[]) re.getImage(axes("channel", 0, "position", 1)).pix);
      re.close();
   }

   @Test
   void putTileRejectsWhatDoesNotFitTheGrid(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "tiles", null,
            new OMEBigTiffStorageConfig()
                  .fullPlaneSize(100, 60)
                  .tileSize(32, 32)
                  .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).count(2)
                        .build()));
      short[] tile = new short[32 * 32];
      store.putTile(tile, null, axes("channel", 0), 0, 0, false, 16).get();

      assertRejected("length 1024", () -> store.putTile(new short[100], null,
            axes("channel", 0), 1, 0, false, 16));
      assertRejected("outside the 4x2 tile grid", () -> store.putTile(tile, null,
            axes("channel", 0), 4, 0, false, 16));
      assertRejected("outside the 4x2 tile grid", () -> store.putTile(tile, null,
            axes("channel", 0), 0, -1, false, 16));
      assertRejected("outside the declared plane grid", () -> store.putTile(tile, null,
            axes("channel", 2), 0, 0, false, 16));
      assertRejected("not one of this dataset's axes", () -> store.putTile(tile, null,
            axes("channel", 0, "z", 1), 0, 0, false, 16));

      assertEquals(1, store.getAxesSet().size());
      store.checkForWritingException();
      store.close();
   }

   @Test
   void invalidMetadataFailsTheImageAndStopsLaterWrites(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "badmeta", null,
            new OMEBigTiffStorageConfig()
                  .addAxis(AxisInfo.builder("time").type(DimensionType.TIME).build()));
      short[] pix = new short[64];
      store.putImage(pix, "{\"ok\":1}", axes("time", 0), false, 16, 8, 8).get();

      Future<Void> bad = store.putImage(pix, "{not json", axes("time", 1), false, 16, 8, 8);
      // Queued right behind the failure, or refused outright if it has already been recorded.
      Future<Void> behind = null;
      try {
         behind = store.putImage(pix, null, axes("time", 2), false, 16, 8, 8);
      } catch (RuntimeException alreadyFailed) {
         // equally acceptable
      }
      assertThrows(ExecutionException.class, bad::get);
      if (behind != null) {
         assertThrows(ExecutionException.class, behind::get);
      }
      assertThrows(Exception.class, store::checkForWritingException);
      assertThrows(RuntimeException.class,
            () -> store.putImage(pix, null, axes("time", 3), false, 16, 8, 8));

      // Neither the failed image nor the one behind it is advertised or readable.
      assertFalse(store.hasImage(axes("time", 1)));
      assertNull(store.getImage(axes("time", 2)));
      assertEquals(1, store.getAxesSet().size());
      store.close();

      // The file holds exactly the image written before the failure, and is a finalized file.
      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertTrue(re.isComplete());
      assertEquals(1, re.getAxesSet().size());
      assertNotNull(re.getImage(axes("time", 0)));
      re.close();
   }

   @Test
   void queryingAnUnknownStringValueDoesNotClaimAnIndex(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "strings", null,
            new OMEBigTiffStorageConfig()
                  .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).build()));
      short[] pix = new short[64];
      Path descriptor = Paths.get(store.getDiskLocation(), "mm-bigtiff.json");
      store.putImage(pix, null, axes("channel", "DAPI"), false, 16, 8, 8).get();
      assertFalse(store.hasImage(axes("channel", "Cy5")));
      assertNull(store.getImage(axes("channel", "Cy5")));
      store.putImage(pix, null, axes("channel", "FITC"), false, 16, 8, 8).get();

      // Each new value is in the descriptor as soon as it is used, in order of first use, so an
      // interrupted acquisition can be reloaded with the same value-to-index mapping.
      String json = new String(Files.readAllBytes(descriptor), StandardCharsets.UTF_8);
      assertTrue(json.contains("\"axisValues\":{\"channel\":[\"DAPI\",\"FITC\"]}"), json);
      store.close();
   }
}
