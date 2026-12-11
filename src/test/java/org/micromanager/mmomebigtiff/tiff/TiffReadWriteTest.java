package org.micromanager.mmomebigtiff.tiff;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.micromanager.mmomebigtiff.Compression;
import org.micromanager.mmomebigtiff.PixelType;

import java.io.EOFException;
import java.io.RandomAccessFile;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Low-level behavior of the TIFF writers, reader and helpers. */
public class TiffReadWriteTest {

   private static short[] ramp16(int n) {
      short[] p = new short[n];
      for (int i = 0; i < n; i++) {
         p[i] = (short) (i * 3);
      }
      return p;
   }

   private static double value(long[] rational) {
      return (double) rational[0] / rational[1];
   }

   @Test
   void resolutionKeepsPrecisionAtAnyMagnitude() {
      // 0.325 um pixels: 30769.23 px/cm, which an integer numerator would round to 30769.
      double perCm = TiffUtil.pixelsPerCm(0.325);
      assertEquals(perCm, value(TiffUtil.resolution(perCm, 0)), perCm * 1e-5);
      assertEquals(perCm / 4, value(TiffUtil.resolution(perCm, 2)), perCm * 1e-5);
      // 2 cm pixels: 0.5 px/cm, which an integer numerator would round up to 1.
      assertEquals(0.5, value(TiffUtil.resolution(TiffUtil.pixelsPerCm(20_000), 0)), 1e-9);
      // Very fine pixels must still fit the 32-bit numerator.
      assertTrue(TiffUtil.resolution(TiffUtil.pixelsPerCm(1e-7), 0)[0] <= Integer.MAX_VALUE);
      // No pixel size: the neutral 1/1.
      assertArrayEquals(new long[]{1, 1}, TiffUtil.resolution(TiffUtil.pixelsPerCm(0), 3));
   }

   @Test
   void readFullyFailsPastEndOfFile(@TempDir Path dir) throws Exception {
      Path file = dir.resolve("short.bin");
      Files.write(file, new byte[100]);
      try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
         assertEquals(40, TiffUtil.readFully(raf.getChannel(), 60, 40).length);
         assertThrows(EOFException.class, () -> TiffUtil.readFully(raf.getChannel(), 60, 41));
      }
   }

   @Test
   void truncatedDeflateDataIsAnErrorNotBlackPixels() {
      byte[] raw = new byte[4096];
      for (int i = 0; i < raw.length; i++) {
         raw[i] = (byte) (i * 31 + i / 7);
      }
      byte[] compressed = TiffPixelCodec.deflate(raw);
      assertArrayEquals(raw, TiffPixelCodec.inflate(compressed, raw.length));
      byte[] cut = Arrays.copyOf(compressed, compressed.length / 2);
      assertThrows(IllegalStateException.class, () -> TiffPixelCodec.inflate(cut, raw.length));
   }

   @Test
   void readerTakesCompressionFromTheFile(@TempDir Path dir) throws Exception {
      for (Compression compression : Compression.values()) {
         Path file = dir.resolve(compression + ".ome.tif");
         TiffPyramidWriter writer = new TiffPyramidWriter(file, PixelType.GRAY16, 2, compression,
               ByteOrder.LITTLE_ENDIAN, 0.5, 0.25);
         writer.writePlane(ramp16(40 * 30), 40, 30, null, null);
         writer.close();
         try (TiffPyramidReader r = TiffPyramidReader.open(file)) {
            assertArrayEquals(ramp16(40 * 30), (short[]) r.readLevel(r.locationByIfd(0), 0),
                  compression.toString());
         }
      }
   }

   @Test
   void unfinalizedPlanesCarryTheirAxesAndMetadata(@TempDir Path dir) throws Exception {
      Path file = dir.resolve("selfdescribing.ome.tif");
      TiffPyramidWriter writer = new TiffPyramidWriter(file, PixelType.GRAY16, 1,
            Compression.NONE, ByteOrder.LITTLE_ENDIAN, 0);
      writer.writePlane(ramp16(64), 8, 8, "{\"n\":0}", "{\"channel\":0}");
      writer.writePlane(ramp16(64), 8, 8, "{}", "{\"channel\":1}"); // short enough to be inline
      writer.writePlane(ramp16(64), 8, 8, null, null);
      writer.close();
      try (TiffPyramidReader r = TiffPyramidReader.open(file)) {
         assertFalse(r.isFinalized());
         assertEquals(3, r.planeCount());
         assertEquals("{\"channel\":0}", r.axesKeyByIfd(0));
         assertEquals("{\"n\":0}", r.metadataByIfd(0));
         assertEquals("{\"channel\":1}", r.axesKeyByIfd(1));
         assertEquals("{}", r.metadataByIfd(1));
         assertNull(r.axesKeyByIfd(2));
         assertNull(r.metadataByIfd(2));
      }
   }

   @Test
   void omeXmlWithADoctypeIsNotParsed(@TempDir Path dir) throws Exception {
      Path secret = dir.resolve("secret.txt");
      Files.write(secret, "top secret".getBytes(StandardCharsets.UTF_8));
      String xml = "<?xml version=\"1.0\"?>\n"
            + "<!DOCTYPE OME [<!ENTITY x SYSTEM \"" + secret.toUri() + "\">]>\n"
            + "<OME><Image ID=\"Image:0\" Name=\"&x;\"><Pixels ID=\"Pixels:0\" "
            + "DimensionOrder=\"XYZCT\" Type=\"uint16\" SizeX=\"8\" SizeY=\"8\" SizeZ=\"1\" "
            + "SizeC=\"1\" SizeT=\"1\"><TiffData IFD=\"0\"/></Pixels></Image></OME>";
      Path file = dir.resolve("doctype.ome.tif");
      TiffPyramidWriter writer = new TiffPyramidWriter(file, PixelType.GRAY16, 1,
            Compression.NONE, ByteOrder.LITTLE_ENDIAN, 0);
      writer.writePlane(ramp16(64), 8, 8, null, null);
      writer.finish(xml.getBytes(StandardCharsets.UTF_8));
      writer.close();
      // The description is refused, so the file is treated like one without OME-XML; its planes
      // are still there.
      try (TiffPyramidReader r = TiffPyramidReader.open(file)) {
         assertFalse(r.isFinalized());
         assertEquals(1, r.planeCount());
      }
   }
}
