package org.micromanager.mmomebigtiff;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A reader thread that is interrupted (as Micro-Manager does to its viewer threads) must not
 * take the file down with it: Java closes a file channel when a thread using it is interrupted,
 * and that channel is shared with the writer thread and with every other reader.
 */
class InterruptTest {

   private static final int W = 48;
   private static final int H = 36;

   private static short[] image(int seed) {
      short[] p = new short[W * H];
      for (int i = 0; i < p.length; i++) {
         p[i] = (short) (seed * 257 + i * 3);
      }
      return p;
   }

   private static Map<String, Object> axes(int time) {
      Map<String, Object> a = new HashMap<>();
      a.put("time", time);
      return a;
   }

   private static OMEBigTiffStorage newStore(Path dir, String name) {
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .numResolutionLevels(2)
            .addAxis(AxisInfo.builder("time").type(DimensionType.TIME).build());
      return new OMEBigTiffStorage(dir.toString(), name, null, cfg);
   }

   /** Run {@code read} on a thread whose interrupt flag is already set; return what it threw. */
   private static Throwable readWhileInterrupted(Runnable read) throws InterruptedException {
      AtomicReference<Throwable> thrown = new AtomicReference<>();
      Thread t = new Thread(() -> {
         Thread.currentThread().interrupt();
         try {
            read.run();
         } catch (Throwable e) {
            thrown.set(e);
         }
      });
      t.start();
      t.join();
      return thrown.get();
   }

   private static void assertAllReadBack(String location, int count) {
      OMEBigTiffStorage re = OMEBigTiffStorage.load(location);
      assertTrue(re.isComplete());
      for (int t = 0; t < count; t++) {
         OMEBigTiffImage img = re.getImage(axes(t));
         assertNotNull(img, "missing time " + t);
         assertArrayEquals(image(t), (short[]) img.pix, "time " + t);
      }
      re.close();
   }

   @Test
   void interruptedReadDoesNotStopTheAcquisition(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = newStore(dir, "interrupted");
      for (int t = 0; t < 5; t++) {
         store.putImage(image(t), null, axes(t), false, 16, H, W).get(); // on disk
      }
      Throwable thrown = readWhileInterrupted(() -> store.getImage(axes(2)));
      assertNotNull(thrown, "an interrupted read fails for the interrupted thread");

      // Everyone else carries on: reads, further writes, and finishing the dataset.
      assertArrayEquals(image(2), (short[]) store.getImage(axes(2)).pix);
      for (int t = 5; t < 10; t++) {
         store.putImage(image(t), null, axes(t), false, 16, H, W).get();
      }
      store.finishedWriting();
      store.checkForWritingException();
      store.close();
      assertAllReadBack(store.getDiskLocation(), 10);
   }

   @Test
   void readerInterruptedRepeatedlyWhileWriting(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = newStore(dir, "stress");
      store.putImage(image(0), null, axes(0), false, 16, H, W).get();
      AtomicBoolean stop = new AtomicBoolean();
      AtomicReference<Throwable> wrongPixels = new AtomicReference<>();
      Thread reader = new Thread(() -> {
         while (!stop.get()) {
            try {
               OMEBigTiffImage img = store.getImage(axes(0));
               if (img != null) {
                  assertArrayEquals(image(0), (short[]) img.pix);
               }
            } catch (AssertionError e) {
               wrongPixels.set(e);
            } catch (RuntimeException interruptedRead) {
               // expected now and then
            }
            Thread.interrupted(); // clear the flag and read again
         }
      });
      reader.start();
      int count = 400;
      List<Future<Void>> futures = new ArrayList<>();
      for (int t = 1; t < count; t++) {
         futures.add(store.putImage(image(t), null, axes(t), false, 16, H, W));
         reader.interrupt(); // lands before, during or after one of the reader's file reads
      }
      for (Future<Void> f : futures) {
         f.get(); // no write may have failed
      }
      stop.set(true);
      reader.join();
      assertEquals(null, wrongPixels.get());
      store.finishedWriting();
      store.checkForWritingException();
      store.close();
      assertAllReadBack(store.getDiskLocation(), count);
   }

   @Test
   void interruptedRegionReadDoesNotStopTiledWriting(@TempDir Path dir) throws Exception {
      int tile = 64;
      int across = 4;
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .fullPlaneSize(across * tile, across * tile)
            .tileSize(tile, tile)
            .numResolutionLevels(2)
            .addAxis(AxisInfo.builder("channel").type(DimensionType.CHANNEL).count(1).build());
      OMEBigTiffStorage store = new OMEBigTiffStorage(dir.toString(), "tiled", null, cfg);
      Map<String, Object> a = new HashMap<>();
      a.put("channel", 0);
      short[] full = new short[across * tile * across * tile];
      for (int tr = 0; tr < across; tr++) {
         for (int tc = 0; tc < across; tc++) {
            short[] t = new short[tile * tile];
            for (int y = 0; y < tile; y++) {
               for (int x = 0; x < tile; x++) {
                  short v = (short) (tc * 1000 + tr * 100 + x + y);
                  t[y * tile + x] = v;
                  full[(tr * tile + y) * across * tile + tc * tile + x] = v;
               }
            }
            store.putTile(t, null, a, tc, tr, false, 16).get();
            if (tr == 1 && tc == 1) {
               Throwable thrown = readWhileInterrupted(
                     () -> store.getRegion(a, 0, 10, 10, 100, 100));
               assertNotNull(thrown);
            }
         }
      }
      store.finishedWriting();
      store.checkForWritingException();
      store.close();

      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      assertArrayEquals(full, (short[]) re.getImage(a, 0).pix);
      assertNotNull(re.getImage(a, 1), "the pyramid was built");
      re.close();
   }

   @Test
   void interruptedReadLeavesAReopenedDatasetReadable(@TempDir Path dir) throws Exception {
      OMEBigTiffStorage store = newStore(dir, "reopened");
      for (int t = 0; t < 3; t++) {
         store.putImage(image(t), "{\"t\":" + t + "}", axes(t), false, 16, H, W);
      }
      store.finishedWriting();
      store.close();

      OMEBigTiffStorage re = OMEBigTiffStorage.load(store.getDiskLocation());
      Throwable thrown = readWhileInterrupted(() -> re.getImage(axes(1)));
      assertNotNull(thrown);
      for (int t = 0; t < 3; t++) {
         OMEBigTiffImage img = re.getImage(axes(t));
         assertArrayEquals(image(t), (short[]) img.pix);
         assertEquals("{\"t\":" + t + "}", img.metadataJson);
      }
      re.close();
   }
}
