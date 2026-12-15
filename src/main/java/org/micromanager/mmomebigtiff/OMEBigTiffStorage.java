package org.micromanager.mmomebigtiff;

import org.micromanager.mmomebigtiff.metadata.OmeXmlBuilder;
import org.micromanager.mmomebigtiff.metadata.PerImageMetadataStore;
import org.micromanager.mmomebigtiff.tiff.PlaneLocation;
import org.micromanager.mmomebigtiff.tiff.Tiles;
import org.micromanager.mmomebigtiff.tiff.TiffPixelCodec;
import org.micromanager.mmomebigtiff.tiff.TiffPyramidReader;
import org.micromanager.mmomebigtiff.tiff.TiffPyramidWriter;
import org.micromanager.mmomebigtiff.tiff.TiledTiffWriter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Disk-backed, streaming pyramidal OME-BigTIFF storage with concurrent read-while-write. Modeled
 * on {@code org.micromanager.mmomezarr.OMEZarrStorage} / {@code NDTiffStorage}: a single writer
 * thread drains a bounded queue (back-pressure), images are readable from an in-memory
 * write-pending buffer the instant they are queued, and every plane is written together with its
 * downsampled pyramid levels as TIFF {@code SubIFDs}.
 *
 * <p>The dataset is a folder containing one self-contained pyramidal OME-BigTIFF file per stage
 * position, an append-only per-image metadata sidecar ({@code ome-metadata.ndjson}), and a small
 * MM-specific descriptor ({@code mm-bigtiff.json}) used to reconstruct axis names/types and
 * summary/custom metadata on reopen. Each {@code .ome.tif} file is independently readable by any
 * OME-TIFF reader (QuPath, Bio-Formats, tifffile, ImageJ).
 *
 * <p><b>Pyramid note:</b> because a plane's SubIFD array is written inline with the plane, the
 * number of resolution levels is fixed once the first image is written; {@link
 * #setMaxResolutionLevel} therefore only raises the level count before writing begins.
 */
public final class OMEBigTiffStorage implements MultiresOMEBigTiffAPI {

   private static final String DESCRIPTOR_FILE = "mm-bigtiff.json";
   private static final ByteOrder BYTE_ORDER = ByteOrder.LITTLE_ENDIAN;

   private final Path root;
   // File-name stem of the position files. Recorded in the descriptor, because the dataset
   // folder (from which it was originally taken) can be renamed.
   private String baseName;
   private final String uniqueAcqName;
   private final String summaryMetadataJson;
   private final OMEBigTiffStorageConfig config;
   private final PerImageMetadataStore perImageMeta;

   // Writer thread + bounded queue (NDTiff-style back-pressure).
   private final ExecutorService writeExecutor;
   // Prepares planes and tiles for writing (downsampling, compression) on several threads; the
   // single writer thread then appends the results in the order they were queued. Null when
   // the dataset is read-only.
   private final ExecutorService encodeExecutor;
   private final LinkedBlockingQueue<FutureTask<Void>> writingQueue;
   private final int writingQueueMaxSize;
   private volatile Exception writingException;

   // Per-position TIFF writers/readers and plane index.
   // (The two writer maps are package-private so tests can close a channel to simulate a crash.)
   final Map<Integer, TiffPyramidWriter> writers = new ConcurrentHashMap<>();
   final Map<Integer, TiledTiffWriter> tiledWriters = new ConcurrentHashMap<>();
   private final Map<Integer, TiffPyramidReader> readers = new ConcurrentHashMap<>();
   // Positions whose file exists but could not be opened on load (skipped, not retried).
   private final Set<Integer> unreadablePositions = ConcurrentHashMap.newKeySet();
   // Axes keys whose per-image metadata has already been appended to the sidecar (a tiled plane
   // is written as many putTile calls but must appear once in the sidecar / axes set).
   private final Set<String> appendedMeta = ConcurrentHashMap.newKeySet();
   private final Map<Integer, Map<String, PlaneLocation>> planeIndex = new ConcurrentHashMap<>();
   private final Map<Integer, List<OmeXmlBuilder.PlaneEntry>> planeEntries = new ConcurrentHashMap<>();
   private final Map<Integer, int[]> zctSizeByPos = new ConcurrentHashMap<>(); // {sizeZ,sizeC,sizeT}

   // Read-during-write buffer (base image only; lower levels are synthesized on demand).
   private final Map<String, Pending> pending = new ConcurrentHashMap<>();
   // Tiled read-during-write buffer: a level-0 tile is visible the instant it is queued, then
   // dropped once the writer thread has flushed it to disk. Keyed by pos/plane/tileCol/tileRow.
   private final Map<String, Object> pendingTiles = new ConcurrentHashMap<>();
   private final Map<String, String> customMetadata = new ConcurrentHashMap<>();

   // Dense index for string-valued axis positions (e.g. channel "DAPI"), per axis, in order of
   // first appearance. Needed because OME-TIFF addresses planes by integer Z/C/T coordinates.
   // Persisted in the descriptor so a reload reproduces the same mapping.
   private final Map<String, Map<String, Integer>> axisValueIndex = new ConcurrentHashMap<>();

   // Lazily resolved layout (set on first image / on load).
   private volatile boolean layoutResolved;
   private volatile PixelType pixelType;
   private volatile int bitDepth; // nominal significant bits (e.g. 12 for a 12-bit camera)
   private volatile int fullWidth;
   private volatile int fullHeight;
   private volatile List<AxisInfo> nonSpatialAxes; // ordered array axes (excl. y/x, position)
   private volatile boolean multiPosition;
   private volatile int numResLevels;

   // Tiled-mode layout (config.isTiled()); zero/false when writing single-strip planes.
   private volatile boolean tiled;
   private volatile long canvasWidth;
   private volatile long canvasHeight;
   private volatile int tileWidth;
   private volatile int tileHeight;
   private volatile int declZ = 1; // declared Z/C/T sizes: fixed plane grid for IFD indexing
   private volatile int declC = 1;
   private volatile int declT = 1;

   private volatile boolean finished;
   // False once a position file is known not to be finalized (see isComplete()).
   private volatile boolean complete = true;
   private final boolean readOnly;

   private static final class Pending {
      final Object pix;
      final int width;
      final int height;

      Pending(Object pix, int width, int height) {
         this.pix = pix;
         this.width = width;
         this.height = height;
      }
   }

   // -------------------------------------------------------------------------
   // Construction
   // -------------------------------------------------------------------------

   /**
    * Create a new dataset for writing.
    *
    * @param dir                 parent directory
    * @param name                dataset name (a {@code .ome.tiff} folder is created under dir)
    * @param summaryMetadataJson opaque summary metadata JSON (may be null)
    * @param config              storage configuration (may be null for defaults)
    */
   public OMEBigTiffStorage(String dir, String name, String summaryMetadataJson,
                            OMEBigTiffStorageConfig config) {
      this.readOnly = false;
      this.config = config == null ? new OMEBigTiffStorageConfig() : config;
      this.summaryMetadataJson = summaryMetadataJson;
      this.numResLevels = this.config.getNumResolutionLevels();

      String cleanName = name.endsWith(".ome.tiff") ? name.substring(0, name.length() - 9)
            : (name.endsWith(".ome.tif") ? name.substring(0, name.length() - 8) : name);
      Path candidate = uniquify(Paths.get(dir, cleanName + ".ome.tiff"));
      this.root = candidate;
      this.baseName = candidate.getFileName().toString().replace(".ome.tiff", "");
      this.uniqueAcqName = root.getFileName().toString();
      try {
         Files.createDirectories(root);
      } catch (IOException e) {
         throw new UncheckedIOException(e);
      }

      this.perImageMeta = PerImageMetadataStore.createWritable(root);
      this.writingQueueMaxSize = this.config.getSavingQueueSize();
      this.writingQueue = new LinkedBlockingQueue<>(writingQueueMaxSize);
      this.writeExecutor = Executors.newSingleThreadExecutor(r -> {
         Thread t = new Thread(r, "OMEBigTiff writing executor");
         t.setDaemon(true);
         return t;
      });
      int encoders = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() - 1));
      this.encodeExecutor = Executors.newFixedThreadPool(encoders, r -> {
         Thread t = new Thread(r, "OMEBigTiff encoder");
         t.setDaemon(true);
         return t;
      });
   }

   /** Open an existing dataset for reading. */
   public static OMEBigTiffStorage load(String dir) {
      return load(dir, null);
   }

   /** Open an existing dataset for reading with a custom config. */
   public static OMEBigTiffStorage load(String dir, OMEBigTiffStorageConfig config) {
      return new OMEBigTiffStorage(Paths.get(dir),
            config == null ? new OMEBigTiffStorageConfig() : config);
   }

   private OMEBigTiffStorage(Path root, OMEBigTiffStorageConfig config) {
      this.readOnly = true;
      this.finished = true;
      this.root = root;
      this.baseName = root.getFileName().toString().replace(".ome.tiff", "");
      this.uniqueAcqName = root.getFileName().toString();
      this.config = config;
      this.perImageMeta = PerImageMetadataStore.openReadOnly(root);
      this.encodeExecutor = null;
      this.writingQueueMaxSize = this.config.getSavingQueueSize();
      this.writingQueue = new LinkedBlockingQueue<>(writingQueueMaxSize);
      this.writeExecutor = Executors.newSingleThreadExecutor(r -> {
         Thread t = new Thread(r, "OMEBigTiff writing executor");
         t.setDaemon(true);
         return t;
      });
      String summary;
      try {
         summary = loadFromDisk();
      } catch (Exception e) {
         throw new RuntimeException("Failed to load dataset at " + root, e);
      }
      this.summaryMetadataJson = summary;
   }

   // -------------------------------------------------------------------------
   // Write path
   // -------------------------------------------------------------------------

   /**
    * {@inheritDoc}
    *
    * <p>The image is checked before it is queued: its pixel array must have the type and length
    * implied by {@code rgb}/{@code bitDepth} and the image size, every image of a dataset must
    * have the same size and pixel type, and its axes must be those of the dataset (declared in
    * the config, or taken from the first image) with non-negative integer or string positions.
    *
    * @throws IllegalArgumentException if the image fails one of those checks
    */
   @Override
   public Future<Void> putImage(Object pixels, String metadataJson, Map<String, Object> axes,
                                boolean rgb, int bitDepth, int imageHeight, int imageWidth) {
      if (readOnly || finished) {
         throw new IllegalStateException("Dataset is not writable.");
      }
      if (config.isTiled()) {
         throw new IllegalStateException("This dataset is tiled (a full plane size was declared); "
               + "write with putTile(...) instead of putImage(...).");
      }
      rethrowIfWriteFailed();
      // Check everything that can be checked here, on the caller's thread: a bad image is then
      // rejected before it becomes visible to readers, instead of failing later on the writer
      // thread (or, worse, being written as a corrupt or misplaced plane).
      final PixelType type = PixelType.of(rgb, bitDepth);
      if ((long) imageWidth * imageHeight * type.bytesPerPixelPacked()
            > TiffPyramidWriter.MAX_PLANE_BYTES) {
         throw new IllegalArgumentException("A " + imageWidth + "x" + imageHeight + " image is "
               + "too large to store as one strip; declare fullPlaneSize in the config and write "
               + "it as tiles with putTile(...).");
      }
      checkPixelArray(pixels, type, imageWidth, imageHeight, "image");
      if (!layoutResolved) {
         synchronized (this) {
            if (!layoutResolved) {
               resolveLayout(axes, rgb, bitDepth, imageWidth, imageHeight);
            }
         }
      }
      if (type != pixelType) {
         throw new IllegalArgumentException("Image pixel type " + type + " differs from the "
               + "dataset's " + pixelType + " (set by the first image).");
      }
      if (imageWidth != fullWidth || imageHeight != fullHeight) {
         throw new IllegalArgumentException("Image size " + imageWidth + "x" + imageHeight
               + " differs from the dataset's " + fullWidth + "x" + fullHeight
               + " (set by the first image); OME-TIFF needs one plane size per dataset.");
      }
      final Map<String, Object> axesCopy = new LinkedHashMap<>(axes);
      checkAxes(axesCopy);
      final String axesKey = AxesKey.serialize(axesCopy);
      final int posIndex = posIndexOf(axesCopy, true);
      final int[] zct = zctOf(axesCopy, true);

      // Micro-Manager delivers RGB as 4 bytes/pixel (BGRA); unpack once to the 3-byte interleaved
      // RGB layout stored on disk, so the pending-read buffer and the file agree byte-for-byte.
      final Object storedPixels = pixelType.isRgb()
            ? TiffPixelCodec.packBgraToRgb((byte[]) pixels, imageWidth * imageHeight)
            : pixels;

      // Record per-image metadata in memory synchronously (readable immediately); the flushed
      // sidecar append happens on the writer thread.
      final Pending queued = new Pending(storedPixels, imageWidth, imageHeight);
      perImageMeta.put(axesKey, metadataJson);
      pending.put(axesKey, queued);
      final PixelType encodeType = pixelType;
      final int encodeLevels = numResLevels;
      final Future<TiffPyramidWriter.EncodedPlane> encoded = encodeExecutor.submit(
            () -> TiffPyramidWriter.encode(storedPixels, imageWidth, imageHeight, encodeType,
                  encodeLevels,
                  config.getCompression(), BYTE_ORDER));

      return submitWrite(() -> {
         try {
            failIfEarlierWriteFailed();
            // Built first: invalid metadata JSON must fail before the plane reaches the file.
            PerImageMetadataStore.Line sidecarLine =
                  perImageMeta.formatLine(axesCopy, metadataJson);
            TiffPyramidWriter writer = writerFor(posIndex);
            PlaneLocation loc = writer.writePlane(await(encoded), metadataJson, axesKey);
            planeIndex.computeIfAbsent(posIndex, k -> new ConcurrentHashMap<>()).put(axesKey, loc);
            recordPlaneMapping(posIndex, zct);
            perImageMeta.append(axesKey, sidecarLine);
            appendedMeta.add(axesKey);
         } catch (Throwable e) {
            // The image never reached the disk: stop advertising it (unless an earlier image
            // with the same axes did).
            if (!appendedMeta.contains(axesKey)) {
               perImageMeta.remove(axesKey);
            }
            throw e;
         } finally {
            pending.remove(axesKey, queued);
         }
         return null;
      });
   }

   /**
    * Write one tile of a plane (tiled mode only; requires a full plane size declared via
    * {@link OMEBigTiffStorageConfig#fullPlaneSize}). The tile pixel array must hold exactly
    * {@code tileWidth*tileHeight} pixels; edge tiles are zero-padded by the caller.
    *
    * @param tilePixels   primitive pixel array of {@code tileWidth*tileHeight} pixels (4 bytes
    *                     per pixel, BGRA, for RGB)
    * @param metadataJson per-plane metadata JSON (recorded once per plane; may be null)
    * @param axes         axes identifying the plane this tile belongs to
    * @param tileCol      tile column (0-based) within the plane
    * @param tileRow      tile row (0-based) within the plane
    * @param rgb          whether the image is 8-bit RGB
    * @param bitDepth     bits per sample (8/12/16/32)
    * @return a future completing when the tile has been written
    * @throws IllegalArgumentException if the pixel array, tile position or axes do not fit the
    *     dataset's declared layout
    */
   public Future<Void> putTile(Object tilePixels, String metadataJson, Map<String, Object> axes,
                               int tileCol, int tileRow, boolean rgb, int bitDepth) {
      if (readOnly || finished) {
         throw new IllegalStateException("Dataset is not writable.");
      }
      if (!config.isTiled()) {
         throw new IllegalStateException("putTile requires tiled mode; declare fullPlaneSize in "
               + "the config. Use putImage for single-strip planes.");
      }
      rethrowIfWriteFailed();
      final PixelType type = PixelType.of(rgb, bitDepth);
      checkPixelArray(tilePixels, type, tileWidthOrDefault(), tileHeightOrDefault(), "tile");
      if (!layoutResolved) {
         synchronized (this) {
            if (!layoutResolved) {
               resolveLayout(axes, rgb, bitDepth, tileWidthOrDefault(), tileHeightOrDefault());
            }
         }
      }
      if (type != pixelType) {
         throw new IllegalArgumentException("Tile pixel type " + type + " differs from the "
               + "dataset's " + pixelType + " (set by the first tile).");
      }
      long tilesAcross = (canvasWidth + tileWidth - 1) / tileWidth;
      long tilesDown = (canvasHeight + tileHeight - 1) / tileHeight;
      if (tileCol < 0 || tileCol >= tilesAcross || tileRow < 0 || tileRow >= tilesDown) {
         throw new IllegalArgumentException("Tile (" + tileCol + "," + tileRow + ") is outside the "
               + tilesAcross + "x" + tilesDown + " tile grid of the " + canvasWidth + "x"
               + canvasHeight + " plane.");
      }
      final Map<String, Object> axesCopy = new LinkedHashMap<>(axes);
      checkAxes(axesCopy);
      final String axesKey = AxesKey.serialize(axesCopy);
      final int posIndex = posIndexOf(axesCopy, true);
      final int[] zct = zctOf(axesCopy, true);
      if (zct[0] >= declZ || zct[1] >= declC || zct[2] >= declT) {
         throw new IllegalArgumentException("Axes " + axesCopy + " are outside the declared plane "
               + "grid (Z=" + declZ + ", C=" + declC + ", T=" + declT + "); tiled mode "
               + "preallocates the planes from the axis counts in the config.");
      }
      final int plane = planeOf(zct);
      // A plane has one metadata record: that of the first tile written to it.
      final boolean firstForPlane = appendedMeta.add(axesKey);
      if (firstForPlane) {
         perImageMeta.put(axesKey, metadataJson);
      }
      final String tileKey = tileKey(posIndex, plane, tileCol, tileRow);
      // RGB tiles arrive as 4 bytes/pixel (BGRA); store the 3-byte interleaved RGB layout.
      final Object storedTile = pixelType.isRgb()
            ? TiffPixelCodec.packBgraToRgb((byte[]) tilePixels, tileWidth * tileHeight)
            : tilePixels;
      pendingTiles.put(tileKey, storedTile);
      // Create the writer synchronously so its geometry and already-committed tiles are visible to
      // concurrent readers even before this tile's write task runs.
      final TiledTiffWriter writer;
      try {
         writer = tiledWriterFor(posIndex);
      } catch (IOException e) {
         throw new UncheckedIOException("Failed to open tiled writer for position " + posIndex, e);
      }

      final Future<byte[]> encoded = encodeExecutor.submit(() -> writer.encodeTile(storedTile));

      return submitWrite(() -> {
         try {
            failIfEarlierWriteFailed();
            PerImageMetadataStore.Line sidecarLine = firstForPlane
                  ? perImageMeta.formatLine(axesCopy, metadataJson) : null;
            writer.writeEncodedTile(plane, 0, tileCol, tileRow, await(encoded));
            if (sidecarLine != null) {
               perImageMeta.append(axesKey, sidecarLine);
            }
         } finally {
            pendingTiles.remove(tileKey, storedTile);
         }
         return null;
      });
   }

   /** The pixel array must be the primitive type, and exactly the length, the image implies. */
   private static void checkPixelArray(Object pixels, PixelType type, int width, int height,
                                       String what) {
      if (width <= 0 || height <= 0) {
         throw new IllegalArgumentException("Invalid " + what + " size " + width + "x" + height);
      }
      // RGB arrives as Micro-Manager's 4 bytes per pixel (BGRA).
      long expected = (long) width * height * (type.isRgb() ? 4 : 1);
      long actual;
      String expectedType;
      switch (type) {
         case GRAY16:
            expectedType = "short[]";
            actual = pixels instanceof short[] ? ((short[]) pixels).length : -1;
            break;
         case GRAY32:
            expectedType = "float[]";
            actual = pixels instanceof float[] ? ((float[]) pixels).length : -1;
            break;
         default:
            expectedType = "byte[]";
            actual = pixels instanceof byte[] ? ((byte[]) pixels).length : -1;
            break;
      }
      if (actual < 0) {
         throw new IllegalArgumentException("A " + type + " " + what + " needs a " + expectedType
               + " pixel array, got "
               + (pixels == null ? "null" : pixels.getClass().getSimpleName()));
      }
      if (actual != expected) {
         throw new IllegalArgumentException("A " + width + "x" + height + " " + type + " " + what
               + " needs a pixel array of length " + expected + ", got " + actual);
      }
   }

   /**
    * Every axis of an image must be one the dataset knows, with a position OME-TIFF can address.
    * An unknown axis would otherwise be ignored, silently mapping two different images onto the
    * same plane.
    */
   private void checkAxes(Map<String, Object> axes) {
      for (Map.Entry<String, Object> e : axes.entrySet()) {
         String name = e.getKey();
         if (name.equals(config.getPositionAxis())) {
            if (!multiPosition) {
               throw new IllegalArgumentException("Axes " + axes + " carry the position axis '"
                     + name + "', but this dataset was started without one. Declare it in the "
                     + "config, or give every image (including the first) a position.");
            }
         } else if (!isDatasetAxis(name)) {
            throw new IllegalArgumentException("Axis '" + name + "' in " + axes + " is not one of "
                  + "this dataset's axes " + datasetAxisNames() + ". Declare all axes in the "
                  + "config, or include them all in the first image.");
         }
         Object v = e.getValue();
         boolean integer = v instanceof Integer || v instanceof Long || v instanceof Short
               || v instanceof Byte;
         if (integer) {
            long l = ((Number) v).longValue();
            if (l < 0 || l > Integer.MAX_VALUE) {
               throw new IllegalArgumentException("Axis '" + name + "' has position " + l
                     + "; OME-TIFF planes are addressed by non-negative indices.");
            }
         } else if (!(v instanceof String)) {
            throw new IllegalArgumentException("Axis '" + name + "' has a position of type "
                  + (v == null ? "null" : v.getClass().getSimpleName())
                  + "; use a non-negative integer or a string.");
         }
      }
   }

   private boolean isDatasetAxis(String name) {
      for (AxisInfo a : nonSpatialAxes) {
         if (a.getName().equals(name)) {
            return true;
         }
      }
      return false;
   }

   private List<String> datasetAxisNames() {
      List<String> names = new ArrayList<>();
      for (AxisInfo a : nonSpatialAxes) {
         names.add(a.getName());
      }
      return names;
   }

   private static String tileKey(int posIndex, int plane, int tileCol, int tileRow) {
      return posIndex + "/" + plane + "/" + tileCol + "/" + tileRow;
   }

   private int tileWidthOrDefault() {
      return config.getTileWidth();
   }

   private int tileHeightOrDefault() {
      return config.getTileHeight();
   }

   private TiffPyramidWriter writerFor(int posIndex) throws IOException {
      TiffPyramidWriter w = writers.get(posIndex);
      if (w != null) {
         return w;
      }
      Path file = root.resolve(fileNameForPosition(posIndex));
      w = new TiffPyramidWriter(file, pixelType, numResLevels, config.getCompression(),
            BYTE_ORDER, pixelSizeUm(config.getPixelSizeX()), pixelSizeUm(config.getPixelSizeY()));
      writers.put(posIndex, w);
      planeEntries.put(posIndex, new ArrayList<>());
      zctSizeByPos.put(posIndex, new int[]{1, 1, 1});
      return w;
   }

   private synchronized TiledTiffWriter tiledWriterFor(int posIndex) throws IOException {
      TiledTiffWriter w = tiledWriters.get(posIndex);
      if (w != null) {
         return w;
      }
      Path file = root.resolve(fileNameForPosition(posIndex));
      int numPlanes = declZ * declC * declT;
      w = new TiledTiffWriter(file, pixelType, canvasWidth, canvasHeight, tileWidth, tileHeight,
            numResLevels, numPlanes, config.getCompression(), BYTE_ORDER,
            pixelSizeUm(config.getPixelSizeX()), pixelSizeUm(config.getPixelSizeY()));
      tiledWriters.put(posIndex, w);
      return w;
   }

   /**
    * A pixel size from the config in micrometres for the TIFF resolution tags, or 0 when none
    * was set or its unit is not one that can be converted.
    */
   private double pixelSizeUm(double size) {
      if (!config.isPixelSizeSet() || !(size > 0) || config.getSpatialUnit() == null) {
         return 0;
      }
      switch (config.getSpatialUnit().toLowerCase()) {
         case "micrometer": case "micrometre": case "micron": case "um": case "µm":
            return size;
         case "nanometer": case "nanometre": case "nm":
            return size * 1.0e-3;
         case "millimeter": case "millimetre": case "mm":
            return size * 1.0e3;
         default:
            return 0;
      }
   }

   /**
    * IFD/plane index of a (z,c,t) coordinate within a tiled position file (XYZCT order, Z
    * fastest), or -1 if the coordinate is not in the declared plane grid.
    */
   private int planeOf(int[] zct) {
      if (zct[0] < 0 || zct[1] < 0 || zct[2] < 0
            || zct[0] >= declZ || zct[1] >= declC || zct[2] >= declT) {
         return -1;
      }
      return (zct[2] * declC + zct[1]) * declZ + zct[0];
   }

   /** Record a plane's (z,c,t) → IFD-index mapping and update the position's Z/C/T sizes. */
   private void recordPlaneMapping(int posIndex, int[] zct) {
      List<OmeXmlBuilder.PlaneEntry> entries = planeEntries.get(posIndex);
      int ifd = entries.size();
      entries.add(new OmeXmlBuilder.PlaneEntry(ifd, zct[0], zct[1], zct[2]));
      int[] sizes = zctSizeByPos.get(posIndex);
      sizes[0] = Math.max(sizes[0], zct[0] + 1);
      sizes[1] = Math.max(sizes[1], zct[1] + 1);
      sizes[2] = Math.max(sizes[2], zct[2] + 1);
   }

   // -------------------------------------------------------------------------
   // Pyramid
   // -------------------------------------------------------------------------

   @Override
   public int getNumResLevels() {
      return numResLevels;
   }

   @Override
   public synchronized void setMaxResolutionLevel(int newNumLevels) {
      if (newNumLevels <= numResLevels) {
         return;
      }
      if (layoutResolved || !writers.isEmpty()) {
         throw new IllegalStateException(
               "OME-BigTIFF pyramid depth is fixed once writing begins; set "
                     + "numResolutionLevels in the config before the first putImage.");
      }
      this.numResLevels = newNumLevels;
      this.config.numResolutionLevels(newNumLevels);
   }

   // -------------------------------------------------------------------------
   // Read path
   // -------------------------------------------------------------------------

   @Override
   public OMEBigTiffImage getImage(Map<String, Object> axes) {
      return getImage(axes, 0);
   }

   private static final int MAX_ARRAY = Integer.MAX_VALUE - 8;

   @Override
   public OMEBigTiffImage getImage(Map<String, Object> axes, int level) {
      String axesKey = AxesKey.serialize(axes);
      if (tiled || isReopenedTiled(axes, axesKey)) {
         long[] wh = levelCanvas(axes, axesKey, level);
         if (wh == null) {
            return null;
         }
         if (wh[0] * wh[1] > MAX_ARRAY) {
            throw new IllegalStateException("Plane at level " + level + " is " + wh[0] + "x" + wh[1]
                  + " (" + (wh[0] * wh[1]) + " px), too large to return as one array; use "
                  + "getRegion(axes, level, x, y, w, h).");
         }
         return getRegion(axes, level, 0, 0, (int) wh[0], (int) wh[1]);
      }
      Object pix = readPixels(axes, axesKey, level);
      if (pix == null) {
         return null;
      }
      return new OMEBigTiffImage(pix, perImageMeta.get(axesKey));
   }

   /**
    * Read a rectangular region of a tiled plane at the given resolution level, touching only the
    * covering tiles. Coordinates are in level-{@code level} pixels.
    *
    * @return the region pixels + plane metadata, or null if the plane/level does not exist
    */
   public OMEBigTiffImage getRegion(Map<String, Object> axes, int level, long x, long y,
                                    int w, int h) {
      String axesKey = AxesKey.serialize(axes);
      Object pix = readRegionInternal(axes, axesKey, level, x, y, w, h);
      if (pix == null) {
         return null;
      }
      return new OMEBigTiffImage(pix, perImageMeta.get(axesKey));
   }

   private Object readRegionInternal(Map<String, Object> axes, String axesKey, int level,
                                     long x, long y, int w, int h) {
      if (level < 0 || level >= numResLevels) {
         return null;
      }
      int posIndex = posIndexOf(axes);
      try {
         TiledTiffWriter tw = tiledWriters.get(posIndex);
         if (tw != null) {
            if (!perImageMeta.has(axesKey)) {
               return null;
            }
            final int plane = planeOf(zctOf(axes, false));
            if (plane < 0) {
               return null;
            }
            // Serve level-0 tiles still in the write queue from the pending buffer, so a tile is
            // readable the instant it is queued; committed tiles and all pyramid levels come from
            // the file.
            return Tiles.readRegion((lvl, tc, tr) -> {
               if (lvl == 0) {
                  Object p = pendingTiles.get(tileKey(posIndex, plane, tc, tr));
                  if (p != null) {
                     return p;
                  }
               }
               return tw.readTile(plane, lvl, tc, tr);
            }, pixelType, level, tw.tileWidth(), tw.tileHeight(),
                  tw.levelWidth(level), tw.levelHeight(level), x, y, w, h);
         }
         TiffPyramidReader r = readers.get(posIndex);
         if (r != null) {
            Map<String, PlaneLocation> byKey = planeIndex.get(posIndex);
            PlaneLocation loc = byKey == null ? null : byKey.get(axesKey);
            if (loc == null || !loc.tiled || level >= loc.numLevels()) {
               return null;
            }
            return r.readRegion(loc, level, x, y, w, h);
         }
         return null;
      } catch (IOException e) {
         throw new UncheckedIOException("Failed to read region at level " + level, e);
      }
   }

   private boolean isReopenedTiled(Map<String, Object> axes, String axesKey) {
      Map<String, PlaneLocation> byKey = planeIndex.get(posIndexOf(axes));
      PlaneLocation loc = byKey == null ? null : byKey.get(axesKey);
      return loc != null && loc.tiled;
   }

   /** Level-{@code level} canvas dimensions of a tiled plane, or null if it does not exist. */
   private long[] levelCanvas(Map<String, Object> axes, String axesKey, int level) {
      if (level < 0 || level >= numResLevels) {
         return null;
      }
      int posIndex = posIndexOf(axes);
      TiledTiffWriter tw = tiledWriters.get(posIndex);
      if (tw != null) {
         if (!perImageMeta.has(axesKey)) {
            return null;
         }
         return new long[]{tw.levelWidth(level), tw.levelHeight(level)};
      }
      Map<String, PlaneLocation> byKey = planeIndex.get(posIndex);
      PlaneLocation loc = byKey == null ? null : byKey.get(axesKey);
      if (loc == null || !loc.tiled || level >= loc.numLevels()) {
         return null;
      }
      return new long[]{loc.width[level], loc.height[level]};
   }

   private Object readPixels(Map<String, Object> axes, String axesKey, int level) {
      if (level < 0 || level >= numResLevels) {
         return null;
      }
      Pending p = pending.get(axesKey);
      if (p != null) {
         Object pix = p.pix;
         int w = p.width;
         int h = p.height;
         for (int l = 0; l < level; l++) {
            pix = Downsampler.downsample(pix, w, h, pixelType);
            w = Downsampler.downWidth(w);
            h = Downsampler.downHeight(h);
         }
         return pix;
      }
      int posIndex = posIndexOf(axes);
      Map<String, PlaneLocation> byKey = planeIndex.get(posIndex);
      PlaneLocation loc = byKey == null ? null : byKey.get(axesKey);
      if (loc == null || level >= loc.numLevels()) {
         return null;
      }
      try {
         TiffPyramidWriter w = writers.get(posIndex);
         if (w != null) {
            return w.readLevel(loc, level);
         }
         TiffPyramidReader r = readers.get(posIndex);
         if (r != null) {
            return r.readLevel(loc, level);
         }
         return null;
      } catch (IOException e) {
         throw new UncheckedIOException("Failed to read plane at level " + level, e);
      }
   }

   @Override
   public String getImageMetadata(Map<String, Object> axes) {
      return perImageMeta.get(AxesKey.serialize(axes));
   }

   @Override
   public EssentialImageMetadata getEssentialImageMetadata(Map<String, Object> axes) {
      return getEssentialImageMetadata(axes, 0);
   }

   @Override
   public EssentialImageMetadata getEssentialImageMetadata(Map<String, Object> axes, int level) {
      String axesKey = AxesKey.serialize(axes);
      if (!hasImage(axes, level)) {
         return null;
      }
      if (tiled || isReopenedTiled(axes, axesKey)) {
         long[] wh = levelCanvas(axes, axesKey, level);
         if (wh == null) {
            return null;
         }
         int w = (int) Math.min(wh[0], Integer.MAX_VALUE);
         int h = (int) Math.min(wh[1], Integer.MAX_VALUE);
         return new EssentialImageMetadata(w, h, bitDepth, pixelType.isRgb());
      }
      Pending p = pending.get(axesKey);
      int w;
      int h;
      if (p != null) {
         w = p.width;
         h = p.height;
         for (int l = 0; l < level; l++) {
            w = Downsampler.downWidth(w);
            h = Downsampler.downHeight(h);
         }
      } else {
         Map<String, PlaneLocation> byKey = planeIndex.get(posIndexOf(axes));
         PlaneLocation loc = byKey == null ? null : byKey.get(axesKey);
         if (loc == null || level >= loc.numLevels()) {
            return null;
         }
         w = loc.width[level];
         h = loc.height[level];
      }
      return new EssentialImageMetadata(w, h, bitDepth, pixelType.isRgb());
   }

   @Override
   public boolean hasImage(Map<String, Object> axes) {
      return hasImage(axes, 0);
   }

   @Override
   public boolean hasImage(Map<String, Object> axes, int level) {
      if (level < 0 || level >= numResLevels) {
         return false;
      }
      String axesKey = AxesKey.serialize(axes);
      if (pending.containsKey(axesKey)) {
         return true;
      }
      // Tiled planes are not recorded in planeIndex during writing; the sidecar index is the
      // source of truth for which planes exist (both while writing and after reopen-by-writer).
      if (tiledWriters.containsKey(posIndexOf(axes)) && perImageMeta.has(axesKey)) {
         return true;
      }
      Map<String, PlaneLocation> byKey = planeIndex.get(posIndexOf(axes));
      PlaneLocation loc = byKey == null ? null : byKey.get(axesKey);
      // A plane of a file that was never finalized may hold fewer levels than the dataset.
      return loc != null && level < loc.numLevels();
   }

   @Override
   public Set<Map<String, Object>> getAxesSet() {
      Set<Map<String, Object>> out = new HashSet<>();
      for (String key : perImageMeta.keySet()) {
         out.add(AxesKey.deserialize(key));
      }
      return out;
   }

   // -------------------------------------------------------------------------
   // Metadata accessors
   // -------------------------------------------------------------------------

   @Override
   public String getSummaryMetadata() {
      return summaryMetadataJson;
   }

   @Override
   public synchronized void setCustomMetadata(String key, String json) {
      customMetadata.put(key, json);
      if (!readOnly && layoutResolved) {
         writeDescriptor();
      }
   }

   @Override
   public String getCustomMetadata(String key) {
      return customMetadata.get(key);
   }

   // -------------------------------------------------------------------------
   // Lifecycle
   // -------------------------------------------------------------------------

   @Override
   public boolean isFinished() {
      return finished;
   }

   @Override
   public void checkForWritingException() throws Exception {
      if (writingException != null) {
         throw writingException;
      }
   }

   /**
    * Whether every position file of this dataset is a finalized OME-TIFF. False for a dataset
    * loaded after an interrupted acquisition (a crash, or a {@link #finishedWriting} that failed),
    * or one with a position file that is missing or unreadable. Such a dataset is still readable:
    * every plane that reached the disk is served, but its un-finalized files are not valid
    * OME-TIFF for other software (see "Recovering an interrupted acquisition" in the README).
    */
   public boolean isComplete() {
      return complete;
   }

   /**
    * Finalize every position file and write the descriptor. A failure on one position does not
    * stop the others: all are attempted, then the first failure is thrown with any further ones
    * attached as suppressed exceptions. The dataset is finished (no longer writable) either way,
    * and a position that could not be finalized remains readable through {@link #load}.
    */
   @Override
   public void finishedWriting() {
      if (readOnly || finished) {
         return;
      }
      Future<Void> f = submitWrite(() -> {
         Exception failure = null;
         for (Map.Entry<Integer, TiffPyramidWriter> e : writers.entrySet()) {
            try {
               e.getValue().finish(buildOmeXml(e.getKey()).getBytes(StandardCharsets.UTF_8));
            } catch (Exception ex) {
               failure = collect(failure, new IOException("Failed to finalize "
                     + e.getValue().getFile().getFileName(), ex));
            }
         }
         for (Map.Entry<Integer, TiledTiffWriter> e : tiledWriters.entrySet()) {
            try {
               e.getValue().finish(buildOmeXml(e.getKey()).getBytes(StandardCharsets.UTF_8));
            } catch (Exception ex) {
               failure = collect(failure, new IOException("Failed to finalize "
                     + e.getValue().getFile().getFileName(), ex));
            }
         }
         try {
            writeDescriptor();
         } catch (Exception ex) {
            failure = collect(failure, ex);
         }
         if (failure != null) {
            throw failure;
         }
         return null;
      });
      try {
         f.get();
      } catch (InterruptedException e) {
         // Leave the dataset unfinished: the writer thread may still be finalizing files.
         Thread.currentThread().interrupt();
         throw new RuntimeException("Interrupted while waiting for pending writes", e);
      } catch (ExecutionException e) {
         // Everything that could be finalized has been; do not try again on close().
         finished = true;
         complete = false;
         throw new RuntimeException("Failed to finalize dataset at " + root, e.getCause());
      }
      finished = true;
   }

   private static Exception collect(Exception first, Exception next) {
      if (first == null) {
         return next;
      }
      first.addSuppressed(next);
      return first;
   }

   @Override
   public String getDiskLocation() {
      return root.toString();
   }

   @Override
   public String getUniqueAcqName() {
      return uniqueAcqName;
   }

   @Override
   public int getWritingQueueTaskSize() {
      return writingQueue == null ? 0 : writingQueue.size();
   }

   @Override
   public int getWritingQueueTaskMaxSize() {
      return writingQueueMaxSize;
   }

   @Override
   public void close() {
      try {
         closeAndWait();
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
      }
   }

   @Override
   public void closeAndWait() throws InterruptedException {
      // Release the writer thread and every file handle even if finalizing or a close fails.
      try {
         if (!readOnly && !finished) {
            finishedWriting();
         }
      } finally {
         if (writeExecutor != null) {
            writeExecutor.shutdown();
         }
         if (encodeExecutor != null) {
            encodeExecutor.shutdown();
         }
         try {
            perImageMeta.close();
         } finally {
            for (TiffPyramidWriter w : writers.values()) {
               w.close();
            }
            for (TiledTiffWriter w : tiledWriters.values()) {
               w.close();
            }
            for (TiffPyramidReader r : readers.values()) {
               r.close();
            }
         }
      }
   }

   // -------------------------------------------------------------------------
   // Bounds
   // -------------------------------------------------------------------------

   @Override
   public int[] getImageBounds() {
      return new int[]{0, 0, fullWidth, fullHeight};
   }

   // -------------------------------------------------------------------------
   // Writer queue plumbing (NDTiff-style blocking handoff)
   // -------------------------------------------------------------------------

   private Future<Void> submitWrite(java.util.concurrent.Callable<Void> task) {
      FutureTask<Void> ft = new FutureTask<>(() -> {
         try {
            return task.call();
         } catch (Throwable e) { // an Error too: see asException
            if (writingException == null) {
               // keep the first failure; later ones are consequences
               writingException = asException(e);
            }
            throw e;
         }
      });
      try {
         writingQueue.put(ft); // blocks when full => back-pressure
      } catch (InterruptedException e) {
         Thread.currentThread().interrupt();
         throw new RuntimeException("Interrupted while queueing write", e);
      }
      writeExecutor.submit(() -> {
         try {
            writingQueue.take().run();
         } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
         }
      });
      return ft;
   }

   /**
    * A failed write as {@link #checkForWritingException} reports it. An {@link Error} (a
    * linkage error from a jar built for another Java version, an out-of-memory error) is a
    * failed write like any other: wrapped, so that it is reported and not lost with the
    * writer thread's task.
    */
   private static Exception asException(Throwable failure) {
      return failure instanceof Exception ? (Exception) failure
            : new RuntimeException("Writing failed: " + failure, failure);
   }

   /** The result of work handed to the encoder threads, with its failure unwrapped. */
   private static <T> T await(Future<T> prepared) throws Exception {
      try {
         return prepared.get();
      } catch (java.util.concurrent.ExecutionException e) {
         Throwable cause = e.getCause();
         if (cause instanceof Exception) {
            throw (Exception) cause;
         }
         if (cause instanceof Error) {
            throw (Error) cause;
         }
         throw e;
      }
   }

   /**
    * Called at the start of every queued write: once a write has failed, the ones queued behind
    * it are abandoned rather than appended after a gap. (Finalizing still runs.)
    */
   private void failIfEarlierWriteFailed() {
      Exception earlier = writingException;
      if (earlier != null) {
         throw new IllegalStateException("Not written: an earlier write failed", earlier);
      }
   }

   private void rethrowIfWriteFailed() {
      if (writingException != null) {
         throw new RuntimeException("A previous write failed", writingException);
      }
   }

   // -------------------------------------------------------------------------
   // Layout resolution
   // -------------------------------------------------------------------------

   private void resolveLayout(Map<String, Object> axes, boolean rgb, int bitDepth,
                              int width, int height) {
      this.pixelType = PixelType.of(rgb, bitDepth);
      this.bitDepth = bitDepth > 0 ? bitDepth : this.pixelType.bitDepth();
      this.multiPosition = axes.containsKey(config.getPositionAxis()) || configDeclaresPosition();
      this.nonSpatialAxes = resolveAxes(axes);
      validateDimensions(nonSpatialAxes);
      this.tiled = config.isTiled();
      if (tiled) {
         this.canvasWidth = config.getFullPlaneWidth();
         this.canvasHeight = config.getFullPlaneHeight();
         this.tileWidth = config.getTileWidth();
         this.tileHeight = config.getTileHeight();
         this.fullWidth = (int) Math.min(canvasWidth, Integer.MAX_VALUE);
         this.fullHeight = (int) Math.min(canvasHeight, Integer.MAX_VALUE);
         computeDeclaredZct();
      } else {
         this.fullWidth = width;
         this.fullHeight = height;
      }
      writeDescriptor();
      this.layoutResolved = true;
   }

   /**
    * Tiled mode preallocates one IFD per (z,c,t) plane, so the Z/C/T counts must be known up
    * front: each declared non-position axis must have a fixed {@code count}. Missing dimensions
    * default to size 1.
    */
   private void computeDeclaredZct() {
      int z = 1;
      int c = 1;
      int t = 1;
      for (AxisInfo a : nonSpatialAxes) {
         String dim = a.getType().omeDimension();
         if (a.getCount() == null) {
            throw new IllegalArgumentException("Tiled mode requires a fixed count for axis '"
                  + a.getName() + "'. Set .count(n) on the axis (the plane grid is preallocated).");
         }
         if ("Z".equals(dim)) {
            z = a.getCount();
         } else if ("C".equals(dim)) {
            c = a.getCount();
         } else if ("T".equals(dim)) {
            t = a.getCount();
         }
      }
      this.declZ = z;
      this.declC = c;
      this.declT = t;
   }

   /** Whether the config lists the position axis, making the dataset multi-position up front. */
   private boolean configDeclaresPosition() {
      for (AxisInfo a : config.getAxes()) {
         if (a.getType() == DimensionType.POSITION
               || a.getName().equals(config.getPositionAxis())) {
            return true;
         }
      }
      return false;
   }

   private List<AxisInfo> resolveAxes(Map<String, Object> firstAxes) {
      if (!config.getAxes().isEmpty()) {
         List<AxisInfo> out = new ArrayList<>();
         for (AxisInfo a : config.getAxes()) {
            if (a.getType() != DimensionType.POSITION
                  && !a.getName().equals(config.getPositionAxis())) {
               out.add(a);
            }
         }
         return out;
      }
      List<String> names = new ArrayList<>(firstAxes.keySet());
      names.remove(config.getPositionAxis());
      names.sort(Comparator.comparingInt(OMEBigTiffStorage::canonicalRank)
            .thenComparing(Comparator.naturalOrder()));
      List<AxisInfo> out = new ArrayList<>();
      for (String n : names) {
         out.add(AxisInfo.builder(n).type(inferType(n)).build());
      }
      return out;
   }

   /** OME-TIFF only supports Z/C/T; reject anything else and any duplicate dimension. */
   private void validateDimensions(List<AxisInfo> axes) {
      boolean z = false;
      boolean c = false;
      boolean t = false;
      for (AxisInfo a : axes) {
         String dim = a.getType().omeDimension();
         if (dim == null) {
            throw new IllegalArgumentException("Axis '" + a.getName() + "' has type "
                  + a.getType() + ", which has no OME-TIFF dimension. OME-BigTIFF supports only "
                  + "time (T), channel (C) and z/space (Z) axes.");
         }
         if ("Z".equals(dim)) {
            if (z) {
               throw new IllegalArgumentException("More than one Z/space axis is not supported.");
            }
            z = true;
         } else if ("C".equals(dim)) {
            if (c) {
               throw new IllegalArgumentException("More than one channel axis is not supported.");
            }
            c = true;
         } else {
            if (t) {
               throw new IllegalArgumentException("More than one time axis is not supported.");
            }
            t = true;
         }
      }
   }

   private static int canonicalRank(String axis) {
      switch (axis.toLowerCase()) {
         case "time": case "t": return 0;
         case "channel": case "c": return 1;
         case "z": return 2;
         default: return 3;
      }
   }

   private static DimensionType inferType(String axis) {
      switch (axis.toLowerCase()) {
         case "time": case "t": return DimensionType.TIME;
         case "channel": case "c": return DimensionType.CHANNEL;
         case "z": return DimensionType.SPACE;
         default: return DimensionType.OTHER;
      }
   }

   /**
    * Integer position of an axis value: numbers directly, strings via the per-axis
    * first-appearance index (OME-TIFF addresses planes by integer coordinates).
    *
    * @param assign whether a string value not seen before is given the next index (writing and
    *               loading) or reported as -1 (reading: asking about an image must not change
    *               the index)
    */
   private int axisIndexOf(Map<String, Object> axes, String axis, int dflt, boolean assign) {
      Object v = axes.get(axis);
      if (v instanceof Number) {
         return ((Number) v).intValue();
      }
      if (v instanceof String) {
         return valueIndex(axis, (String) v, assign);
      }
      return dflt;
   }

   /**
    * Dense index of a string axis value, assigned in order of first appearance; -1 if the value
    * is unknown and {@code assign} is false.
    */
   private int valueIndex(String axis, String value, boolean assign) {
      Map<String, Integer> byValue = assign
            ? axisValueIndex.computeIfAbsent(axis, k -> new LinkedHashMap<>())
            : axisValueIndex.get(axis);
      if (byValue == null) {
         return -1;
      }
      int index;
      boolean added = false;
      synchronized (byValue) {
         Integer i = byValue.get(value);
         if (i == null) {
            if (!assign) {
               return -1;
            }
            i = byValue.size();
            byValue.put(value, i);
            added = true;
         }
         index = i;
      }
      // Persist a new value at once (outside the lock: writeDescriptor takes it again), so the
      // descriptor of an interrupted acquisition still maps every string value to its index.
      if (added && !readOnly && layoutResolved) {
         writeDescriptor();
      }
      return index;
   }

   /** Map an axes map to its (z,c,t) coordinate using the resolved axis types. */
   private int[] zctOf(Map<String, Object> axes, boolean assign) {
      int z = 0;
      int c = 0;
      int t = 0;
      for (AxisInfo a : nonSpatialAxes) {
         int v = axisIndexOf(axes, a.getName(), 0, assign);
         String dim = a.getType().omeDimension();
         if ("Z".equals(dim)) {
            z = v;
         } else if ("C".equals(dim)) {
            c = v;
         } else if ("T".equals(dim)) {
            t = v;
         }
      }
      return new int[]{z, c, t};
   }

   private AxisInfo channelAxis() {
      for (AxisInfo a : nonSpatialAxes) {
         if (a.isChannel()) {
            return a;
         }
      }
      return null;
   }

   // -------------------------------------------------------------------------
   // OME-XML + descriptor
   // -------------------------------------------------------------------------

   private String buildOmeXml(int posIndex) {
      int[] sizes = zctSizeByPos.getOrDefault(posIndex, new int[]{1, 1, 1});
      int sizeZ = dimCount(DimensionType.SPACE, sizes[0]);
      int sizeC = dimCount(DimensionType.CHANNEL, sizes[1]);
      int sizeT = dimCount(DimensionType.TIME, sizes[2]);
      AxisInfo ch = channelAxis();
      List<Channel> channels = ch == null ? null : ch.getChannels();
      if (channels == null && ch != null) {
         channels = channelsFromStringValues(ch.getName());
      }
      if (channels != null) {
         sizeC = Math.max(sizeC, channels.size());
      }
      String imageName = multiPosition ? baseName + "_p" + posIndex : baseName;
      int planeW = fullWidth;
      int planeH = fullHeight;
      List<OmeXmlBuilder.PlaneEntry> entries;
      if (tiled) {
         // Fixed plane grid: emit a TiffData record for every (z,c,t) plane deterministically,
         // matching the IFD order used by planeIndexOf (XYZCT, Z fastest).
         sizeZ = declZ;
         sizeC = declC;
         sizeT = declT;
         planeW = (int) Math.min(canvasWidth, Integer.MAX_VALUE);
         planeH = (int) Math.min(canvasHeight, Integer.MAX_VALUE);
         entries = new ArrayList<>(declZ * declC * declT);
         for (int t = 0; t < declT; t++) {
            for (int c = 0; c < declC; c++) {
               for (int z = 0; z < declZ; z++) {
                  int ifd = (t * declC + c) * declZ + z;
                  entries.add(new OmeXmlBuilder.PlaneEntry(ifd, z, c, t));
               }
            }
         }
      } else {
         entries = planeEntries.getOrDefault(posIndex, new ArrayList<>());
      }
      return OmeXmlBuilder.build(imageName, pixelType, bitDepth, planeW, planeH,
            sizeZ, sizeC, sizeT,
            config.isPixelSizeSet() ? config.getPixelSizeX() : 0,
            config.isPixelSizeSet() ? config.getPixelSizeY() : 0,
            config.getSpatialUnit(),
            axisScale(DimensionType.SPACE), axisUnit(DimensionType.SPACE),
            axisScale(DimensionType.TIME), axisUnit(DimensionType.TIME),
            channels, entries);
   }

   /** The step given for the axis of this type (z step, time interval), or 0 if none was. */
   private double axisScale(DimensionType type) {
      for (AxisInfo a : nonSpatialAxes) {
         if (a.getType() == type) {
            return a.isScaleSet() ? a.getScale() : 0;
         }
      }
      return 0;
   }

   private String axisUnit(DimensionType type) {
      for (AxisInfo a : nonSpatialAxes) {
         if (a.getType() == type) {
            return a.getUnit();
         }
      }
      return null;
   }

   /** Synthesize Channel names from string-valued channel positions, if any were used. */
   private List<Channel> channelsFromStringValues(String axisName) {
      Map<String, Integer> byValue = axisValueIndex.get(axisName);
      if (byValue == null) {
         return null;
      }
      synchronized (byValue) {
         List<Channel> out = new ArrayList<>(byValue.size());
         for (String name : byValue.keySet()) { // LinkedHashMap: iteration order == index order
            out.add(new Channel(name));
         }
         return out;
      }
   }

   /** Declared fixed count for a dimension if any axis of that type declares one, else observed. */
   private int dimCount(DimensionType type, int observed) {
      for (AxisInfo a : nonSpatialAxes) {
         if (a.getType() == type && a.getCount() != null) {
            return Math.max(a.getCount(), observed);
         }
      }
      return observed;
   }

   private synchronized void writeDescriptor() {
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("formatMajor", Version.MAJOR);
      d.put("formatMinor", Version.MINOR);
      d.put("baseName", baseName);
      d.put("positionAxis", config.getPositionAxis());
      d.put("multiPosition", multiPosition);
      d.put("byteOrder", "LITTLE_ENDIAN");
      d.put("compression", config.getCompression().getId());
      d.put("numResolutionLevels", numResLevels);
      d.put("pixelType", pixelType == null ? null : pixelType.omeType());
      // RGB8 shares the "uint8" OME type string with GRAY8, so record the flag explicitly.
      d.put("rgb", pixelType != null && pixelType.isRgb());
      d.put("bitDepth", pixelType == null ? null : bitDepth);
      d.put("fullWidth", fullWidth);
      d.put("fullHeight", fullHeight);
      d.put("tiled", tiled);
      if (tiled) {
         d.put("canvasWidth", canvasWidth);
         d.put("canvasHeight", canvasHeight);
         d.put("tileWidth", tileWidth);
         d.put("tileHeight", tileHeight);
         d.put("sizeZ", declZ);
         d.put("sizeC", declC);
         d.put("sizeT", declT);
      }
      if (config.isPixelSizeSet()) {
         d.put("pixelSizeY", config.getPixelSizeY());
         d.put("pixelSizeX", config.getPixelSizeX());
      }
      d.put("spatialUnit", config.getSpatialUnit());
      List<Map<String, Object>> axesList = new ArrayList<>();
      if (nonSpatialAxes != null) {
         for (AxisInfo a : nonSpatialAxes) {
            Map<String, Object> am = new LinkedHashMap<>();
            am.put("name", a.getName());
            am.put("type", a.getType().name());
            if (a.getUnit() != null) {
               am.put("unit", a.getUnit());
            }
            if (a.isScaleSet()) {
               am.put("scale", a.getScale());
            }
            if (a.getCount() != null) {
               am.put("count", a.getCount());
            }
            axesList.add(am);
         }
      }
      d.put("axes", axesList);
      if (!axisValueIndex.isEmpty()) {
         Map<String, Object> values = new LinkedHashMap<>();
         for (Map.Entry<String, Map<String, Integer>> e : axisValueIndex.entrySet()) {
            synchronized (e.getValue()) {
               values.put(e.getKey(), new ArrayList<>(e.getValue().keySet()));
            }
         }
         d.put("axisValues", values);
      }
      if (summaryMetadataJson != null) {
         d.put("summary", JsonUtil.parseObject(summaryMetadataJson));
      }
      if (!customMetadata.isEmpty()) {
         Map<String, Object> custom = new LinkedHashMap<>();
         for (Map.Entry<String, String> e : customMetadata.entrySet()) {
            custom.put(e.getKey(), JsonUtil.parseObject(e.getValue()));
         }
         d.put("custom", custom);
      }
      try {
         Path tmp = root.resolve(DESCRIPTOR_FILE + ".tmp");
         Files.write(tmp, JsonUtil.toJson(d).getBytes(StandardCharsets.UTF_8));
         Files.move(tmp, root.resolve(DESCRIPTOR_FILE),
               java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException e) {
         throw new UncheckedIOException(e);
      }
   }

   // -------------------------------------------------------------------------
   // Load path
   // -------------------------------------------------------------------------

   @SuppressWarnings("unchecked")
   private String loadFromDisk() throws Exception {
      Path descriptor = root.resolve(DESCRIPTOR_FILE);
      if (!Files.exists(descriptor)) {
         throw new IOException("Not an MM-OME-BigTiff dataset (missing " + DESCRIPTOR_FILE
               + "): " + root);
      }
      String json = new String(Files.readAllBytes(descriptor), StandardCharsets.UTF_8);
      Map<String, Object> d = JsonUtil.parseObject(json);

      Object major = d.get("formatMajor");
      if (major instanceof Number && ((Number) major).intValue() > Version.MAJOR) {
         throw new IOException("Dataset " + root + " uses on-disk format " + major
               + ", newer than this library reads (" + Version.MAJOR + "); update the library.");
      }
      this.multiPosition = Boolean.TRUE.equals(d.get("multiPosition"));
      this.baseName = d.get("baseName") != null ? String.valueOf(d.get("baseName"))
            : discoverBaseName();
      this.numResLevels = ((Number) d.getOrDefault("numResolutionLevels", 1)).intValue();
      this.fullWidth = ((Number) d.getOrDefault("fullWidth", 0)).intValue();
      this.fullHeight = ((Number) d.getOrDefault("fullHeight", 0)).intValue();
      this.tiled = Boolean.TRUE.equals(d.get("tiled"));
      if (tiled) {
         this.canvasWidth = ((Number) d.getOrDefault("canvasWidth", 0)).longValue();
         this.canvasHeight = ((Number) d.getOrDefault("canvasHeight", 0)).longValue();
         this.tileWidth = ((Number) d.getOrDefault("tileWidth", 512)).intValue();
         this.tileHeight = ((Number) d.getOrDefault("tileHeight", 512)).intValue();
         this.declZ = ((Number) d.getOrDefault("sizeZ", 1)).intValue();
         this.declC = ((Number) d.getOrDefault("sizeC", 1)).intValue();
         this.declT = ((Number) d.getOrDefault("sizeT", 1)).intValue();
      }
      Object pt = d.get("pixelType");
      boolean rgb = Boolean.TRUE.equals(d.get("rgb"));
      this.pixelType = pt == null ? PixelType.GRAY16
            : PixelType.fromOme(String.valueOf(pt), rgb ? 3 : 1);
      Object bd = d.get("bitDepth");
      this.bitDepth = bd instanceof Number && ((Number) bd).intValue() > 0
            ? ((Number) bd).intValue() : pixelType.bitDepth();
      if (d.get("positionAxis") != null) {
         config.positionAxis(String.valueOf(d.get("positionAxis")));
      }
      if (d.get("compression") != null) {
         config.compression(Compression.fromId(String.valueOf(d.get("compression"))));
      }
      if (d.get("pixelSizeY") != null && d.get("pixelSizeX") != null) {
         config.pixelSize(((Number) d.get("pixelSizeY")).doubleValue(),
               ((Number) d.get("pixelSizeX")).doubleValue());
      }
      if (d.get("spatialUnit") != null) {
         config.spatialUnit(String.valueOf(d.get("spatialUnit")));
      }

      List<AxisInfo> axes = new ArrayList<>();
      Object axesObj = d.get("axes");
      if (axesObj instanceof List) {
         for (Object o : (List<Object>) axesObj) {
            Map<String, Object> am = (Map<String, Object>) o;
            AxisInfo.Builder b = AxisInfo.builder(String.valueOf(am.get("name")))
                  .type(DimensionType.valueOf(String.valueOf(am.get("type"))));
            if (am.get("unit") != null) {
               b.unit(String.valueOf(am.get("unit")));
            }
            if (am.get("scale") instanceof Number) {
               b.scale(((Number) am.get("scale")).doubleValue());
            }
            if (am.get("count") != null) {
               b.count(((Number) am.get("count")).intValue());
            }
            axes.add(b.build());
         }
      }
      this.nonSpatialAxes = axes;

      // Restore string-value -> index mappings so zctOf/posIndexOf resolve as when written.
      if (d.get("axisValues") instanceof Map) {
         for (Map.Entry<String, Object> e : ((Map<String, Object>) d.get("axisValues")).entrySet()) {
            Map<String, Integer> byValue = new LinkedHashMap<>();
            int i = 0;
            for (Object v : (List<Object>) e.getValue()) {
               byValue.put(String.valueOf(v), i++);
            }
            axisValueIndex.put(e.getKey(), byValue);
         }
      }

      String summary = null;
      if (d.get("summary") != null) {
         summary = JsonUtil.toJson(d.get("summary"));
      }
      if (d.get("custom") instanceof Map) {
         for (Map.Entry<String, Object> e : ((Map<String, Object>) d.get("custom")).entrySet()) {
            customMetadata.put(e.getKey(), JsonUtil.toJson(e.getValue()));
         }
      }

      // Open each position file and build the plane index from the sidecar. The sidecar is walked
      // in file order: that is the order planes were written in, which (a) re-creates the
      // string-value indices of an interrupted acquisition, whose descriptor predates them, and
      // (b) locates the planes of a file that was never finalized and so has no OME-XML mapping.
      Map<Integer, Integer> linesSeen = new HashMap<>();
      for (String axesKey : perImageMeta.loadedKeysInFileOrder()) {
         Map<String, Object> axesMap = AxesKey.deserialize(axesKey);
         int posIndex = posIndexOf(axesMap, true);
         int ordinal = linesSeen.merge(posIndex, 1, Integer::sum) - 1;
         int[] zct = zctOf(axesMap, true);
         TiffPyramidReader r = readerFor(posIndex);
         if (r == null) {
            complete = false; // position file missing or unreadable
            continue;
         }
         PlaneLocation loc;
         if (r.isFinalized()) {
            loc = r.location(zct[0], zct[1], zct[2]);
         } else {
            complete = false;
            // Tiled files preallocate a fixed plane grid; untiled files hold one plane per
            // sidecar line of this position, in the same order.
            loc = tiled ? r.locationByIfd(planeOf(zct)) : r.locationByIfd(ordinal);
         }
         if (loc != null) {
            planeIndex.computeIfAbsent(posIndex, k -> new ConcurrentHashMap<>())
                  .put(axesKey, loc);
         }
      }

      // Un-finalized untiled files written since format 1.2 name each plane's axes in its own
      // IFD, which is authoritative: it does not depend on the sidecar's line order, and it
      // finds planes (or whole position files) the sidecar never recorded.
      if (!tiled) {
         for (int posIndex : positionsOnDisk()) {
            readerFor(posIndex);
         }
         for (Map.Entry<Integer, TiffPyramidReader> e : readers.entrySet()) {
            TiffPyramidReader r = e.getValue();
            if (r.isFinalized()) {
               continue;
            }
            complete = false;
            for (int ifd = 0; ifd < r.planeCount(); ifd++) {
               String axesKey = r.axesKeyByIfd(ifd);
               if (axesKey == null) {
                  continue;
               }
               planeIndex.computeIfAbsent(e.getKey(), k -> new ConcurrentHashMap<>())
                     .put(axesKey, r.locationByIfd(ifd));
               if (!perImageMeta.has(axesKey)) {
                  perImageMeta.put(axesKey, r.metadataByIfd(ifd));
               }
            }
         }
      }

      this.layoutResolved = true;
      return summary;
   }

   private static final String POSITION_FILE_SUFFIX = ".ome.tif";

   /** Names of the position files present in the dataset folder, sorted. */
   private List<String> positionFileNames() throws IOException {
      List<String> names = new ArrayList<>();
      try (java.nio.file.DirectoryStream<Path> files =
                 Files.newDirectoryStream(root, "*" + POSITION_FILE_SUFFIX)) {
         for (Path f : files) {
            names.add(f.getFileName().toString());
         }
      }
      java.util.Collections.sort(names);
      return names;
   }

   /**
    * The file-name stem for a dataset whose descriptor does not record it (written before it
    * did). It used to be taken from the folder name, which breaks when the folder is renamed, so
    * prefer the stem the position files actually have.
    */
   private String discoverBaseName() throws IOException {
      String fromFolder = baseName;
      String found = null;
      for (String name : positionFileNames()) {
         String stem = name.substring(0, name.length() - POSITION_FILE_SUFFIX.length());
         if (multiPosition) {
            stem = stem.replaceFirst("_p[0-9]+$", "");
         }
         if (stem.equals(fromFolder)) {
            return fromFolder;
         }
         if (found == null) {
            found = stem;
         }
      }
      return found != null ? found : fromFolder;
   }

   /** Position indices that have a file in the dataset folder. */
   private List<Integer> positionsOnDisk() throws IOException {
      List<Integer> out = new ArrayList<>();
      for (String name : positionFileNames()) {
         String stem = name.substring(0, name.length() - POSITION_FILE_SUFFIX.length());
         if (!multiPosition) {
            if (stem.equals(baseName)) {
               out.add(0);
            }
         } else if (stem.startsWith(baseName + "_p")) {
            try {
               out.add(Integer.parseInt(stem.substring(baseName.length() + 2)));
            } catch (NumberFormatException notAPositionFile) {
               // some other file that happens to share the prefix
            }
         }
      }
      return out;
   }

   private TiffPyramidReader readerFor(int posIndex) {
      TiffPyramidReader r = readers.get(posIndex);
      if (r != null) {
         return r;
      }
      if (unreadablePositions.contains(posIndex)) {
         return null;
      }
      Path file = root.resolve(fileNameForPosition(posIndex));
      try {
         if (Files.exists(file)) {
            r = TiffPyramidReader.open(file);
            readers.put(posIndex, r);
            return r;
         }
      } catch (IOException e) {
         // One bad position file must not make the other positions unreadable.
      }
      unreadablePositions.add(posIndex);
      return null;
   }

   // -------------------------------------------------------------------------
   // Small helpers
   // -------------------------------------------------------------------------

   /** Position index for reading: -1 for a string position that was never written. */
   private int posIndexOf(Map<String, Object> axes) {
      return posIndexOf(axes, false);
   }

   private int posIndexOf(Map<String, Object> axes, boolean assign) {
      return multiPosition ? axisIndexOf(axes, config.getPositionAxis(), 0, assign) : 0;
   }

   private String fileNameForPosition(int posIndex) {
      return multiPosition ? baseName + "_p" + posIndex + ".ome.tif" : baseName + ".ome.tif";
   }

   private static Path uniquify(Path candidate) {
      if (!Files.exists(candidate)) {
         return candidate;
      }
      String base = candidate.getFileName().toString().replace(".ome.tiff", "");
      Path parent = candidate.getParent();
      for (int i = 1; ; i++) {
         Path p = parent.resolve(base + "_" + i + ".ome.tiff");
         if (!Files.exists(p)) {
            return p;
         }
      }
   }
}
