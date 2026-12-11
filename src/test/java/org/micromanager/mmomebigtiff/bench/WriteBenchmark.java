package org.micromanager.mmomebigtiff.bench;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.micromanager.mmomebigtiff.AxisInfo;
import org.micromanager.mmomebigtiff.Compression;
import org.micromanager.mmomebigtiff.DimensionType;
import org.micromanager.mmomebigtiff.OMEBigTiffStorage;
import org.micromanager.mmomebigtiff.OMEBigTiffStorageConfig;

/**
 * Throughput benchmark; not a test (run it by hand before and after a performance change).
 *
 * <pre>
 *   mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
 *   java -Xmx4g -cp "target/classes;target/test-classes;$(cat target/cp.txt)" \
 *        org.micromanager.mmomebigtiff.bench.WriteBenchmark &lt;scratch dir&gt; [megabytes per case]
 * </pre>
 *
 * <p>Each case writes 16-bit camera-like frames (a smooth background plus noise, so Deflate has
 * realistic work to do) and reports megabytes of raw pixels per second, including finishing the
 * dataset. The first line is a plain sequential file write of the same volume, as a ceiling for
 * what the disk allows. Results depend on the disk and on what else it is doing; compare runs on
 * the same machine only.
 */
public final class WriteBenchmark {

   private static final String META =
         "{\"Camera\":\"Bench\",\"Exposure-ms\":10.0,\"XPositionUm\":1234.5,\"YPositionUm\":-88.25,"
               + "\"ZPositionUm\":12.5,\"ElapsedTime-ms\":123456,\"Binning\":\"1x1\"}";

   private final Path scratch;
   private final long megabytes;

   private WriteBenchmark(Path scratch, long megabytes) {
      this.scratch = scratch;
      this.megabytes = megabytes;
   }

   public static void main(String[] args) throws Exception {
      if (args.length < 1) {
         System.err.println("usage: WriteBenchmark <scratch dir> [megabytes per case]");
         return;
      }
      long mb = args.length > 1 ? Long.parseLong(args[1]) : 2000;
      WriteBenchmark b = new WriteBenchmark(Paths.get(args[0]), mb);
      Files.createDirectories(b.scratch);
      b.rawFileWrite();
      b.planes("2048x2048, 1 level, uncompressed", 2048, 1, Compression.NONE, 1, mb);
      b.planes("2048x2048, 4 levels, uncompressed", 2048, 4, Compression.NONE, 1, mb);
      b.planes("2048x2048, 1 level, Deflate", 2048, 1, Compression.DEFLATE, 1, mb / 4);
      b.planes("2048x2048, 4 levels, Deflate", 2048, 4, Compression.DEFLATE, 1, mb / 4);
      b.planes("512x512, 5 levels, uncompressed, one file per image", 512, 5, Compression.NONE,
            0, mb / 4);
      b.planes("64x64, 1 level, uncompressed (small-frame overhead)", 64, 1, Compression.NONE,
            1, mb / 20);
      b.tiled("tiled 512 px tiles, 4 levels, uncompressed", Compression.NONE, mb / 2);
      b.tiled("tiled 512 px tiles, 4 levels, Deflate", Compression.DEFLATE, mb / 4);
   }

   // -------------------------------------------------------------------------
   // Cases
   // -------------------------------------------------------------------------

   /** A plain sequential write of the same volume: the ceiling the disk allows. */
   private void rawFileWrite() throws IOException {
      Path f = scratch.resolve("raw.bin");
      byte[] frame = new byte[2048 * 2048 * 2];
      new Random(1).nextBytes(frame);
      long frames = megabytes * 1_000_000L / frame.length;
      long t0 = System.nanoTime();
      try (FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE,
            StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
         for (long i = 0; i < frames; i++) {
            ByteBuffer bb = ByteBuffer.wrap(frame);
            while (bb.hasRemaining()) {
               ch.write(bb);
            }
         }
         ch.force(true);
      }
      report("plain file write (ceiling)", frames, frames * frame.length, t0, t0);
      Files.delete(f);
   }

