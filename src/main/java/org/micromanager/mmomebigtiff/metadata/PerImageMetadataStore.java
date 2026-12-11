package org.micromanager.mmomebigtiff.metadata;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-image metadata stored as an append-only NDJSON sidecar
 * ({@code ome-metadata.ndjson}): one line {@code {"axes":{...},"meta":<json>}} per image.
 *
 * <p>Only an index is kept in memory: for each axes key, where that image's metadata lies in the
 * sidecar. The metadata itself is read from the file when asked for, so memory use does not grow
 * with the size of the metadata (a long time-lapse would otherwise hold gigabytes of it).
 *
 * <p>While writing, metadata is readable the instant an image is queued: {@link #put} holds the
 * JSON in memory until the writer thread has appended its line ({@link #append}), after which
 * only the file location is kept. Once it is in the file, the metadata is returned as the
 * compact JSON stored there, which is equivalent to but not necessarily character-for-character
 * what was passed in. The file is append-only, which keeps it crash-tolerant and safe to tail
 * while writing.
 *
 * <p>Per-image metadata is also embedded in each plane's TIFF private tag by the writer, so a
 * standalone TIFF file is self-describing.
 */
public final class PerImageMetadataStore implements AutoCloseable {

   private static final ObjectMapper MAPPER = new ObjectMapper();
   private static final TypeReference<Map<String, Object>> MAP_TYPE =
         new TypeReference<Map<String, Object>>() { };
   private static final String FILE_NAME = "ome-metadata.ndjson";
   private static final byte[] AXES_PREFIX = "{\"axes\":".getBytes(StandardCharsets.UTF_8);
   private static final byte[] META_PREFIX = ",\"meta\":".getBytes(StandardCharsets.UTF_8);
   private static final byte[] NULL_BYTES = "null".getBytes(StandardCharsets.UTF_8);
   private static final int SCAN_CHUNK = 1 << 20;

   /** Index value for an image whose metadata is null. */
   private static final Object NO_METADATA = new Object();

   /** Index value for metadata that is in the sidecar: where its JSON starts and how long. */
   private static final class Slot {
      final long position;
      final int length;

      Slot(long position, int length) {
         this.position = position;
         this.length = length;
      }
   }

   /** One sidecar line, built by {@link #formatLine} and written by {@link #append}. */
   public static final class Line {
      private final byte[] bytes; // the line, including its terminating newline
      private final int metaStart; // offset of the metadata JSON within the line; -1 if null
      private final int metaLength;
      private final String metadataJson; // as passed in, to match against the queued value

      private Line(byte[] bytes, int metaStart, int metaLength, String metadataJson) {
         this.bytes = bytes;
         this.metaStart = metaStart;
         this.metaLength = metaLength;
         this.metadataJson = metadataJson;
      }
   }

   private final Path file;
   // axesKey -> String (queued, not in the file yet), Slot (in the file) or NO_METADATA.
   private final Map<String, Object> byKey = new ConcurrentHashMap<>();
   private final List<String> loadedOrder = new ArrayList<>(); // sidecar lines, read-only mode
   private FileChannel writeChannel; // null in read-only mode
   private long writePosition;
   // Reads use their own channel: a reader thread that is interrupted mid-read closes the channel
   // it was using, which must not be the one the writer appends through.
   private FileChannel readChannel;
   private boolean closed;

   private PerImageMetadataStore(Path file, boolean writable) {
      this.file = file;
      if (writable) {
         try {
            this.writeChannel = FileChannel.open(file, StandardOpenOption.CREATE,
                  StandardOpenOption.WRITE);
            this.writePosition = writeChannel.size();
         } catch (IOException e) {
            throw new UncheckedIOException(e);
         }
      }
   }

   /** Open for writing (creates/appends the sidecar). */
   public static PerImageMetadataStore createWritable(Path datasetRoot) {
      return new PerImageMetadataStore(datasetRoot.resolve(FILE_NAME), true);
   }

   /** Open for reading; indexes any existing sidecar. */
   public static PerImageMetadataStore openReadOnly(Path datasetRoot) {
      PerImageMetadataStore s = new PerImageMetadataStore(datasetRoot.resolve(FILE_NAME), false);
      s.load();
      return s;
   }

   /**
    * Record per-image metadata in memory (readable immediately). Call {@link #append}
    * afterwards — typically from the writer thread — to persist it and release the memory.
    *
    * @param axesKey      canonical serialized axes key
    * @param metadataJson per-image metadata JSON (may be null)
    */
   public void put(String axesKey, String metadataJson) {
      byKey.put(axesKey, queuedValue(metadataJson));
   }

   private static Object queuedValue(String metadataJson) {
      return metadataJson == null || "null".equals(metadataJson) ? NO_METADATA : metadataJson;
   }

   /**
    * Build the NDJSON line for one image without writing it. Doing this before the image's
    * pixels are written means invalid metadata JSON fails the image as a whole, rather than
    * leaving a plane in the file with no line in the sidecar.
    *
    * @param axes         the axes map (stored for round-trip)
    * @param metadataJson per-image metadata JSON (may be null)
    * @throws UncheckedIOException if {@code metadataJson} is not valid JSON
    */
   public Line formatLine(Map<String, Object> axes, String metadataJson) {
      try {
         byte[] axesBytes = MAPPER.writeValueAsBytes(axes);
         JsonNode node = metadataJson == null ? null : MAPPER.readTree(metadataJson);
         boolean isNull = node == null || node.isNull() || node.isMissingNode();
         byte[] metaBytes = isNull ? NULL_BYTES : MAPPER.writeValueAsBytes(node);
         int metaStart = AXES_PREFIX.length + axesBytes.length + META_PREFIX.length;
         ByteBuffer buf = ByteBuffer.allocate(metaStart + metaBytes.length + 2);
         buf.put(AXES_PREFIX).put(axesBytes).put(META_PREFIX).put(metaBytes);
         buf.put((byte) '}').put((byte) '\n');
         return new Line(buf.array(), isNull ? -1 : metaStart, metaBytes.length, metadataJson);
      } catch (IOException e) {
         throw new UncheckedIOException("Per-image metadata is not valid JSON", e);
      }
   }

   /**
    * Append a line built by {@link #formatLine} to the sidecar. From then on the image's
    * metadata is read from the file rather than held in memory. No-op in read-only mode.
    *
    * @param axesKey the key the image was recorded under with {@link #put}
    */
   public synchronized void append(String axesKey, Line line) {
      if (writeChannel == null) {
         return;
      }
      long lineStart = writePosition;
      try {
         ByteBuffer buf = ByteBuffer.wrap(line.bytes);
         while (buf.hasRemaining()) {
            writePosition += writeChannel.write(buf, writePosition);
         }
      } catch (IOException e) {
         throw new UncheckedIOException(e);
      }
      Object onDisk = line.metaStart < 0 ? NO_METADATA
            : new Slot(lineStart + line.metaStart, line.metaLength);
      // Only if the index still shows this image: a newer image with the same axes may already
      // be queued, and its metadata is then the current one.
      byKey.replace(axesKey, queuedValue(line.metadataJson), onDisk);
   }

   /** Forget an image recorded with {@link #put} whose write failed. */
   public void remove(String axesKey) {
      byKey.remove(axesKey);
   }

   /** Metadata JSON for the given key, or null if none recorded. */
   public String get(String axesKey) {
      Object v = byKey.get(axesKey);
      if (v == null || v == NO_METADATA) {
         return null;
      }
      if (v instanceof String) {
         return (String) v;
      }
      return read((Slot) v);
   }

   public boolean has(String axesKey) {
      return byKey.containsKey(axesKey);
   }

   /** Unmodifiable view of every recorded axes key (serialized form). */
   public Set<String> keySet() {
      return Collections.unmodifiableSet(byKey.keySet());
   }

   /**
    * The axes key of every line read from the sidecar when it was opened read-only, in file
    * order and including repeats. Because the writer appends one line per plane as it is
    * written, the Nth entry for a position is the Nth plane (IFD) of that position's file,
    * which is how planes are located in a file that was never finalized.
    */
   public List<String> loadedKeysInFileOrder() {
      return Collections.unmodifiableList(loadedOrder);
   }

   // -------------------------------------------------------------------------
   // Reading metadata back from the file
   // -------------------------------------------------------------------------

   private String read(Slot slot) {
      try {
         FileChannel shared = sharedReadChannel();
         if (shared == null) {
            // After close(): read through a channel of our own, so no handle is left open.
            try (FileChannel own = FileChannel.open(file, StandardOpenOption.READ)) {
               return read(own, slot);
            }
         }
         try {
            return read(shared, slot);
         } catch (ClosedChannelException e) {
            // Closed under us: by close(), or by another reader thread being interrupted.
            if (Thread.currentThread().isInterrupted()) {
               throw e;
            }
            try (FileChannel own = FileChannel.open(file, StandardOpenOption.READ)) {
               return read(own, slot);
            }
         }
      } catch (IOException e) {
         throw new UncheckedIOException("Failed to read per-image metadata from " + file, e);
      }
   }

   private synchronized FileChannel sharedReadChannel() throws IOException {
      if (closed) {
         return null;
      }
      if (readChannel == null || !readChannel.isOpen()) {
         readChannel = FileChannel.open(file, StandardOpenOption.READ);
      }
      return readChannel;
   }

   private static String read(FileChannel channel, Slot slot) throws IOException {
      ByteBuffer buf = ByteBuffer.allocate(slot.length);
      while (buf.hasRemaining()) {
         if (channel.read(buf, slot.position + buf.position()) < 0) {
            throw new IOException("Per-image metadata sidecar is shorter than its index says");
         }
      }
      return new String(buf.array(), StandardCharsets.UTF_8);
   }

   // -------------------------------------------------------------------------
   // Indexing an existing sidecar
   // -------------------------------------------------------------------------

   private void load() {
      if (!Files.exists(file)) {
         return;
      }
      try (InputStream in = Files.newInputStream(file)) {
         byte[] chunk = new byte[SCAN_CHUNK];
         byte[] line = new byte[8192];
         int lineLength = 0;
         long lineStart = 0;
         long chunkStart = 0;
         int n;
         while ((n = in.read(chunk)) > 0) {
            int from = 0;
            for (int i = 0; i < n; i++) {
               if (chunk[i] != '\n') {
                  continue;
               }
               line = appendTo(line, lineLength, chunk, from, i - from);
               lineLength += i - from;
               if (!indexLine(line, lineLength, lineStart)) {
                  return;
               }
               lineLength = 0;
               lineStart = chunkStart + i + 1;
               from = i + 1;
            }
            line = appendTo(line, lineLength, chunk, from, n - from);
            lineLength += n - from;
            chunkStart += n;
         }
         indexLine(line, lineLength, lineStart); // a last line without a newline
      } catch (IOException e) {
         throw new UncheckedIOException(e);
      }
   }

   private static byte[] appendTo(byte[] line, int lineLength, byte[] src, int from, int count) {
      if (lineLength + count > line.length) {
         line = Arrays.copyOf(line, Math.max(line.length * 2, lineLength + count));
      }
      System.arraycopy(src, from, line, lineLength, count);
      return line;
   }

   /**
    * Index one sidecar line that starts at file offset {@code lineStart}.
    *
    * @return false if the line is malformed. Lines are appended whole and in order, so that is
    *         the torn tail of an interrupted acquisition: everything before it is valid and
    *         nothing follows.
    */
   @SuppressWarnings("deprecation") // getTokenLocation: its replacement needs Jackson 2.13+
   private boolean indexLine(byte[] line, int length, long lineStart) {
      while (length > 0 && line[length - 1] <= ' ') {
         length--;
      }
      if (length == 0) {
         return true; // blank line
      }
      Map<String, Object> axes = null;
      int metaStart = -1;
      boolean metaIsNull = true;
      boolean metaIsLast = false;
      try (JsonParser p = MAPPER.getFactory().createParser(line, 0, length)) {
         if (p.nextToken() != JsonToken.START_OBJECT) {
            return false;
         }
         while (p.nextToken() == JsonToken.FIELD_NAME) {
            String name = p.getCurrentName();
            JsonToken value = p.nextToken();
            metaIsLast = false;
            if ("axes".equals(name) && value == JsonToken.START_OBJECT) {
               axes = MAPPER.readValue(p, MAP_TYPE);
            } else if ("meta".equals(name)) {
               metaStart = (int) p.getTokenLocation().getByteOffset();
               metaIsNull = value == JsonToken.VALUE_NULL;
               metaIsLast = true;
               p.skipChildren();
            } else {
               p.skipChildren();
            }
         }
         if (p.getCurrentToken() != JsonToken.END_OBJECT || p.nextToken() != null) {
            return false;
         }
      } catch (IOException | RuntimeException e) {
         return false;
      }
      if (axes == null) {
         return false;
      }
      String key = org.micromanager.mmomebigtiff.AxesKey.serialize(axes);
      Object value;
      if (metaStart < 0 || metaIsNull) {
         value = NO_METADATA;
      } else if (metaIsLast) {
         // The metadata runs up to the brace that closes the line.
         int end = length - 1;
         while (end > metaStart && line[end - 1] <= ' ') {
            end--;
         }
         value = new Slot(lineStart + metaStart, end - metaStart);
      } else {
         // Not a line of ours (fields in another order): keep its metadata in memory.
         try {
            value = MAPPER.writeValueAsString(MAPPER.readTree(line, 0, length).get("meta"));
         } catch (IOException e) {
            return false;
         }
      }
      byKey.put(key, value);
      loadedOrder.add(key);
      return true;
   }

   @Override
   public synchronized void close() {
      closed = true;
      IOException failure = null;
      if (writeChannel != null) {
         try {
            writeChannel.close();
         } catch (IOException e) {
            failure = e;
         }
         writeChannel = null;
      }
      if (readChannel != null) {
         try {
            readChannel.close();
         } catch (IOException e) {
            failure = failure == null ? e : failure;
         }
         readChannel = null;
      }
      if (failure != null) {
         throw new UncheckedIOException(failure);
      }
   }
}
