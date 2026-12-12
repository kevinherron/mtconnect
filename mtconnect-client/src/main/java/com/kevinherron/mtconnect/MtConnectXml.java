package com.kevinherron.mtconnect;

import static javax.xml.stream.XMLStreamConstants.*;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Namespace-aware StAX decoder for MTConnect XML. The caller owns the input stream. */
public final class MtConnectXml {
  public static final int DEFAULT_MAX_BYTES = 32 * 1024 * 1024;

  private static final Set<String> ROOTS =
      Set.of("MTConnectDevices", "MTConnectStreams", "MTConnectAssets", "MTConnectError");
  private static final Pattern NAMESPACE =
      Pattern.compile("urn:mtconnect[.](?:com|org):([^:]+):[0-9]+(?:[.][0-9]+)++");

  private MtConnectXml() {}

  static boolean isNamespace(String namespace, String family) {
    if (namespace.isEmpty()) {
      return true;
    }
    var match = NAMESPACE.matcher(namespace);
    return match.matches() && family.equals(match.group(1));
  }

  /** Reads exactly one complete XML document, enforcing the default byte limit. */
  public static MtConnectDocument parse(InputStream input) throws IOException {
    return parse(input, DEFAULT_MAX_BYTES);
  }

  public static MtConnectDocument parse(InputStream input, int maxBytes) throws IOException {
    return decode(input, maxBytes, null);
  }

  /**
   * Delivers observations synchronously in wire order, without retaining previous observations. A
   * malformed tail may be detected after callbacks have run. For atomic delivery use parse.
   */
  public static Header readObservations(
      InputStream input, int maxBytes, Consumer<Observation> consumer) throws IOException {
    MtConnectDocument result = decode(input, maxBytes, Objects.requireNonNull(consumer));
    if (!(result instanceof Streams)) {
      throw new MtConnectParseException("Expected MTConnectStreams");
    }
    return result.header();
  }

  static MtConnectDocument decode(InputStream input, int maxBytes, Consumer<Observation> consumer)
      throws IOException {
    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");

    var limited = new LimitedInput(input, maxBytes);
    try {
      var reader = factory.createXMLStreamReader(limited);
      try {
        return new Decoder(reader, consumer).document();
      } finally {
        reader.close();
      }
    } catch (XMLStreamException e) {
      // StAX wraps transport errors, sometimes without retaining a nested exception.
      if (limited.failure != null) {
        throw limited.failure;
      }
      throw new MtConnectParseException("Invalid MTConnect XML: " + e.getMessage(), e);
    }
  }

  private static final class Decoder {
    private final XMLStreamReader reader;
    private final Consumer<Observation> consumer;
    private final List<Observation> observations = new ArrayList<>();
    private String namespace;
    private int elements;

    Decoder(XMLStreamReader reader, Consumer<Observation> consumer) {
      this.reader = reader;
      this.consumer = consumer;
    }

    MtConnectDocument document() throws XMLStreamException, MtConnectParseException {
      while (reader.hasNext() && reader.next() != START_ELEMENT) {
        rejectDtd();
      }
      QName name = reader.getName();
      namespace = name.getNamespaceURI();
      String localName = name.getLocalPart();
      if (!ROOTS.contains(localName) || !isNamespace(namespace, localName)) {
        throw new MtConnectParseException("Unknown MTConnect document " + name);
      }
      XmlElement root =
          element(1, Map.of(), localName.equals("MTConnectStreams") ? StreamPath.ROOT : null);
      while (reader.hasNext()) {
        reader.next();
      }

      Header header = Header.read(requiredChild(root, "Header"));
      return switch (localName) {
        case "MTConnectDevices" -> devices(header, root);
        case "MTConnectAssets" -> assets(header, root);
        case "MTConnectError" -> errors(header, root);
        case "MTConnectStreams" -> {
          requiredChild(root, "Streams");
          if (header.nextSequence() == null) {
            throw new MtConnectParseException("Missing nextSequence");
          }
          observations.sort(Comparator.comparing(Observation::sequence));
          yield new Streams(header, observations, root);
        }
        default -> throw new AssertionError(localName);
      };
    }

    private void rejectDtd() throws MtConnectParseException {
      if (reader.getEventType() == DTD || reader.getEventType() == ENTITY_REFERENCE) {
        throw new MtConnectParseException("DTDs and entities are disabled");
      }
    }