   /**
    * Untiled images of {@code size} x {@code size}.
    *
    * @param imagesPerPosition images in each position file; 0 puts every image in a file of its
    *                          own (as the Explorer does with its tiles)
    */
   private void planes(String name, int size, int levels, Compression compression,
                       int imagesPerPosition, long mb) throws Exception {
      Path dir = freshDir();
      short[][] frames = frames(size, size, 8);
      long count = Math.max(8, mb * 1_000_000L / (2L * size * size));
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .numResolutionLevels(levels)
            .compression(compression)
            .axes(Arrays.asList(
                  AxisInfo.builder("position").type(DimensionType.POSITION).build(),
                  AxisInfo.builder("time").type(DimensionType.TIME).build()));
      long t0 = System.nanoTime();
      OMEBigTiffStorage s = new OMEBigTiffStorage(dir.toString(), "bench", "{}", cfg);
      for (int i = 0; i < count; i++) {
         Map<String, Object> axes = new HashMap<>();
         axes.put("position", imagesPerPosition == 0 ? i : 0);
         axes.put("time", imagesPerPosition == 0 ? 0 : i);
         s.putImage(frames[i % frames.length], META, axes, false, 16, size, size);
      }
      long queued = System.nanoTime();
      s.finishedWriting();
      s.checkForWritingException();
      report(name, count, count * 2L * size * size, t0, queued);
      s.closeAndWait();
      deleteTree(dir);
   }

   /** One tiled plane written tile by tile, finished (pyramid built), then read back by region. */
   private void tiled(String name, Compression compression, long mb) throws Exception {
      Path dir = freshDir();
      int tile = 512;
      int across = (int) Math.max(4, Math.round(Math.sqrt(mb * 1_000_000.0 / (2.0 * tile * tile))));
      short[][] tiles = frames(tile, tile, 8);
      OMEBigTiffStorageConfig cfg = new OMEBigTiffStorageConfig()
            .numResolutionLevels(4)
            .compression(compression)
            .fullPlaneSize((long) across * tile, (long) across * tile)
            .tileSize(tile, tile)
            .axes(Arrays.asList(
                  AxisInfo.builder("channel").type(DimensionType.CHANNEL).count(1).build()));
      Map<String, Object> axes = new HashMap<>();
      axes.put("channel", 0);
      long count = (long) across * across;
      long t0 = System.nanoTime();
      OMEBigTiffStorage s = new OMEBigTiffStorage(dir.toString(), "bench", "{}", cfg);
      int n = 0;
      for (int r = 0; r < across; r++) {
         for (int c = 0; c < across; c++) {
            s.putTile(tiles[n++ % tiles.length], META, axes, c, r, false, 16);
         }
      }
      long queued = System.nanoTime();
      s.finishedWriting();
      s.checkForWritingException();
      report(name + " (" + across + "x" + across + " tiles)", count, count * 2L * tile * tile,
            t0, queued);

      // Viewer-like reads: a 1024x1024 window at each level, panned across the plane.
      long r0 = System.nanoTime();
      int reads = 0;
      for (int level = 0; level < 4; level++) {
         long levelSize = ((long) across * tile) >> level;
         int win = (int) Math.min(1024, levelSize);
         for (int i = 0; i < 100; i++) {
            long x = (i * 37L * tile / 7) % (levelSize - win + 1);
            long y = (i * 53L * tile / 11) % (levelSize - win + 1);
            s.getRegion(axes, level, x, y, win, win);
            reads++;
         }
      }
      System.out.printf("    %d region reads of up to 1024x1024: %.2f ms each%n", reads,
            (System.nanoTime() - r0) / 1e6 / reads);
      s.closeAndWait();
      deleteTree(dir);
   }

   // -------------------------------------------------------------------------
   // Helpers
   // -------------------------------------------------------------------------

   private static void report(String name, long images, long rawBytes, long t0, long queued) {
      long now = System.nanoTime();
      double total = (now - t0) / 1e9;
      System.out.printf("%-62s %7.0f MB/s  %7.0f img/s  (%d images, %.1f s, finish %.1f s)%n",
            name, rawBytes / 1e6 / total, images / total, images, total, (now - queued) / 1e9);
   }

   /** Camera-like frames: a smooth gradient plus a few bits of noise. */
   private static short[][] frames(int w, int h, int count) {
      Random rnd = new Random(42);
      short[][] out = new short[count][w * h];
      for (int f = 0; f < count; f++) {
         for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
               int smooth = 400 + (x * 600) / w + (y * 300) / h;
               out[f][y * w + x] = (short) (smooth + rnd.nextInt(64));
            }
         }
      }
      return out;
   }

   private int caseNumber;

   private Path freshDir() throws IOException {
      Path dir = scratch.resolve("case" + (caseNumber++));
      deleteTree(dir);
      return dir;
   }

   private static void deleteTree(Path dir) throws IOException {
      if (!Files.exists(dir)) {
         return;
      }
      Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
         @Override
         public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
            Files.delete(f);
            return FileVisitResult.CONTINUE;
         }

         @Override
         public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
            Files.delete(d);
            return FileVisitResult.CONTINUE;
         }
      });
   }
}
