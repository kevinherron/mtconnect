package com.kevinherron.mtconnect;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

final class Fixtures {
  static final String TIME = "2025-11-03T15:04:10.123456Z";
  static final String PROBE =
      """
    <MTConnectDevices><Header instanceId="1"/>
      <Devices><Device id="d" uuid="u" name="Mill">
        <DataItems><DataItem id="x" type="POSITION" category="SAMPLE"/></DataItems>
      </Device></Devices>
    </MTConnectDevices>""";
  static final String HEARTBEAT =
      """
      <MTConnectStreams><Header instanceId="1" firstSequence="1" lastSequence="1" nextSequence="2"/>
        <Streams/>
      </MTConnectStreams>""";
  static final String RANGE =
      """
      <MTConnectError><Header instanceId="1" deviceModelChangeTime=""/>
        <Errors><Error errorCode="OUT_OF_RANGE">Invalid from</Error></Errors>
      </MTConnectError>""";

  static String streams(long next, long last, String groups) {
    return """
      <MTConnectStreams><Header instanceId="1" bufferSize="8" firstSequence="1"
        lastSequence="%d" nextSequence="%d"/>
        <Streams><DeviceStream uuid="u"><ComponentStream componentId="d">
          %s
        </ComponentStream></DeviceStream></Streams>
      </MTConnectStreams>"""
        .formatted(last, next, groups);
  }

  static String position(long sequence) {
    return """
        <Position dataItemId="x" sequence="%d" timestamp="%s">%d</Position>
        """
        .formatted(sequence, TIME, sequence * 10);
  }

  static String page(long next, long last, String samples) {
    return streams(next, last, "<Samples>" + samples + "</Samples>");
  }

  static String part(String xml) {
    return "--bnd\r\nContent-type: text/xml\r\nContent-length: "
        + xml.getBytes(UTF_8).length
        + "\r\n\r\n"
        + xml
        + "\r\n";
  }

  static MtConnectDocument decode(String source) throws IOException {
    return MtConnectXml.parse(bytes(source));
  }

  static InputStream bytes(String source) {
    return new ByteArrayInputStream(source.getBytes(UTF_8));
  }

  static InputStream fragmented(String source) {
    return new ByteArrayInputStream(source.getBytes(UTF_8)) {
      @Override
      public int read(byte[] buffer, int offset, int count) {
        return super.read(buffer, offset, Math.min(1, count));
      }
    };
  }
}
