package org.micromanager.mmomebigtiff.tiff;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReopeningChannelTest {

   private static byte[] block(int seed, int length) {
      byte[] b = new byte[length];
      for (int i = 0; i < length; i++) {
         b[i] = (byte) (seed * 31 + i);
      }
      return b;
   }

   @Test
   void interruptedThreadIsRefusedAndOthersCarryOn(@TempDir Path dir) throws Exception {
      try (ReopeningChannel ch = ReopeningChannel.create(dir.resolve("f.bin"))) {
         ch.writeFully(ByteBuffer.wrap(block(1, 1000)), 0);
         AtomicReference<Throwable> thrown = new AtomicReference<>();
         Thread t = new Thread(() -> {
            Thread.currentThread().interrupt();
            try {
               ch.readFully(0, 1000);
            } catch (Throwable e) {
               thrown.set(e);
            }
         });
         t.start();
         t.join();
         assertTrue(thrown.get() instanceof ClosedByInterruptException, "got " + thrown.get());

         assertArrayEquals(block(1, 1000), ch.readFully(0, 1000));
         ch.writeFully(ByteBuffer.wrap(block(2, 1000)), 1000);
         assertArrayEquals(block(2, 1000), ch.readFully(1000, 1000));
         assertEquals(2000, ch.size());
      }
   }

   @Test
   void channelClosedByAnInterruptMidReadIsReopened(@TempDir Path dir) throws Exception {
      int blockSize = 256 * 1024; // large enough that interrupts often land inside a read
      try (ReopeningChannel ch = ReopeningChannel.create(dir.resolve("f.bin"))) {
         ch.writeFully(ByteBuffer.wrap(block(0, blockSize)), 0);
         AtomicBoolean stop = new AtomicBoolean();
         AtomicReference<Throwable> unexpected = new AtomicReference<>();
         Thread reader = new Thread(() -> {
            while (!stop.get()) {
               try {
                  ch.readFully(0, blockSize);
               } catch (ClosedByInterruptException expected) {
                  // this thread was interrupted
               } catch (Throwable e) {
                  unexpected.set(e);
               }
               Thread.interrupted();
            }
         });
         reader.start();
         for (int i = 1; i <= 300; i++) {
            reader.interrupt();
            ch.writeFully(ByteBuffer.wrap(block(i, blockSize)), (long) i * blockSize);
            assertArrayEquals(block(i, blockSize), ch.readFully((long) i * blockSize, blockSize));
         }
         stop.set(true);
         reader.join();
         assertNull(unexpected.get());
         for (int i = 0; i <= 300; i += 37) {
            assertArrayEquals(block(i, blockSize), ch.readFully((long) i * blockSize, blockSize));
         }
      }
   }

   @Test
   void staysClosedAfterClose(@TempDir Path dir) throws IOException {
      ReopeningChannel ch = ReopeningChannel.create(dir.resolve("f.bin"));
      ch.writeFully(ByteBuffer.wrap(block(1, 10)), 0);
      ch.close();
      assertThrows(ClosedChannelException.class, () -> ch.readFully(0, 10));
      assertThrows(ClosedChannelException.class,
            () -> ch.writeFully(ByteBuffer.wrap(block(2, 10)), 0));
      assertThrows(ClosedChannelException.class, () -> ch.truncate(0));

      try (ReopeningChannel readOnly = ReopeningChannel.openReadOnly(dir.resolve("f.bin"))) {
         assertArrayEquals(block(1, 10), readOnly.readFully(0, 10));
      }
   }
}
