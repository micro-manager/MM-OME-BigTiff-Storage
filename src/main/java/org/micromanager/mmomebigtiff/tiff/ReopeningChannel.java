package org.micromanager.mmomebigtiff.tiff;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Positioned reads and writes on one file that survive thread interrupts.
 *
 * <p>Java closes a {@link FileChannel} when a thread is interrupted while using it, or uses it
 * with its interrupt flag already set, and the channel then fails for every other thread too. A
 * viewer thread that is cancelled mid-read would in that way stop the writer thread from saving
 * the rest of an acquisition. This class keeps that from happening:
 *
 * <ul>
 *   <li>a thread whose interrupt flag is set is refused before it touches the channel;</li>
 *   <li>if the channel is closed all the same (the interrupt arrived during the operation), the
 *       interrupted thread gets the exception, and the channel is reopened for the next caller;
 *       </li>
 *   <li>any other thread whose operation was cut short by that closure reopens the channel and
 *       repeats it. Every operation here is positioned, so repeating one is safe, also for a
 *       write that was only partly carried out.</li>
 * </ul>
 *
 * <p>After {@link #close} the channel stays closed.
 */
final class ReopeningChannel implements AutoCloseable {

   private static final int MAX_ATTEMPTS = 8;

   private final Path file;
   private final boolean writable;
   private FileChannel channel;
   private boolean closed;

   private ReopeningChannel(Path file, boolean writable, FileChannel channel) {
      this.file = file;
      this.writable = writable;
      this.channel = channel;
   }

   /** Open an existing file for reading. */
   static ReopeningChannel openReadOnly(Path file) throws IOException {
      return new ReopeningChannel(file, false, FileChannel.open(file, StandardOpenOption.READ));
   }

   /** Create (or empty) a file for reading and writing. */
   static ReopeningChannel create(Path file) throws IOException {
      return new ReopeningChannel(file, true, FileChannel.open(file, StandardOpenOption.READ,
            StandardOpenOption.WRITE, StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING));
   }

   /** Exactly {@code len} bytes at {@code pos}; fails if the file ends before that. */
   byte[] readFully(long pos, long len) throws IOException {
      return run(ch -> TiffUtil.readFully(ch, pos, len));
   }

   /** Write all remaining bytes of {@code buf} at {@code pos}. Leaves {@code buf} untouched. */
   void writeFully(ByteBuffer buf, long pos) throws IOException {
      run(ch -> {
         ByteBuffer view = buf.duplicate(); // a repeat after a reopen starts from the beginning
         long at = pos;
         while (view.hasRemaining()) {
            at += ch.write(view, at);
         }
         return null;
      });
   }

   long size() throws IOException {
      return run(FileChannel::size);
   }

   void force(boolean metaData) throws IOException {
      run(ch -> {
         ch.force(metaData);
         return null;
      });
   }

   /** Cut the file to {@code size} bytes (no effect if it is not longer than that). */
   void truncate(long size) throws IOException {
      run(ch -> {
         ch.truncate(size);
         return null;
      });
   }

   @Override
   public synchronized void close() {
      closed = true;
      try {
         channel.close();
      } catch (IOException ignore) {
         // best effort
      }
   }

   private interface Operation<T> {
      T on(FileChannel channel) throws IOException;
   }

   private <T> T run(Operation<T> operation) throws IOException {
      for (int attempt = 1; ; attempt++) {
         if (Thread.currentThread().isInterrupted()) {
            // Refuse here: letting the channel see the interrupt would close it for everyone.
            throw new ClosedByInterruptException();
         }
         FileChannel ch = openChannel();
         try {
            return operation.on(ch);
         } catch (ClosedByInterruptException e) {
            throw e; // this thread was interrupted; the next caller reopens the channel
         } catch (ClosedChannelException e) {
            // Closed under us by another thread's interrupt: reopen and repeat.
            if (isClosed() || attempt >= MAX_ATTEMPTS) {
               throw e;
            }
         }
      }
   }

   private synchronized boolean isClosed() {
      return closed;
   }

   private synchronized FileChannel openChannel() throws IOException {
      if (closed) {
         throw new ClosedChannelException();
      }
      if (!channel.isOpen()) {
         channel = writable
               ? FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)
               : FileChannel.open(file, StandardOpenOption.READ);
      }
      return channel;
   }
}
