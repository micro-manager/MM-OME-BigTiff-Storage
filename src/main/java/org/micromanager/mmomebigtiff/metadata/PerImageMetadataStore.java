package org.micromanager.mmomebigtiff.metadata;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-image metadata stored as an append-only NDJSON sidecar
 * ({@code ome-metadata.ndjson}): one line {@code {"axes":{...},"meta":<json>}} per image.
 *
 * <p>An in-memory {@code axesKey -> metadataJson} map is the source of truth for reads and is
 * updated synchronously (via {@link #put}) as images are recorded, so metadata is readable the
 * instant an image is queued (mirroring NDTiffStorage's separate index sidecar). The file
 * append ({@link #append}) is done separately — on the storage's writer thread — so JSON
 * validation and the flushed disk write never add latency to the acquisition thread. The file
 * is append-only, which keeps it crash-tolerant and safe to tail while writing.
 *
 * <p>Per-image metadata is also embedded in each plane's TIFF {@code ImageDescription}-sibling
 * private tag by the writer, so a standalone TIFF file is self-describing; the sidecar keeps the
 * fast, appendable index used for read-while-write.
 */
public final class PerImageMetadataStore implements AutoCloseable {

   private static final ObjectMapper MAPPER = new ObjectMapper();
   private static final TypeReference<Map<String, Object>> MAP_TYPE =
         new TypeReference<Map<String, Object>>() { };
   private static final String FILE_NAME = "ome-metadata.ndjson";

   private final Path file;
   private final Map<String, String> byKey = new ConcurrentHashMap<>();
   private final List<String> loadedOrder = new ArrayList<>(); // sidecar lines, read-only mode
   private BufferedWriter writer; // null in read-only mode

   private PerImageMetadataStore(Path file, boolean writable) {
      this.file = file;
      if (writable) {
         try {
            this.writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                  StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                  StandardOpenOption.APPEND);
         } catch (IOException e) {
            throw new UncheckedIOException(e);
         }
      }
   }

   /** Open for writing (creates/appends the sidecar). */
   public static PerImageMetadataStore createWritable(Path datasetRoot) {
      return new PerImageMetadataStore(datasetRoot.resolve(FILE_NAME), true);
   }

   /** Open for reading; loads any existing sidecar into the in-memory index. */
   public static PerImageMetadataStore openReadOnly(Path datasetRoot) {
      PerImageMetadataStore s = new PerImageMetadataStore(datasetRoot.resolve(FILE_NAME), false);
      s.load();
      return s;
   }

   /**
    * Record per-image metadata in the in-memory index (readable immediately). Call
    * {@link #append} afterwards — typically from the writer thread — to persist it.
    *
    * @param axesKey      canonical serialized axes key
    * @param metadataJson per-image metadata JSON (may be null)
    */
   public void put(String axesKey, String metadataJson) {
      byKey.put(axesKey, metadataJson == null ? "null" : metadataJson);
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
   public String formatLine(Map<String, Object> axes, String metadataJson) {
      try {
         Map<String, Object> line = new java.util.LinkedHashMap<>();
         line.put("axes", axes);
         line.put("meta", metadataJson == null ? null : MAPPER.readTree(metadataJson));
         return MAPPER.writeValueAsString(line);
      } catch (IOException e) {
         throw new UncheckedIOException("Per-image metadata is not valid JSON", e);
      }
   }

   /** Append a line built by {@link #formatLine} to the sidecar; no-op in read-only mode. */
   public synchronized void appendLine(String line) {
      if (writer == null) {
         return;
      }
      try {
         writer.write(line);
         writer.newLine();
         writer.flush();
      } catch (IOException e) {
         throw new UncheckedIOException(e);
      }
   }

   /**
    * Append one NDJSON line to the sidecar. Safe to call from a single writer thread while
    * readers use {@link #get}; no-op in read-only mode.
    *
    * @param axes         the axes map (stored for round-trip)
    * @param metadataJson per-image metadata JSON (may be null)
    */
   public void append(Map<String, Object> axes, String metadataJson) {
      appendLine(formatLine(axes, metadataJson));
   }

   /** Forget an image recorded with {@link #put} whose write failed. */
   public void remove(String axesKey) {
      byKey.remove(axesKey);
   }

   /** Metadata JSON for the given key, or null if none recorded. */
   public String get(String axesKey) {
      String v = byKey.get(axesKey);
      return "null".equals(v) ? null : v;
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

   private void load() {
      if (!Files.exists(file)) {
         return;
      }
      try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
         String raw;
         while ((raw = reader.readLine()) != null) {
            if (raw.trim().isEmpty()) {
               continue;
            }
            Map<String, Object> axes;
            Object meta;
            try {
               Map<String, Object> obj = MAPPER.readValue(raw, MAP_TYPE);
               @SuppressWarnings("unchecked")
               Map<String, Object> a = (Map<String, Object>) obj.get("axes");
               axes = a;
               meta = obj.get("meta");
            } catch (IOException | RuntimeException e) {
               axes = null;
               meta = null;
            }
            if (axes == null) {
               // Lines are appended whole and in order, so a malformed one is the torn tail of
               // an interrupted acquisition: everything before it is valid, nothing follows.
               break;
            }
            String key = org.micromanager.mmomebigtiff.AxesKey.serialize(axes);
            byKey.put(key, meta == null ? "null" : MAPPER.writeValueAsString(meta));
            loadedOrder.add(key);
         }
      } catch (IOException e) {
         throw new UncheckedIOException(e);
      }
   }

   @Override
   public synchronized void close() {
      if (writer != null) {
         try {
            writer.close();
         } catch (IOException e) {
            throw new UncheckedIOException(e);
         }
         writer = null;
      }
   }
}
