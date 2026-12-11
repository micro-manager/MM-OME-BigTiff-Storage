package org.micromanager.mmomebigtiff.tiff;

import org.micromanager.mmomebigtiff.PixelType;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reopens an existing pyramidal OME-BigTIFF file written by {@link TiffPyramidWriter} or
 * {@link TiledTiffWriter}, reconstructing:
 *
 * <ul>
 *   <li>the pixel type, byte order and Z/C/T sizes from the first IFD's OME-XML;</li>
 *   <li>a {@link PlaneLocation} for every full-resolution plane (level 0) and its SubIFD pyramid;
 *       and</li>
 *   <li>the mapping from each {@code (z,c,t)} coordinate to its {@link PlaneLocation}, from the
 *       OME-XML {@code TiffData} records.</li>
 * </ul>
 *
 * <p>This is not a general TIFF reader: it understands the layouts those writers produce (one
 * strip per untiled plane, or tiles; uncompressed or Deflate; pyramid levels in SubIFDs). Files
 * from other software open only if they keep to that subset.
 *
 * <p><b>Un-finalized files.</b> The OME-XML is only written when the writer finishes, so a file
 * left behind by a crash or a failed finish has intact planes but no usable OME-XML. Such a file
 * still opens: {@link #isFinalized()} is false, the pixel type is taken from the TIFF tags, there
 * is no {@code (z,c,t)} mapping, and planes are addressed by IFD index via
 * {@link #locationByIfd}. A truncated tail is ignored (the planes before it are kept). For tiled
 * files only level 0 is exposed, because the reduced levels are synthesized at finish.
 *
 * <p>The open file channel is retained so pixels can be read on demand; call {@link #close} when
 * finished.
 */
public final class TiffPyramidReader implements AutoCloseable {

   private final RandomAccessFile raf;
   private final FileChannel channel;
   private final ByteOrder order;
   private final PixelType type;
   private final int sizeX;
   private final int sizeY;
   private final int sizeZ;
   private final int sizeC;
   private final int sizeT;
   private final int numLevels;
   private final Map<String, PlaneLocation> byZct;
   private final List<PlaneLocation> planesByIfd;
   private final boolean finalized;
   private final boolean deflate;
   // Un-finalized files only: each plane's axes key (private tag 65001) and the file position
   // and length of its metadata JSON (private tag 65000), by IFD index.
   private final List<String> axesKeys;
   private final List<long[]> metadataLocs;

   private TiffPyramidReader(RandomAccessFile raf, FileChannel channel, ByteOrder order,
                             PixelType type, int sizeX, int sizeY, int sizeZ, int sizeC, int sizeT,
                             int numLevels, Map<String, PlaneLocation> byZct,
                             List<PlaneLocation> planesByIfd, boolean finalized, boolean deflate,
                             List<String> axesKeys, List<long[]> metadataLocs) {
      this.raf = raf;
      this.channel = channel;
      this.order = order;
      this.type = type;
      this.sizeX = sizeX;
      this.sizeY = sizeY;
      this.sizeZ = sizeZ;
      this.sizeC = sizeC;
      this.sizeT = sizeT;
      this.numLevels = numLevels;
      this.byZct = byZct;
      this.planesByIfd = planesByIfd;
      this.finalized = finalized;
      this.deflate = deflate;
      this.axesKeys = axesKeys;
      this.metadataLocs = metadataLocs;
   }

   /**
    * The serialized axes of the plane in the given top-level IFD, as embedded by the writer, or
    * null. Only available for un-finalized files (a finalized file has the OME-XML mapping).
    */
   public String axesKeyByIfd(int ifd) {
      return ifd >= 0 && ifd < axesKeys.size() ? axesKeys.get(ifd) : null;
   }

   /**
    * The per-image metadata JSON embedded with the plane in the given top-level IFD, or null.
    * Only available for un-finalized files; read from the file on each call.
    */
   public String metadataByIfd(int ifd) throws IOException {
      long[] loc = ifd >= 0 && ifd < metadataLocs.size() ? metadataLocs.get(ifd) : null;
      if (loc == null) {
         return null;
      }
      return trimmedString(read(channel, loc[0], loc[1]).array());
   }

   /** Read one pyramid level of a plane, decompressing as the file's Compression tag says. */
   public Object readLevel(PlaneLocation loc, int level) throws IOException {
      return readLevel(loc, level, deflate);
   }

   /** Read one tile of a tiled plane's level, decompressing as the file's tags say. */
   public Object readTile(PlaneLocation loc, int level, int tileCol, int tileRow)
         throws IOException {
      return readTile(loc, level, tileCol, tileRow, deflate);
   }

   /** Read a region of a tiled plane's level, decompressing as the file's tags say. */
   public Object readRegion(PlaneLocation loc, int level, long x, long y, int w, int h)
         throws IOException {
      return readRegion(loc, level, x, y, w, h, deflate);
   }

   /**
    * Whether the file carries usable OME-XML, i.e. its writer finished. When false there is no
    * {@code (z,c,t)} mapping ({@link #location} returns null); use {@link #locationByIfd}.
    */
   public boolean isFinalized() {
      return finalized;
   }

   /** Number of intact full-resolution planes (top-level IFDs) found in the file. */
   public int planeCount() {
      return planesByIfd.size();
   }

   /** Location of the plane stored in the given top-level IFD (file order), or null. */
   public PlaneLocation locationByIfd(int ifd) {
      return ifd >= 0 && ifd < planesByIfd.size() ? planesByIfd.get(ifd) : null;
   }

   public ByteOrder order() {
      return order;
   }

   public PixelType type() {
      return type;
   }

   public int sizeX() {
      return sizeX;
   }

   public int sizeY() {
      return sizeY;
   }

   public int sizeZ() {
      return sizeZ;
   }

   public int sizeC() {
      return sizeC;
   }

   public int sizeT() {
      return sizeT;
   }

   public int numLevels() {
      return numLevels;
   }

   /** Location of the plane at (z,c,t), or null if that coordinate has no stored plane. */
   public PlaneLocation location(int z, int c, int t) {
      return byZct.get(zctKey(z, c, t));
   }

   /** Read one pyramid level of a plane into a primitive pixel array. */
   public Object readLevel(PlaneLocation loc, int level, boolean deflate) throws IOException {
      int numPixels = loc.width[level] * loc.height[level];
      byte[] onDisk = TiffUtil.readFully(channel, loc.offset[level], loc.byteCount[level]);
      byte[] raw = deflate
            ? TiffPixelCodec.inflate(onDisk, TiffPixelCodec.rawByteCount(type, numPixels))
            : onDisk;
      return TiffPixelCodec.fromRawBytes(raw, type, order, numPixels);
   }

   /** Read one tile (full {@code tileWidth*tileHeight}) of a tiled plane's level. */
   public Object readTile(PlaneLocation loc, int level, int tileCol, int tileRow, boolean deflate)
         throws IOException {
      int numPixels = loc.tileWidth * loc.tileHeight;
      int tileIndex = tileRow * loc.tilesAcross[level] + tileCol;
      long off = loc.tileOffsets[level][tileIndex];
      long count = loc.tileByteCounts[level][tileIndex];
      // Never written, or (in a file cut short by a crash) pointing past the end: absent tile.
      if (off <= 0 || count <= 0 || count > Integer.MAX_VALUE || off + count > channel.size()) {
         return TiffPixelCodec.fromRawBytes(new byte[TiffPixelCodec.rawByteCount(type, numPixels)],
               type, order, numPixels);
      }
      byte[] onDisk = TiffUtil.readFully(channel, off, count);
      byte[] raw = deflate
            ? TiffPixelCodec.inflate(onDisk, TiffPixelCodec.rawByteCount(type, numPixels))
            : onDisk;
      return TiffPixelCodec.fromRawBytes(raw, type, order, numPixels);
   }

   /** Read an arbitrary region of a tiled plane's level, touching only the covering tiles. */
   public Object readRegion(PlaneLocation loc, int level, long x, long y, int w, int h,
                            boolean deflate) throws IOException {
      return Tiles.readRegion((lvl, tc, tr) -> readTile(loc, lvl, tc, tr, deflate),
            type, level, loc.tileWidth, loc.tileHeight, loc.width[level], loc.height[level],
            x, y, w, h);
   }

   @Override
   public void close() {
      try {
         channel.close();
      } catch (IOException ignore) {
         // best effort
      }
      try {
         raf.close();
      } catch (IOException ignore) {
         // best effort
      }
   }

   public static String zctKey(int z, int c, int t) {
      return z + "/" + c + "/" + t;
   }

   // -------------------------------------------------------------------------
   // Open / parse
   // -------------------------------------------------------------------------

   public static TiffPyramidReader open(Path file) throws IOException {
      RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r");
      FileChannel channel = raf.getChannel();
      try {
         long fileSize = channel.size();
         Source src = new Source(channel, fileSize);
         ByteOrder order = ByteOrder.LITTLE_ENDIAN;
         boolean bigTiff = true;
         long firstIfd = 0;
         // A file shorter than the header was created but never written to: no planes.
         if (fileSize >= 16) {
            ByteBuffer head = src.read(0, 16);
            short bo = head.getShort(0);
            if (bo != 0x4D4D && bo != 0x4949) {
               throw new IOException("Not a TIFF file: " + file);
            }
            order = bo == 0x4D4D ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN;
            head.order(order);
            int version = head.getShort(2) & 0xFFFF;
            if (version != 42 && version != 43) {
               throw new IOException("Not a TIFF file: " + file);
            }
            bigTiff = version == 43;
            firstIfd = bigTiff ? head.getLong(8) : (head.getInt(4) & 0xFFFFFFFFL);
         }

         List<PlaneLocation> planesByIfd = new ArrayList<>();
         List<String> axesKeys = new ArrayList<>();
         List<long[]> metadataLocs = new ArrayList<>();
         Ome ome = null;
         Ifd firstIfdEntry = null;
         long ifdOff = firstIfd;
         while (ifdOff != 0) {
            PlaneLocation loc;
            Ifd ifd;
            try {
               // The private per-plane tags are only needed when there is no OME-XML; that is
               // known once the first IFD has been read.
               ifd = readIfd(src, ifdOff, order, bigTiff, firstIfdEntry == null || ome == null);
               if (firstIfdEntry == null) {
                  firstIfdEntry = ifd;
                  ome = tryParseOme(ifd.imageDescription);
               }
               // Reduced levels of a tiled plane only exist once the writer has finished.
               boolean withPyramid = ome != null || ifd.tileWidth == 0;
               loc = planeFromIfd(src, ifd, order, bigTiff, withPyramid);
            } catch (IOException | RuntimeException e) {
               break; // torn tail: keep the planes read so far
            }
            if (!stripsWithinFile(loc, fileSize)) {
               break;
            }
            planesByIfd.add(loc);
            if (ome == null) {
               axesKeys.add(ifd.axesKey);
               metadataLocs.add(ifd.metaPos < 0 ? null : new long[]{ifd.metaPos, ifd.metaCount});
            }
            if (planesByIfd.size() > MAX_PLANES) {
               throw new IOException("IFD chain does not terminate in " + file);
            }
            ifdOff = ifd.nextIfd;
         }

         boolean finalized = ome != null;
         int compression = firstIfdEntry == null ? 1 : firstIfdEntry.compression;
         if (compression != 1 && compression != 8 && compression != 32946) {
            throw new IOException("Unsupported TIFF compression " + compression + " in " + file
                  + " (only uncompressed and Deflate are supported)");
         }
         boolean deflate = compression != 1;
         Map<String, PlaneLocation> byZct = new HashMap<>();
         PixelType type;
         int sizeX;
         int sizeY;
         int sizeZ = 1;
         int sizeC = 1;
         int sizeT = 1;
         if (finalized) {
            for (int[] td : ome.tiffData) {
               int ifd = td[0];
               if (ifd >= 0 && ifd < planesByIfd.size()) {
                  byZct.put(zctKey(td[1], td[2], td[3]), planesByIfd.get(ifd));
               }
            }
            type = ome.type;
            sizeX = ome.sizeX;
            sizeY = ome.sizeY;
            sizeZ = ome.sizeZ;
            sizeC = ome.sizeC;
            sizeT = ome.sizeT;
         } else {
            // No OME-XML: describe the pixels from the first IFD's TIFF tags instead.
            type = firstIfdEntry == null ? PixelType.GRAY16 : typeFromTags(firstIfdEntry);
            sizeX = firstIfdEntry == null ? 0 : (int) firstIfdEntry.width;
            sizeY = firstIfdEntry == null ? 0 : (int) firstIfdEntry.height;
         }
         int numLevels = planesByIfd.isEmpty() ? 1 : planesByIfd.get(0).numLevels();

         return new TiffPyramidReader(raf, channel, order, type, sizeX, sizeY, sizeZ, sizeC,
               sizeT, numLevels, byZct, planesByIfd, finalized, deflate, axesKeys, metadataLocs);
      } catch (IOException e) {
         channel.close();
         raf.close();
         throw e;
      } catch (RuntimeException e) {
         channel.close();
         raf.close();
         throw e;
      }
   }

   /** Guards against a cyclic IFD chain in a corrupt file. */
   private static final int MAX_PLANES = 50_000_000;

   /** The parsed OME-XML, or null if the description is absent or not (yet) valid OME-XML. */
   private static Ome tryParseOme(String xml) {
      if (xml == null || xml.trim().isEmpty()) {
         return null;
      }
      try {
         return parseOme(xml);
      } catch (IOException | RuntimeException e) {
         return null;
      }
   }

   private static PixelType typeFromTags(Ifd ifd) {
      if (ifd.samplesPerPixel >= 3) {
         return PixelType.RGB8;
      }
      if (ifd.sampleFormat == PixelType.SAMPLE_FORMAT_FLOAT || ifd.bitsPerSample == 32) {
         return PixelType.GRAY32;
      }
      return ifd.bitsPerSample == 8 ? PixelType.GRAY8 : PixelType.GRAY16;
   }

   /** Whether every strip of an untiled plane lies inside the file (tiles are checked on read). */
   private static boolean stripsWithinFile(PlaneLocation loc, long fileSize) {
      if (loc.tiled) {
         return true;
      }
      for (int l = 0; l < loc.numLevels(); l++) {
         if (loc.offset[l] <= 0 || loc.byteCount[l] < 0
               || loc.offset[l] + loc.byteCount[l] > fileSize) {
            return false;
         }
      }
      return true;
   }

   private static PlaneLocation planeFromIfd(Source src, Ifd ifd, ByteOrder order,
                                             boolean bigTiff, boolean withPyramid)
         throws IOException {
      List<Ifd> levels = new ArrayList<>();
      levels.add(ifd);
      if (withPyramid) {
         for (long subOff : ifd.subIfds) {
            levels.add(readIfd(src, subOff, order, bigTiff, false));
         }
      }
      if (ifd.tileWidth > 0) {
         PlaneLocation loc = PlaneLocation.tiled(levels.size(), ifd.tileWidth, ifd.tileHeight);
         for (int l = 0; l < levels.size(); l++) {
            Ifd li = levels.get(l);
            loc.width[l] = (int) li.width;
            loc.height[l] = (int) li.height;
            loc.tilesAcross[l] = (int) ((li.width + ifd.tileWidth - 1) / ifd.tileWidth);
            loc.tilesDown[l] = (int) ((li.height + ifd.tileHeight - 1) / ifd.tileHeight);
            loc.tileOffsets[l] = li.tileOffsets;
            loc.tileByteCounts[l] = li.tileByteCounts;
         }
         return loc;
      }
      PlaneLocation loc = new PlaneLocation(levels.size());
      for (int l = 0; l < levels.size(); l++) {
         Ifd li = levels.get(l);
         loc.offset[l] = li.stripOffset;
         loc.byteCount[l] = li.stripByteCount;
         loc.width[l] = (int) li.width;
         loc.height[l] = (int) li.height;
      }
      return loc;
   }

   // -------------------------------------------------------------------------
   // IFD parsing
   // -------------------------------------------------------------------------

   private static final class Ifd {
      long width;
      long height;
      long stripOffset;
      long stripByteCount;
      long[] subIfds = new long[0];
      long nextIfd;
      String imageDescription;
      // Tiled planes (TIFF tags 322-325); tileWidth == 0 means untiled (single strip).
      int tileWidth;
      int tileHeight;
      long[] tileOffsets = new long[0];
      long[] tileByteCounts = new long[0];
      // Sample layout, used to derive the pixel type when there is no OME-XML.
      int bitsPerSample = 16;
      int samplesPerPixel = 1;
      int sampleFormat = PixelType.SAMPLE_FORMAT_UINT;
      int compression = 1;
      // Private per-plane tags: axes key (65001) and where the metadata JSON (65000) lives.
      String axesKey;
      long metaPos = -1;
      long metaCount;
   }

   private static Ifd readIfd(Source src, long off, ByteOrder order, boolean bigTiff,
                              boolean readPrivateTags) throws IOException {
      Ifd ifd = new Ifd();
      long numEntries;
      int entrySize;
      int headerSize;
      if (bigTiff) {
         numEntries = src.read(off, 8).order(order).getLong(0);
         entrySize = 20;
         headerSize = 8;
      } else {
         numEntries = src.read(off, 2).order(order).getShort(0) & 0xFFFF;
         entrySize = 12;
         headerSize = 2;
      }
      if (numEntries < 0 || numEntries > 65535) {
         throw new IOException("Implausible IFD entry count " + numEntries + " at offset " + off);
      }
      long entriesStart = off + headerSize;
      ByteBuffer entries = src.read(entriesStart, numEntries * entrySize).order(order);
      for (int i = 0; i < numEntries; i++) {
         int base = i * entrySize;
         int tag = entries.getShort(base) & 0xFFFF;
         int type = entries.getShort(base + 2) & 0xFFFF;
         long count = bigTiff ? entries.getLong(base + 4)
               : (entries.getInt(base + 4) & 0xFFFFFFFFL);
         int valuePos = base + (bigTiff ? 12 : 8);
         switch (tag) {
            case 256:
               ifd.width = readScalar(src, entries, valuePos, type, order, bigTiff);
               break;
            case 257:
               ifd.height = readScalar(src, entries, valuePos, type, order, bigTiff);
               break;
            case 258: // first value only; inline for up to 4 SHORTs (BigTIFF) / 2 (classic)
               ifd.bitsPerSample = entries.getShort(valuePos) & 0xFFFF;
               break;
            case 259:
               ifd.compression = (int) readScalar(src, entries, valuePos, type, order,
                     bigTiff);
               break;
            case 65000:
               if (readPrivateTags && type == 2 && count > 0) {
                  ifd.metaCount = count;
                  // Short strings are stored inline in the entry's value field.
                  ifd.metaPos = count <= (bigTiff ? 8 : 4) ? entriesStart + valuePos
                        : (bigTiff ? entries.getLong(valuePos)
                              : (entries.getInt(valuePos) & 0xFFFFFFFFL));
               }
               break;
            case 65001:
               if (readPrivateTags && type == 2) {
                  ifd.axesKey = readAscii(src, entries, valuePos, count, order, bigTiff);
               }
               break;
            case 277:
               ifd.samplesPerPixel = (int) readScalar(src, entries, valuePos, type, order,
                     bigTiff);
               break;
            case 339:
               ifd.sampleFormat = entries.getShort(valuePos) & 0xFFFF;
               break;
            case 273:
               ifd.stripOffset = readScalar(src, entries, valuePos, type, order, bigTiff);
               break;
            case 279:
               ifd.stripByteCount = readScalar(src, entries, valuePos, type, order, bigTiff);
               break;
            case 330:
               ifd.subIfds = readOffsets(src, entries, valuePos, count, order, bigTiff);
               break;
            case 270:
               ifd.imageDescription = readAscii(src, entries, valuePos, count, order, bigTiff);
               break;
            case 322:
               ifd.tileWidth = (int) readScalar(src, entries, valuePos, type, order, bigTiff);
               break;
            case 323:
               ifd.tileHeight = (int) readScalar(src, entries, valuePos, type, order, bigTiff);
               break;
            case 324:
               ifd.tileOffsets = readOffsets(src, entries, valuePos, count, order, bigTiff);
               break;
            case 325:
               ifd.tileByteCounts = readOffsets(src, entries, valuePos, count, order, bigTiff);
               break;
            default:
               break;
         }
      }
      ByteBuffer next = src.read(entriesStart + numEntries * entrySize, bigTiff ? 8 : 4)
            .order(order);
      ifd.nextIfd = bigTiff ? next.getLong(0) : (next.getInt(0) & 0xFFFFFFFFL);
      return ifd;
   }

   private static long readScalar(Source src, ByteBuffer entries, int valuePos, int type,
                                  ByteOrder order, boolean bigTiff) throws IOException {
      // Single-count value stored inline in the value field.
      switch (type) {
         case 3: // SHORT
            return entries.getShort(valuePos) & 0xFFFF;
         case 4: // LONG
            return entries.getInt(valuePos) & 0xFFFFFFFFL;
         case 16: // LONG8
         case 18: // IFD8
            return entries.getLong(valuePos);
         default:
            return entries.getInt(valuePos) & 0xFFFFFFFFL;
      }
   }

   private static long[] readOffsets(Source src, ByteBuffer entries, int valuePos,
                                     long count, ByteOrder order, boolean bigTiff)
         throws IOException {
      int elemSize = bigTiff ? 8 : 4;
      long inlineCap = bigTiff ? 8 : 4;
      if (count < 0 || count > src.size / elemSize) {
         throw new IOException("Implausible offset-array length " + count);
      }
      long[] out = new long[(int) count];
      if (count * elemSize <= inlineCap) {
         for (int i = 0; i < count; i++) {
            out[i] = bigTiff ? entries.getLong(valuePos + i * 8)
                  : (entries.getInt(valuePos + i * 4) & 0xFFFFFFFFL);
         }
         return out;
      }
      long dataOff = bigTiff ? entries.getLong(valuePos) : (entries.getInt(valuePos) & 0xFFFFFFFFL);
      ByteBuffer data = src.read(dataOff, count * elemSize).order(order);
      for (int i = 0; i < count; i++) {
         out[i] = bigTiff ? data.getLong(i * 8) : (data.getInt(i * 4) & 0xFFFFFFFFL);
      }
      return out;
   }

   private static String readAscii(Source src, ByteBuffer entries, int valuePos,
                                   long count, ByteOrder order, boolean bigTiff) throws IOException {
      long inlineCap = bigTiff ? 8 : 4;
      byte[] bytes;
      if (count < 0) {
         throw new IOException("Implausible string length " + count);
      }
      if (count <= inlineCap) {
         bytes = new byte[(int) count];
         for (int i = 0; i < count; i++) {
            bytes[i] = entries.get(valuePos + i);
         }
      } else {
         long dataOff = bigTiff ? entries.getLong(valuePos)
               : (entries.getInt(valuePos) & 0xFFFFFFFFL);
         bytes = src.read(dataOff, count).array();
      }
      return trimmedString(bytes);
   }

   /**
    * Reads for the open-time walk of the file. Each IFD, its SubIFDs and their short values sit
    * close together, so one larger read serves the many small ones that parsing them takes.
    */
   private static final class Source {
      private static final int WINDOW = 16 * 1024;
      private final FileChannel channel;
      final long size;
      private byte[] window = new byte[0];
      private long windowPos;

      Source(FileChannel channel, long size) {
         this.channel = channel;
         this.size = size;
      }

      /** Exactly {@code len} bytes at {@code pos}; fails if the range is not inside the file. */
      ByteBuffer read(long pos, long len) throws IOException {
         if (pos < 0 || len < 0 || len > Integer.MAX_VALUE || pos + len > size) {
            throw new EOFException("Read of " + len + " bytes at offset " + pos
                  + " is outside the file");
         }
         if (len > WINDOW) {
            return ByteBuffer.wrap(TiffUtil.readFully(channel, pos, len));
         }
         if (pos < windowPos || pos + len > windowPos + window.length) {
            window = TiffUtil.readFully(channel, pos, Math.min(WINDOW, size - pos));
            windowPos = pos;
         }
         byte[] out = new byte[(int) len];
         System.arraycopy(window, (int) (pos - windowPos), out, 0, (int) len);
         return ByteBuffer.wrap(out);
      }
   }

   /** Decode a TIFF ASCII value, dropping its NUL terminator(s). */
   private static String trimmedString(byte[] bytes) {
      int len = bytes.length;
      while (len > 0 && bytes[len - 1] == 0) {
         len--;
      }
      return new String(bytes, 0, len, StandardCharsets.UTF_8);
   }

   /** Read exactly {@code len} bytes at {@code pos}; fails if the range is not inside the file. */
   private static ByteBuffer read(FileChannel channel, long pos, long len) throws IOException {
      if (pos < 0 || len < 0 || len > Integer.MAX_VALUE || pos + len > channel.size()) {
         throw new EOFException("Read of " + len + " bytes at offset " + pos
               + " is outside the file");
      }
      ByteBuffer bb = ByteBuffer.allocate((int) len);
      while (bb.hasRemaining()) {
         int n = channel.read(bb, pos + bb.position());
         if (n < 0) {
            break;
         }
      }
      bb.rewind();
      return bb;
   }

   // -------------------------------------------------------------------------
   // OME-XML parsing (JDK DOM; no extra dependency)
   // -------------------------------------------------------------------------

   private static final class Ome {
      PixelType type;
      int sizeX;
      int sizeY;
      int sizeZ = 1;
      int sizeC = 1;
      int sizeT = 1;
      final List<int[]> tiffData = new ArrayList<>(); // {ifd, z, c, t}
   }

   private static Ome parseOme(String xml) throws IOException {
      try {
         DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
         f.setNamespaceAware(false);
         // The XML comes from a file that may not be ours: no DTDs, no external entities.
         f.setExpandEntityReferences(false);
         f.setXIncludeAware(false);
         for (String feature : new String[]{
               XMLConstants.FEATURE_SECURE_PROCESSING,
               "http://apache.org/xml/features/disallow-doctype-decl"}) {
            try {
               f.setFeature(feature, true);
            } catch (ParserConfigurationException unsupported) {
               // a parser without this feature; the settings above still apply
            }
         }
         DocumentBuilder db = f.newDocumentBuilder();
         // Report problems as exceptions only; the default handler also prints to stderr.
         db.setErrorHandler(new ErrorHandler() {
            @Override
            public void warning(SAXParseException e) {
               // not a reason to reject the description
            }

            @Override
            public void error(SAXParseException e) throws SAXException {
               throw e;
            }

            @Override
            public void fatalError(SAXParseException e) throws SAXException {
               throw e;
            }
         });
         Document doc = db.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
         Element pixels = firstElement(doc.getElementsByTagName("Pixels"));
         if (pixels == null) {
            throw new IOException("OME-XML has no Pixels element");
         }
         Ome ome = new Ome();
         // SamplesPerPixel lives on Pixels (or, for older writers, on the first Channel); it is
         // what distinguishes RGB (3) from grayscale (1), since RGB8 shares Type="uint8".
         int spp = intAttr(pixels, "SamplesPerPixel", 0);
         if (spp <= 0) {
            Element ch = firstElement(pixels.getElementsByTagName("Channel"));
            spp = ch == null ? 1 : intAttr(ch, "SamplesPerPixel", 1);
         }
         ome.type = PixelType.fromOme(pixels.getAttribute("Type"), spp);
         ome.sizeX = intAttr(pixels, "SizeX", 0);
         ome.sizeY = intAttr(pixels, "SizeY", 0);
         ome.sizeZ = intAttr(pixels, "SizeZ", 1);
         ome.sizeC = intAttr(pixels, "SizeC", 1);
         ome.sizeT = intAttr(pixels, "SizeT", 1);

         NodeList tds = pixels.getElementsByTagName("TiffData");
         if (tds.getLength() > 0) {
            for (int i = 0; i < tds.getLength(); i++) {
               Element td = (Element) tds.item(i);
               int ifd = intAttr(td, "IFD", 0);
               int z = intAttr(td, "FirstZ", 0);
               int c = intAttr(td, "FirstC", 0);
               int t = intAttr(td, "FirstT", 0);
               ome.tiffData.add(new int[]{ifd, z, c, t});
            }
         } else {
            // No explicit TiffData: enumerate planes in DimensionOrder (default XYZCT).
            String dimOrder = pixels.getAttribute("DimensionOrder");
            if (dimOrder == null || dimOrder.isEmpty()) {
               dimOrder = "XYZCT";
            }
            enumeratePlanes(ome, dimOrder);
         }
         return ome;
      } catch (IOException e) {
         throw e;
      } catch (Exception e) {
         throw new IOException("Failed to parse OME-XML", e);
      }
   }

   private static void enumeratePlanes(Ome ome, String dimOrder) {
      // The three non-XY dimension letters, slowest-varying last.
      char[] dims = new char[3];
      int di = 0;
      for (char ch : dimOrder.toCharArray()) {
         if (ch == 'Z' || ch == 'C' || ch == 'T') {
            dims[di++] = ch;
         }
      }
      int[] sizes = new int[3];
      for (int i = 0; i < 3; i++) {
         sizes[i] = dims[i] == 'Z' ? ome.sizeZ : dims[i] == 'C' ? ome.sizeC : ome.sizeT;
      }
      int ifd = 0;
      for (int i2 = 0; i2 < sizes[2]; i2++) {
         for (int i1 = 0; i1 < sizes[1]; i1++) {
            for (int i0 = 0; i0 < sizes[0]; i0++) {
               int z = 0;
               int c = 0;
               int t = 0;
               int[] idx = {i0, i1, i2};
               for (int k = 0; k < 3; k++) {
                  if (dims[k] == 'Z') {
                     z = idx[k];
                  } else if (dims[k] == 'C') {
                     c = idx[k];
                  } else {
                     t = idx[k];
                  }
               }
               ome.tiffData.add(new int[]{ifd++, z, c, t});
            }
         }
      }
   }

   private static Element firstElement(NodeList list) {
      for (int i = 0; i < list.getLength(); i++) {
         Node n = list.item(i);
         if (n instanceof Element) {
            return (Element) n;
         }
      }
      return null;
   }

   private static int intAttr(Element e, String name, int dflt) {
      String v = e.getAttribute(name);
      if (v == null || v.isEmpty()) {
         return dflt;
      }
      try {
         return Integer.parseInt(v.trim());
      } catch (NumberFormatException ex) {
         return dflt;
      }
   }
}
