package org.micromanager.mmomebigtiff.metadata;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.micromanager.mmomebigtiff.AxesKey;

class PerImageMetadataStoreTest {

   private static final String SIDECAR = "ome-metadata.ndjson";

   private static Map<String, Object> axes(int time) {
      Map<String, Object> a = new LinkedHashMap<>();
      a.put("time", time);
      return a;
   }

   private static String key(int time) {
      return AxesKey.serialize(axes(time));
   }

   private static void write(PerImageMetadataStore store, int time, String json) {
      store.put(key(time), json);
      store.append(key(time), store.formatLine(axes(time), json));
   }

   @Test
   void metadataIsReadableBeforeAndAfterItReachesTheFile(@TempDir Path dir) {
      try (PerImageMetadataStore store = PerImageMetadataStore.createWritable(dir)) {
         String json = "{ \"name\" : \"café µm\", \"n\" : 1 }";
         store.put(key(0), json);
         assertEquals(json, store.get(key(0)), "queued metadata is returned as given");

         store.append(key(0), store.formatLine(axes(0), json));
         // From the file: the same JSON, compact. Non-ASCII text checks the byte offsets.
         assertEquals("{\"name\":\"café µm\",\"n\":1}", store.get(key(0)));

         write(store, 1, "{\"n\":2}");
         assertEquals("{\"n\":2}", store.get(key(1)));
         assertEquals("{\"name\":\"café µm\",\"n\":1}", store.get(key(0)));
      }
   }

   @Test
   void reopenedSidecarIsIndexedNotLoaded(@TempDir Path dir) {
      try (PerImageMetadataStore store = PerImageMetadataStore.createWritable(dir)) {
         write(store, 0, "{\"n\":0}");
         write(store, 1, null);
         write(store, 2, "[1,2,{\"a\":\"}\"}]");
         write(store, 3, "\"just a string\"");
      }
      try (PerImageMetadataStore store = PerImageMetadataStore.openReadOnly(dir)) {
         assertEquals(Arrays.asList(key(0), key(1), key(2), key(3)),
               store.loadedKeysInFileOrder());
         assertEquals("{\"n\":0}", store.get(key(0)));
         assertTrue(store.has(key(1)));
         assertNull(store.get(key(1)));
         assertEquals("[1,2,{\"a\":\"}\"}]", store.get(key(2)));
         assertEquals("\"just a string\"", store.get(key(3)));
         assertFalse(store.has(key(4)));
         assertNull(store.get(key(4)));
      }
   }

   @Test
   void metadataStaysReadableAfterClose(@TempDir Path dir) {
      PerImageMetadataStore store = PerImageMetadataStore.createWritable(dir);
      write(store, 0, "{\"n\":0}");
      store.close();
      assertEquals("{\"n\":0}", store.get(key(0)));
   }

   @Test
   void newerQueuedImageWithTheSameAxesWins(@TempDir Path dir) {
      try (PerImageMetadataStore store = PerImageMetadataStore.createWritable(dir)) {
         store.put(key(0), "{\"v\":1}");
         PerImageMetadataStore.Line first = store.formatLine(axes(0), "{\"v\":1}");
         store.put(key(0), "{\"v\":2}"); // queued before the first one is written
         store.append(key(0), first);
         assertEquals("{\"v\":2}", store.get(key(0)));
         store.append(key(0), store.formatLine(axes(0), "{\"v\":2}"));
         assertEquals("{\"v\":2}", store.get(key(0)));
      }
   }

   @Test
   void invalidJsonIsRejectedBeforeAnythingIsWritten(@TempDir Path dir) throws Exception {
      try (PerImageMetadataStore store = PerImageMetadataStore.createWritable(dir)) {
         assertThrows(UncheckedIOException.class, () -> store.formatLine(axes(0), "{not json"));
      }
      assertEquals(0, Files.size(dir.resolve(SIDECAR)));
   }

   @Test
   void tornTailAndWindowsLineEndingsAreTolerated(@TempDir Path dir) throws Exception {
      // Sidecars written before this change end their lines with the platform separator.
      String text = "{\"axes\":{\"time\":0},\"meta\":{\"n\":0}}\r\n"
            + "\r\n"
            + "{\"axes\":{\"time\":1},\"meta\":{\"n\":1}}\r\n"
            + "{\"axes\":{\"time\":2},\"meta\":{\"n\":"; // cut off mid-line by a crash
      Files.write(dir.resolve(SIDECAR), text.getBytes(StandardCharsets.UTF_8));
      try (PerImageMetadataStore store = PerImageMetadataStore.openReadOnly(dir)) {
         assertEquals(Arrays.asList(key(0), key(1)), store.loadedKeysInFileOrder());
         assertEquals("{\"n\":0}", store.get(key(0)));
         assertEquals("{\"n\":1}", store.get(key(1)));
         assertFalse(store.has(key(2)));
      }
   }

   @Test
   void lineWithFieldsInAnotherOrderStillLoads(@TempDir Path dir) throws Exception {
      String text = "{\"meta\":{\"n\":7},\"axes\":{\"time\":0}}\n"
            + "{\"axes\":{\"time\":1},\"meta\":{\"n\":8}}";  // last line without a newline
      Files.write(dir.resolve(SIDECAR), text.getBytes(StandardCharsets.UTF_8));
      try (PerImageMetadataStore store = PerImageMetadataStore.openReadOnly(dir)) {
         assertEquals("{\"n\":7}", store.get(key(0)));
         assertEquals("{\"n\":8}", store.get(key(1)));
      }
   }

   @Test
   void linesLongerThanTheScanBufferAreIndexed(@TempDir Path dir) {
      StringBuilder big = new StringBuilder("{\"pad\":\"");
      for (int i = 0; i < 300_000; i++) {
         big.append("0123456789");
      }
      String json = big.append("\"}").toString(); // 3 MB, spans several scan chunks
      try (PerImageMetadataStore store = PerImageMetadataStore.createWritable(dir)) {
         write(store, 0, "{\"n\":0}");
         write(store, 1, json);
         write(store, 2, "{\"n\":2}");
      }
      try (PerImageMetadataStore store = PerImageMetadataStore.openReadOnly(dir)) {
         assertEquals("{\"n\":0}", store.get(key(0)));
         assertEquals(json, store.get(key(1)));
         assertEquals("{\"n\":2}", store.get(key(2)));
      }
   }
}
