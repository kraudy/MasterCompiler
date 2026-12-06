package com.github.kraudy.compiler;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/*
 * Minimal POSIX ustar archive, enough for PASE tar to unpack the project's sources in one go
 * (one upload instead of a round trip per file). Regular files only; keeps their modification time.
 */
final class TarWriter {
  private static final class DirectByteArrayOutputStream extends ByteArrayOutputStream {
    DirectByteArrayOutputStream(int size) {
      super(size);
    }

    InputStream toInputStream() {
      return new ByteArrayInputStream(buf, 0, count);
    }
  }

  private final DirectByteArrayOutputStream out = new DirectByteArrayOutputStream(65536);
  private final byte[] chunk = new byte[65536];
  private final int mode;
  private boolean finished;

  TarWriter(int mode) {
    this.mode = mode;
  }

  /* Path with "/" separators; ustar holds up to 100 + 155 characters split on a "/" */
  void add(String path, File file) throws Exception {
    if (finished) throw new IllegalStateException("Tar archive already finished");
    long size = file.length();
    byte[] header = new byte[512];
    String name = path;
    String prefix = "";
    if (bytes(path).length > 100) {
      int split = -1;
      for (int i = path.indexOf('/'); i > 0 && split < 0; i = path.indexOf('/', i + 1)) {
        if (bytes(path.substring(0, i)).length <= 155 && bytes(path.substring(i + 1)).length <= 100) split = i;
      }
      if (split < 0) throw new IllegalArgumentException("Path too long for tar: " + path);
      prefix = path.substring(0, split);
      name = path.substring(split + 1);
    }
    put(header, 0, 100, bytes(name));
    put(header, 100, 8, octal(mode, 8));
    put(header, 108, 8, octal(0, 8));
    put(header, 116, 8, octal(0, 8));
    put(header, 124, 12, octal(size, 12));
    put(header, 136, 12, octal(file.lastModified() / 1000, 12));
    for (int i = 148; i < 156; i++) header[i] = ' ';  // checksum counts as spaces
    header[156] = '0';
    put(header, 257, 6, "ustar\0".getBytes(StandardCharsets.US_ASCII));
    put(header, 263, 2, "00".getBytes(StandardCharsets.US_ASCII));
    put(header, 345, 155, bytes(prefix));
    long sum = 0;
    for (byte b : header) sum += b & 0xff;
    put(header, 148, 8, octal(sum, 7));

    out.write(header);
    long written = 0;
    try (InputStream in = new FileInputStream(file)) {
      int n;
      while ((n = in.read(chunk)) > 0) {
        out.write(chunk, 0, n);
        written += n;
      }
    }
    if (written != size) {
      throw new IOException("File changed while archiving " + path + ": expected " + size + " bytes, read " + written);
    }
    int pad = (int) ((512 - (size % 512)) % 512);
    if (pad > 0) out.write(new byte[pad]);
  }

  /* The archive, closed with two empty blocks */
  byte[] finish() throws Exception {
    closeTrailer();
    return out.toByteArray();
  }

  /* Stream the finished archive directly without copying the underlying buffer */
  InputStream finishStream() throws Exception {
    closeTrailer();
    return out.toInputStream();
  }

  long size() {
    return finished ? out.size() : out.size() + 1024L;
  }

  private void closeTrailer() throws IOException {
    if (!finished) {
      out.write(new byte[1024]);
      finished = true;
    }
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  /* Zero-padded octal, NUL terminated, in a field of the given width */
  private static byte[] octal(long value, int width) {
    String digits = Long.toOctalString(value);
    StringBuilder field = new StringBuilder();
    for (int i = digits.length(); i < width - 1; i++) field.append('0');
    return field.append(digits).append('\0').toString().getBytes(StandardCharsets.US_ASCII);
  }

  private static void put(byte[] header, int offset, int length, byte[] value) {
    System.arraycopy(value, 0, header, offset, Math.min(length, value.length));
  }
}
