package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.EOFException;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

class MultipartReaderTest {
  @Test
  void fragmentedHeadersAndUtf8WithQuotedBoundary() throws IOException {
    String xml = page(2, 1, position(1).replace(">10<", ">温度 °C<"));
    String wire = "preamble\r\n" + part(xml) + part(HEARTBEAT) + "--bnd--\r\n";
    var reader =
        new MultipartReader(
            fragmented(wire), "multipart/mixed; boundary=\"bnd\"; charset=utf-8", 1024);
    assertEquals("温度 °C", ((Streams) reader.next()).observations().get(0).value());
    assertTrue(((Streams) reader.next()).observations().isEmpty());
    assertThrows(EOFException.class, reader::next);
  }

  @Test
  void perPartLimitDoesNotLimitStreamLength() throws IOException {
    String wire = part(HEARTBEAT).repeat(5000);
    var reader =
        new MultipartReader(
            bytes(wire), "multipart/x-mixed-replace;boundary=bnd", HEARTBEAT.length());
    for (int i = 0; i < 5000; i++) {
      assertTrue(((Streams) reader.next()).observations().isEmpty());
    }
    assertThrows(EOFException.class, reader::next);
  }

  @Test
  void exact16KiBHeaderBoundaryAndLargePartsWorkNormallyAndFragmented() throws IOException {
    String prefix = "--bnd   \r\nContent-Length: \t" + HEARTBEAT.length() + " \r\nX-Pad: ";
    String suffix = "\r\n\r\n";
    int exactPad = 16384 - prefix.length() - suffix.length();
    String exactWire = prefix + "p".repeat(exactPad) + suffix + HEARTBEAT + "\r\n";

    var normal = new MultipartReader(bytes(exactWire), "multipart/mixed;boundary=bnd", 1024);
    assertTrue(((Streams) normal.next()).observations().isEmpty());

    var frag = new MultipartReader(fragmented(exactWire), "multipart/mixed;boundary=bnd", 1024);
    assertTrue(((Streams) frag.next()).observations().isEmpty());

    String overWire = prefix + "p".repeat(exactPad + 1) + suffix + HEARTBEAT + "\r\n";
    assertThrows(
        MtConnectParseException.class,
        () -> new MultipartReader(bytes(overWire), "multipart/mixed;boundary=bnd", 1024).next());
    assertThrows(
        MtConnectParseException.class,
        () ->
            new MultipartReader(fragmented(overWire), "multipart/mixed;boundary=bnd", 1024).next());

    // Large XML body (> 16 KiB) exercises direct stream reads without consuming the next boundary.
    StringBuilder samples = new StringBuilder();
    for (int i = 1; i <= 300; i++) {
      samples.append(position(i));
    }
    String largeXml = page(301, 300, samples.toString());
    assertTrue(largeXml.length() > 16384);
    String twoParts = part(largeXml) + part(HEARTBEAT) + "--bnd--\r\n";

    var reader =
        new MultipartReader(bytes(twoParts), "multipart/mixed;boundary=bnd", largeXml.length());
    Streams first = (Streams) reader.next();
    assertEquals(300, first.observations().size());
    assertEquals("3000", first.observations().get(299).value());
    assertTrue(((Streams) reader.next()).observations().isEmpty());
    assertThrows(EOFException.class, reader::next);
  }

  @Test
  void corruptOrOversizedHeadersAndTruncatedBodies() {
    for (String boundary :
        List.of(
            "", ";boundary=one;boundary=two", ";boundary=\"bad", ";boundary=" + "x".repeat(71))) {
      assertThrows(
          MtConnectParseException.class,
          () -> new MultipartReader(bytes(""), "multipart/mixed" + boundary, 128));
    }
    for (String header :
        List.of(
            "",
            "Bad header",
            ": value",
            "Content-Length: ",
            "Content-Length: -1",
            "Content-Length: +1",
            "Content-Length: 0",
            "Content-Length: 99999999",
            "Content-Length: 99999999999999999999",
            "Content-Length: x",
            "Content-Length: 2\nContent-Length: 2",
            "X-Name: " + "x".repeat(17000))) {
      String wire = "--bnd\n" + header + "\n\n";
      assertThrows(
          MtConnectParseException.class,
          () -> new MultipartReader(bytes(wire), "multipart/mixed;boundary=bnd", 1024).next());
    }
    String body = "--bnd\r\nContent-length: 128\r\n\r\n<MT";
    assertThrows(
        EOFException.class,
        () -> new MultipartReader(bytes(body), "multipart/mixed;boundary=bnd", 1024).next());
  }
}