    private XmlElement element(int depth, Map<String, String> inherited, StreamPath path)
        throws XMLStreamException, MtConnectParseException {
      if (depth > 128 || ++elements > 500_000 || reader.getAttributeCount() > 256) {
        throw new MtConnectParseException("XML structural limit exceeded");
      }
      Map<String, String> namespaces = inherited;
      if (reader.getNamespaceCount() > 0) {
        var declarations = new HashMap<>(inherited);
        for (int i = 0; i < reader.getNamespaceCount(); i++) {
          declarations.put(
              Objects.toString(reader.getNamespacePrefix(i), ""),
              Objects.toString(reader.getNamespaceURI(i), ""));
        }
        if (declarations.size() > 128) {
          throw new MtConnectParseException("Too many XML namespaces");
        }
        namespaces = Map.copyOf(declarations);
      }

      var name = reader.getName();
      var attributes = new HashMap<QName, String>();
      for (int i = 0; i < reader.getAttributeCount(); i++) {
        attributes.put(reader.getAttributeName(i), reader.getAttributeValue(i));
      }

      var children = new ArrayList<XmlElement>();
      var segments = new ArrayList<String>();
      var text = new StringBuilder();
      while (reader.hasNext()) {
        switch (reader.next()) {
          case START_ELEMENT -> {
            StreamPath next =
                path != null && namespace.equals(reader.getName().getNamespaceURI())
                    ? path.descend(depth, reader)
                    : null;
            XmlElement child = element(depth + 1, namespaces, next);
            if (path != null
                && path.category != null
                && (child.attribute("dataItemId") != null
                    || child.name().getNamespaceURI().equals(namespace))) {
              Observation observation = path.observation(child);
              if (consumer == null) {
                observations.add(observation);
              } else {
                consumer.accept(observation);
              }
            }
            // When streaming, discard completed component and device groups as well. A large
            // sample may contain many small groups rather than a single list of observations.
            if (consumer != null && path != null && depth >= 2) {
              continue;
            }
            segments.add(text.toString());
            text.setLength(0);
            children.add(child);
          }
          case CHARACTERS, CDATA, SPACE -> {
            if (consumer == null || path == null) {
              text.append(reader.getText());
            }
          }
          case END_ELEMENT -> {
            segments.add(text.toString());
            return new XmlElement(name, attributes, namespaces, segments, children);
          }
          default -> rejectDtd();
        }
      }
      throw new MtConnectParseException("Unclosed " + name);
    }

    private XmlElement requiredChild(XmlElement parent, String local)
        throws MtConnectParseException {
      QName expected = new QName(namespace, local);
      var matching = parent.children().stream().filter(e -> e.name().equals(expected)).toList();
      if (matching.size() != 1) {
        throw new MtConnectParseException("Expected one " + local + " under " + parent.name());
      }
      return matching.get(0);
    }

    private List<XmlElement> contents(XmlElement parent, String container) {
      return parent.standardChild(namespace, container).map(XmlElement::children).orElse(List.of());
    }

    private Devices devices(Header header, XmlElement root) throws MtConnectParseException {
      var devices = new ArrayList<Component>();
      for (XmlElement child : requiredChild(root, "Devices").children()) {
        boolean standard =
            child.name().getNamespaceURI().equals(namespace)
                && (child.localName().equals("Agent") || child.localName().equals("Device"));
        if (standard || (child.attribute("id") != null && child.attribute("uuid") != null)) {
          devices.add(component(child));
        }
      }
      return new Devices(header, devices, root);
    }

    private Component component(XmlElement source) throws MtConnectParseException {
      source.required("id");
      var components = new ArrayList<Component>();
      var items = new ArrayList<DataItem>();
      for (XmlElement child : contents(source, "Components")) {
        if (child.attribute("id") != null || child.name().getNamespaceURI().equals(namespace)) {
          components.add(component(child));
        }
      }
      for (XmlElement item : contents(source, "DataItems")) {
        if (!item.name().equals(new QName(namespace, "DataItem"))
            && (item.attribute("id") == null
                || item.attribute("type") == null
                || item.attribute("category") == null)) {
          continue;
        }
        item.required("id");
        item.required("type");
        item.required("category");
        items.add(new DataItem(item));
      }
      var compositions = new ArrayList<XmlElement>();
      for (XmlElement entry : contents(source, "Compositions")) {
        if (!entry.name().equals(new QName(namespace, "Composition"))
            && (entry.attribute("id") == null || entry.attribute("type") == null)) {
          continue;
        }
        entry.required("id");
        entry.required("type");
        compositions.add(entry);
      }
      return new Component(source, components, items, compositions, contents(source, "References"));
    }

    private Assets assets(Header header, XmlElement root) throws MtConnectParseException {
      var assets = new ArrayList<Asset>();
      for (XmlElement asset : requiredChild(root, "Assets").children()) {
        if (asset.attribute("assetId") == null
            && !asset.name().getNamespaceURI().equals(namespace)) {
          continue;
        }
        assets.add(
            new Asset(
                asset.required("assetId"), Header.timestamp(asset.required("timestamp")), asset));
      }
      return new Assets(header, assets, root);
    }

