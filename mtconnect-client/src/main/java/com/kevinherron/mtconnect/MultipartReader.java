package com.kevinherron.mtconnect;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Pattern;
import javax.xml.stream.XMLInputFactory;

/** RFC MIME headers with MTConnect Part 1 section 5.1.3.1 length-delimited XML bodies. */
final class MultipartReader {
  private static final int BUFFER_SIZE = 16 * 1024;
  private static final int MAX_HEADER_BYTES = 16 * 1024;
  private static final int DIRECT_READ_THRESHOLD = 4096;
  private static final int MAX_REUSED_PARTS = 4096;
  private static final byte[] CONTENT_LENGTH = "content-length".getBytes(StandardCharsets.US_ASCII);
  private static final Pattern BOUNDARY =
      Pattern.compile("(?i);\\s*boundary\\s*=\\s*(?:\"([^\"]+)\"|([^;\\s]+))");

  private final InputStream input;
  private final byte[] buf = new byte[BUFFER_SIZE];
  private final byte[] separatorBytes;
  private final byte[] endSeparatorBytes;
  private final int maxBytes;

  private XMLInputFactory xmlFactory;
  private int partsParsed;
  private int pos;
  private int limit;
  private int lineStart;
  private int lineEnd;
  private boolean first = true;
  private int headerBytes;

  MultipartReader(InputStream body, String contentType, int maxBytes)
      throws MtConnectParseException {
    var boundary = BOUNDARY.matcher(contentType);
    if (!boundary.find()) {
      throw new MtConnectParseException("Missing multipart boundary");
    }
    String token = boundary.group(1) != null ? boundary.group(1) : boundary.group(2);
    if (boundary.find()
        || token.length() > 70
        || token.endsWith(" ")
        || token.chars().anyMatch(c -> c < 32 || c > 126 || c == '"')) {
      throw new MtConnectParseException("Invalid multipart boundary");
    }

    this.input = body;
    this.separatorBytes = ("--" + token).getBytes(StandardCharsets.US_ASCII);
    this.endSeparatorBytes = ("--" + token + "--").getBytes(StandardCharsets.US_ASCII);
    this.maxBytes = maxBytes;
    this.xmlFactory = MtConnectXml.createFactory(true);
  }

  MtConnectDocument next() throws IOException {
    headerBytes = 0;
    readLine();
    while (!lineEquals(separatorBytes)) {
      if (lineEquals(endSeparatorBytes)) {
        throw new EOFException("Agent closed multipart stream");
      }
      if (!first && lineStart != lineEnd) {
        throw new MtConnectParseException("Expected multipart boundary");
      }
      readLine();
    }
    first = false;

    int length = -1;
    for (readLine(); lineStart != lineEnd; readLine()) {
      int split = -1;
      for (int i = lineStart; i < lineEnd; i++) {
        if (buf[i] == ':') {
          split = i;
          break;
        }
      }
      if (split <= lineStart) {
        throw new MtConnectParseException("Malformed multipart header");
      }

      int nameStart = lineStart;
      int nameEnd = split;
      while (nameStart < nameEnd && (buf[nameStart] & 0xFF) <= ' ') {
        nameStart++;
      }
      while (nameEnd > nameStart && (buf[nameEnd - 1] & 0xFF) <= ' ') {
        nameEnd--;
      }

      if (equalsAsciiIgnoreCase(buf, nameStart, nameEnd, CONTENT_LENGTH)) {
        if (length != -1) {
          throw new MtConnectParseException("Repeated Content-Length");
        }
        length = parseContentLength(split + 1, lineEnd);
      }
    }
    if (length == -1) {
      throw new MtConnectParseException("Missing part Content-Length");
    }

    try {
      MtConnectDocument document =
          MtConnectXml.decode(xmlFactory, new Part(length), maxBytes, null);
      if (++partsParsed >= MAX_REUSED_PARTS) {
        xmlFactory = MtConnectXml.createFactory(true);
        partsParsed = 0;
      }
      return document;
    } catch (IOException | RuntimeException e) {
      xmlFactory = MtConnectXml.createFactory(true);
      partsParsed = 0;
      throw e;
    }
  }

