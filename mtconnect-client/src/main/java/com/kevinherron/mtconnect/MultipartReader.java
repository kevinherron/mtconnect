package com.kevinherron.mtconnect;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.regex.Pattern;

/** RFC MIME headers with MTConnect Part 1 section 5.1.3.1 length-delimited XML bodies. */
final class MultipartReader {
  private static final Pattern BOUNDARY =
      Pattern.compile("(?i);\\s*boundary\\s*=\\s*(?:\"([^\"]+)\"|([^;\\s]+))");
  private final InputStream input;
  private final String separator;
  private final int maxBytes;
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

    input = new BufferedInputStream(body);
    separator = "--" + token;
    this.maxBytes = maxBytes;
  }

  MtConnectDocument next() throws IOException {
    headerBytes = 0;
    String line = line();
    while (!line.equals(separator)) {
      if (line.equals(separator + "--")) {
        throw new EOFException("Agent closed multipart stream");
      }
      if (!first && !line.isEmpty()) {
        throw new MtConnectParseException("Expected multipart boundary");
      }
      line = line();
    }
    first = false;

    int length = -1;
    for (line = line(); !line.isEmpty(); line = line()) {
      int split = line.indexOf(':');
      if (split <= 0) {
        throw new MtConnectParseException("Malformed multipart header");
      }
      if (line.substring(0, split).trim().equalsIgnoreCase("Content-Length")) {
        if (length != -1) {
          throw new MtConnectParseException("Repeated Content-Length");
        }
        String value = line.substring(split + 1).trim();
        if (!value.chars().allMatch(c -> c >= '0' && c <= '9')) {
          throw new MtConnectParseException("Invalid part length");
        }
        try {
          length = Integer.parseInt(value);
        } catch (NumberFormatException e) {
          throw new MtConnectParseException("Invalid part length", e);
        }
        if (length <= 0 || length > maxBytes) {
          throw new MtConnectParseException("Invalid part length " + length);
        }
      }
    }
    if (length == -1) {
      throw new MtConnectParseException("Missing part Content-Length");
    }
    return MtConnectXml.parse(new Part(input, length), maxBytes);
  }

  private String line() throws IOException {
    var line = new StringBuilder();
    while (++headerBytes <= 16384) {
      int value = input.read();
      if (value < 0) {
        throw new EOFException("Truncated multipart headers");
      }
      if (value == '\n') {
        return line.toString().stripTrailing();
      }
      line.append((char) value);
    }
    throw new MtConnectParseException("Multipart headers exceed 16 KiB");
  }

  // Present end-of-document exactly at Content-Length without consuming the next boundary.
  private static final class Part extends FilterInputStream {
    private int remaining;

    Part(InputStream input, int remaining) {
      super(input);
      this.remaining = remaining;
    }

    @Override
    public int read() throws IOException {
      if (remaining == 0) {
        return -1;
      }
      int value = super.read();
      if (value < 0) {
        throw new EOFException("Truncated XML part");
      }
      remaining--;
      return value;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      if (remaining == 0) {
        return -1;
      }
      int count = super.read(bytes, offset, Math.min(length, remaining));
      if (count < 0) {
        throw new EOFException("Truncated XML part");
      }
      remaining -= count;
      return count;
    }
  }
}