    private Errors errors(Header header, XmlElement root) throws MtConnectParseException {
      var errors = new ArrayList<Errors.Problem>();
      XmlElement container = root.standardChild(namespace, "Errors").orElse(root);
      for (XmlElement problem : container.children()) {
        if (!problem.name().getNamespaceURI().equals(namespace)) {
          continue;
        }
        if (problem.localName().equals("Error")) {
          errors.add(new Errors.Problem(problem.required("errorCode"), problem.text()));
          continue;
        }

        // The 2.7 schema substitutes concrete elements for Error. Some agents
        // also send the legacy attribute. Preserve that explicit wire code.
        String code =
            switch (problem.localName()) {
              case "AssetNotFound" -> "ASSET_NOT_FOUND";
              case "InternalError" -> "INTERNAL_ERROR";
              case "InvalidParameterValue" -> "INVALID_PARAMETER_VALUE";
              case "InvalidQueryParameter" -> "INVALID_QUERY_PARAMETER";
              case "InvalidRequest" -> "INVALID_REQUEST";
              case "InvalidURI" -> "INVALID_URI";
              case "InvalidXPath" -> "INVALID_XPATH";
              case "NoDevice" -> "NO_DEVICE";
              case "OutOfRange" -> "OUT_OF_RANGE";
              case "QueryError" -> "QUERY_ERROR";
              case "TooMany" -> "TOO_MANY";
              case "Unauthorized" -> "UNAUTHORIZED";
              case "Unsupported" -> "UNSUPPORTED";
              default -> null;
            };
        if (code != null) {
          String explicit = problem.attribute("errorCode");
          String message =
              problem.standardChild(namespace, "ErrorMessage").map(XmlElement::text).orElse("");
          errors.add(new Errors.Problem(explicit == null ? code : explicit, message));
        }
      }
      if (errors.isEmpty()) {
        throw new MtConnectParseException("Missing Error");
      }
      return new Errors(header, errors, root);
    }
  }

  // Match the full Streams path. An extension or an asset may contain its own nested streams.
  private record StreamPath(String deviceUuid, String componentId, String category) {
    static final StreamPath ROOT = new StreamPath(null, null, null);

    StreamPath descend(int parentDepth, XMLStreamReader child) {
      String name = child.getLocalName();
      return switch (parentDepth) {
        case 1 -> name.equals("Streams") ? this : null;
        case 2 ->
            name.equals("DeviceStream")
                ? new StreamPath(child.getAttributeValue("", "uuid"), null, null)
                : null;
        case 3 ->
            name.equals("ComponentStream")
                ? new StreamPath(deviceUuid, child.getAttributeValue("", "componentId"), null)
                : null;
        case 4 ->
            switch (name) {
              case "Samples" -> new StreamPath(deviceUuid, componentId, "SAMPLE");
              case "Events" -> new StreamPath(deviceUuid, componentId, "EVENT");
              case "Condition", "Conditions" ->
                  new StreamPath(deviceUuid, componentId, "CONDITION");
              default -> null;
            };
        default -> null;
      };
    }

    Observation observation(XmlElement element) throws MtConnectParseException {
      if (deviceUuid == null
          || deviceUuid.isBlank()
          || componentId == null
          || componentId.isBlank()) {
        throw new MtConnectParseException(
            "Observation lacks DeviceStream uuid or ComponentStream componentId");
      }
      return new Observation(
          deviceUuid,
          componentId,
          category,
          element.required("dataItemId"),
          Header.unsigned(element.required("sequence"), "sequence"),
          Header.timestamp(element.required("timestamp")),
          element);
    }
  }

  private static final class LimitedInput extends FilterInputStream {
    private long remaining;
    private IOException failure;

    LimitedInput(InputStream input, int limit) {
      super(input);
      if (limit <= 0) {
        throw new IllegalArgumentException("maxBytes must be positive");
      }
      remaining = limit;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      try {
        int count = super.read(bytes, offset, (int) Math.min(length, remaining + 1));
        if (count > 0) {
          consume(count);
        }
        return count;
      } catch (IOException e) {
        failure = e;
        throw e;
      }
    }

    @Override
    public int read() throws IOException {
      try {
        int value = super.read();
        if (value >= 0) {
          consume(1);
        }
        return value;
      } catch (IOException e) {
        failure = e;
        throw e;
      }
    }

    private void consume(int count) throws MtConnectParseException {
      remaining -= count;
      if (remaining < 0) {
        throw new MtConnectParseException("Document byte limit exceeded");
      }
    }

    @Override
    public void close() {
      // The stream may hold more parts and belongs to the caller.
    }
  }
}