  private int parseContentLength(int start, int end) throws MtConnectParseException {
    while (start < end && (buf[start] & 0xFF) <= ' ') {
      start++;
    }
    while (end > start && (buf[end - 1] & 0xFF) <= ' ') {
      end--;
    }
    if (start == end) {
      throw new MtConnectParseException("Invalid part length");
    }

    long parsed = 0;
    for (int i = start; i < end; i++) {
      int d = (buf[i] & 0xFF) - '0';
      if (d < 0 || d > 9) {
        throw new MtConnectParseException("Invalid part length");
      }
      parsed = parsed * 10 + d;
      if (parsed > Integer.MAX_VALUE) {
        throw new MtConnectParseException("Invalid part length");
      }
    }

    int length = (int) parsed;
    if (length <= 0 || length > maxBytes) {
      throw new MtConnectParseException("Invalid part length " + length);
    }
    return length;
  }

  private void readLine() throws IOException {
    int start = pos;
    int scan = pos;
    while (true) {
      int maxScan = start + (MAX_HEADER_BYTES - headerBytes);
      int searchLimit = Math.min(limit, maxScan);
      while (scan < searchLimit) {
        if (buf[scan] == '\n') {
          headerBytes += (scan - start) + 1;
          pos = scan + 1;
          int end = scan;
          while (end > start && isWhitespaceByte(buf[end - 1])) {
            end--;
          }
          lineStart = start;
          lineEnd = end;
          return;
        }
        scan++;
      }

      if (scan >= maxScan) {
        throw new MtConnectParseException("Multipart headers exceed 16 KiB");
      }

      int lineLen = limit - start;
      if (lineLen == 0) {
        start = 0;
        pos = 0;
        scan = 0;
        limit = 0;
      } else if (start > 0) {
        System.arraycopy(buf, start, buf, 0, lineLen);
        scan -= start;
        limit = lineLen;
        start = 0;
        pos = 0;
      }

      int n = input.read(buf, limit, buf.length - limit);
      if (n < 0) {
        throw new EOFException("Truncated multipart headers");
      }
      limit += n;
    }
  }

  private boolean lineEquals(byte[] expected) {
    return Arrays.equals(buf, lineStart, lineEnd, expected, 0, expected.length);
  }

  private static boolean isWhitespaceByte(byte value) {
    int b = value & 0xFF;
    return b <= ' ' && Character.isWhitespace(b);
  }

  private static boolean equalsAsciiIgnoreCase(
      byte[] bytes, int start, int end, byte[] lowerExpected) {
    int len = end - start;
    if (len != lowerExpected.length) {
      return false;
    }
    for (int i = 0; i < len; i++) {
      int b = bytes[start + i] & 0xFF;
      if (b >= 'A' && b <= 'Z') {
        b += 32;
      }
      if (b != (lowerExpected[i] & 0xFF)) {
        return false;
      }
    }
    return true;
  }

  // Present end-of-document exactly at Content-Length without consuming the next boundary.
  private final class Part extends InputStream {
    private int remaining;

    Part(int remaining) {
      this.remaining = remaining;
    }

    @Override
    public int read() throws IOException {
      if (remaining == 0) {
        return -1;
      }
      while (pos == limit) {
        pos = 0;
        limit = 0;
        int count = input.read(buf, 0, buf.length);
        if (count < 0) {
          throw new EOFException("Truncated XML part");
        }
        limit = count;
      }
      remaining--;
      return buf[pos++] & 0xFF;
    }

    @Override
    public int read(byte[] target, int offset, int length) throws IOException {
      Objects.checkFromIndexSize(offset, length, target.length);
      if (length == 0) {
        return 0;
      }
      if (remaining == 0) {
        return -1;
      }
      int want = Math.min(length, remaining);
      int available = limit - pos;
      if (available > 0) {
        int copy = Math.min(available, want);
        System.arraycopy(buf, pos, target, offset, copy);
        pos += copy;
        remaining -= copy;
        return copy;
      }

      pos = 0;
      limit = 0;
      if (want >= DIRECT_READ_THRESHOLD) {
        int count = input.read(target, offset, want);
        if (count < 0) {
          throw new EOFException("Truncated XML part");
        }
        remaining -= count;
        return count;
      }

      int count = input.read(buf, 0, buf.length);
      if (count < 0) {
        throw new EOFException("Truncated XML part");
      }
      limit = count;
      int copy = Math.min(count, want);
      System.arraycopy(buf, 0, target, offset, copy);
      pos = copy;
      remaining -= copy;
      return copy;
    }
  }
}
