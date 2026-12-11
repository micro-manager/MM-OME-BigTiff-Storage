package org.micromanager.mmomebigtiff.tiff;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** Small helpers shared by the TIFF writers and the reader. */
final class TiffUtil {

   private TiffUtil() { }

   /**
    * Read exactly {@code len} bytes at {@code pos}. Fails instead of returning a partly filled
    * (zero-padded) array when the range is not inside the file, so truncated pixel data is
    * reported rather than shown as black.
    */
   static byte[] readFully(FileChannel channel, long pos, long len) throws IOException {
      if (pos < 0 || len < 0 || len > Integer.MAX_VALUE) {
         throw new IOException("Invalid read of " + len + " bytes at offset " + pos);
      }
      ByteBuffer bb = ByteBuffer.allocate((int) len);
      while (bb.hasRemaining()) {
         int n = channel.read(bb, pos + bb.position());
         if (n < 0) {
            throw new EOFException("File ends inside a read of " + len + " bytes at offset "
                  + pos + " (truncated file?)");
         }
      }
      return bb.array();
   }

   /** Pixels per centimetre for a pixel size in micrometres; 0 (uncalibrated) if not positive. */
   static double pixelsPerCm(double pixelSizeUm) {
      return pixelSizeUm > 0 ? 1.0e4 / pixelSizeUm : 0;
   }

   /**
    * A TIFF RATIONAL {@code {numerator, denominator}} for a resolution at a pyramid level, each
    * level halving the resolution. Keeps about six significant digits whatever the magnitude;
    * {@code {1, 1}} when uncalibrated.
    */
   static long[] resolution(double pixelsPerCm, int level) {
      if (!(pixelsPerCm > 0)) {
         return new long[]{1, 1};
      }
      double v = pixelsPerCm / Math.pow(2, level);
      long den = 1;
      while (den < 1_000_000_000L && v * den < 1_000_000) {
         den *= 10;
      }
      long num = Math.round(v * den);
      num = Math.max(1, Math.min(num, Integer.MAX_VALUE));
      return new long[]{num, den};
   }
}
