package com.kevinherron.mtconnect;

import static com.kevinherron.mtconnect.Fixtures.bytes;
import static com.kevinherron.mtconnect.Fixtures.position;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** Run with -DargLine=-Xmx32m to check that completed device groups can be collected. */
class IncrementalParsingTest {
  @Test
  void releasesCompletedGroups() throws IOException {
    int count = 110_000;
    var seen = new AtomicInteger();

    try (var source = groups(count)) {
      var header =
          MtConnectXml.readObservations(
              source, MtConnectXml.DEFAULT_MAX_BYTES, observation -> seen.incrementAndGet());
      assertEquals(count, seen.get());
      assertEquals(count + 1, header.nextSequence().intValueExact());
    }
  }

  @Test
  void structuralLimitAlsoAppliesToIncrementalParsing() throws IOException {
    // Each observation contributes four elements, plus the root, Header and Streams.
    try (var source = groups(125_000)) {
      var failure =
          assertThrows(
              MtConnectParseException.class,
              () ->
                  MtConnectXml.readObservations(
                      source, MtConnectXml.DEFAULT_MAX_BYTES, observation -> {}));
      assertEquals("XML structural limit exceeded", failure.getMessage());
    }
  }

  private static InputStream groups(int count) {
    return new SequenceInputStream(
        new Enumeration<>() {
          int part;

          @Override
          public boolean hasMoreElements() {
            return part <= count + 1;
          }

          @Override
          public InputStream nextElement() {
            int sequence = part++;
            if (sequence == 0) {
              return bytes(
                  "<MTConnectStreams><Header instanceId='1' nextSequence='"
                      + (count + 1)
                      + "'/><Streams>");
            }
            if (sequence > count) {
              return bytes("</Streams></MTConnectStreams>");
            }
            return bytes(
                "<DeviceStream uuid='u'><ComponentStream componentId='c'><Samples>"
                    + position(sequence)
                    + "</Samples></ComponentStream></DeviceStream>");
          }
        });
  }
}
