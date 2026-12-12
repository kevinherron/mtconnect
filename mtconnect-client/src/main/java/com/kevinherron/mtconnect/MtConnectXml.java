package com.kevinherron.mtconnect;

import static javax.xml.stream.XMLStreamConstants.*;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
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
  private static final Comparator<Observation> BY_SEQUENCE =
      Comparator.comparing(Observation::sequence);
  private static final List<String> EMPTY_TEXT = List.of("");
  private static final int MAX_REUSED_DOCUMENTS = 4096;
  private static final ThreadLocal<ReusableFactory> FACTORY =
      ThreadLocal.withInitial(ReusableFactory::new);

  private MtConnectXml() {}

  static XMLInputFactory createFactory(boolean reuseInstance) {
    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    if (reuseInstance && factory.isPropertySupported("reuse-instance")) {
      factory.setProperty("reuse-instance", Boolean.TRUE);
    }
    return factory;
  }

  static boolean isNamespace(String namespace, String family) {
    if (namespace.isEmpty()) {
      return true;
    }
    if (family.isEmpty() || family.indexOf(':') >= 0) {
      return false;
    }
    if (!namespace.startsWith("urn:mtconnect.org:")
        && !namespace.startsWith("urn:mtconnect.com:")) {
      return false;
    }
    int len = namespace.length();
    int familyLen = family.length();
    int colon = 18 + familyLen;
    if (colon >= len
        || !namespace.regionMatches(18, family, 0, familyLen)
        || namespace.charAt(colon) != ':') {
      return false;
    }

    int i = colon + 1;
    int majorDigits = 0;
    while (i < len && isAsciiDigit(namespace.charAt(i))) {
      i++;
      majorDigits++;
    }
    if (majorDigits == 0) {
      return false;
    }

    int segments = 0;
    while (i < len) {
      if (namespace.charAt(i) != '.') {
        return false;
      }
      i++;
      int segDigits = 0;
      while (i < len && isAsciiDigit(namespace.charAt(i))) {
        i++;
        segDigits++;
      }
      if (segDigits == 0) {
        return false;
      }
      segments++;
    }
    return segments > 0;
  }

  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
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
    ReusableFactory holder = FACTORY.get();
    if (holder.inUse) {
      return decode(createFactory(false), input, maxBytes, consumer);
    }
    holder.inUse = true;
    try {
      MtConnectDocument document = decode(holder.factory, input, maxBytes, consumer);
      if (++holder.documents >= MAX_REUSED_DOCUMENTS) {
        holder.reset();
      }
      return document;
    } catch (IOException | RuntimeException e) {
      holder.reset();
      throw e;
    } finally {
      holder.inUse = false;
    }
  }

  private static final class ReusableFactory {
    XMLInputFactory factory = createFactory(true);
    int documents;
    boolean inUse;

    void reset() {
      factory = createFactory(true);
      documents = 0;
    }
  }

  static MtConnectDocument decode(
      XMLInputFactory factory, InputStream input, int maxBytes, Consumer<Observation> consumer)
      throws IOException {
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
      IOException failure = limited.failure;
      if (failure != null) {
        throw failure;
      }
      throw new MtConnectParseException("Invalid MTConnect XML: " + e.getMessage(), e);
    } finally {
      // OpenJDK XMLStreamReaderImpl retains a reference to its input source after close().
      limited.clear();
    }
  }

  private static final class Decoder {
    private final XMLStreamReader reader;
    private final Consumer<Observation> consumer;
    private final List<Observation> observations;
    private final Map<String, QName> defaultNamespaceNames = new HashMap<>(16);
    private final String[] lastWhitespace = new String[16];
    private String namespace;
    private int elements;
    private int streamsCount;
    private BigInteger lastSequence;
    private boolean inOrder = true;
    private String lastTimestampText;
    private Instant lastTimestamp;

    Decoder(XMLStreamReader reader, Consumer<Observation> consumer) {
      this.reader = reader;
      this.consumer = consumer;
      this.observations = consumer == null ? new ArrayList<>(16) : null;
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
          if (consumer == null) {
            requiredChild(root, "Streams");
          } else if (streamsCount != 1) {
            throw new MtConnectParseException("Expected one Streams under " + root.name());
          }
          if (header.nextSequence() == null) {
            throw new MtConnectParseException("Missing nextSequence");
          }
          if (consumer == null) {
            if (!inOrder && observations.size() > 1) {
              observations.sort(BY_SEQUENCE);
            }
            yield new Streams(header, observations, root);
          }
          yield new Streams(header, List.of(), root);
        }
        default -> throw new AssertionError(localName);
      };
    }

    private void rejectDtd() throws MtConnectParseException {
      if (reader.getEventType() == DTD || reader.getEventType() == ENTITY_REFERENCE) {
        throw new MtConnectParseException("DTDs and entities are disabled");
      }
    }

    private boolean inDocumentNamespace() {
      String uri = reader.getNamespaceURI();
      return namespace.isEmpty() ? (uri == null || uri.isEmpty()) : namespace.equals(uri);
    }

    private Map<String, String> checkAndReadNamespaces(int depth, Map<String, String> inherited)
        throws MtConnectParseException {
      if (depth > 128 || ++elements > 500_000 || reader.getAttributeCount() > 256) {
        throw new MtConnectParseException("XML structural limit exceeded");
      }
      int nsCount = reader.getNamespaceCount();
      if (nsCount == 0) {
        return inherited;
      }
      var declarations = new HashMap<>(inherited);
      for (int i = 0; i < nsCount; i++) {
        declarations.put(
            Objects.toString(reader.getNamespacePrefix(i), ""),
            Objects.toString(reader.getNamespaceURI(i), ""));
      }
      if (declarations.size() > 128) {
        throw new MtConnectParseException("Too many XML namespaces");
      }
      return Map.copyOf(declarations);
    }

    private QName elementName() {
      String prefix = reader.getPrefix();
      String uri = reader.getNamespaceURI();
      String localName = reader.getLocalName();
      if ((prefix == null || prefix.isEmpty())
          && (namespace.isEmpty() ? (uri == null || uri.isEmpty()) : namespace.equals(uri))) {
        QName cached = defaultNamespaceNames.get(localName);
        if (cached == null) {
          cached = new QName(namespace, localName);
          defaultNamespaceNames.put(localName, cached);
        }
        return cached;
      }
      return new QName(uri == null ? "" : uri, localName, prefix == null ? "" : prefix);
    }

    private Map<QName, String> readAttributes() {
      int attrCount = reader.getAttributeCount();
      return switch (attrCount) {
        case 0 -> Map.of();
        case 1 -> Map.of(attributeName(0), reader.getAttributeValue(0));
        case 2 ->
            Map.of(
                attributeName(0),
                reader.getAttributeValue(0),
                attributeName(1),
                reader.getAttributeValue(1));
        case 3 ->
            Map.of(
                attributeName(0),
                reader.getAttributeValue(0),
                attributeName(1),
                reader.getAttributeValue(1),
                attributeName(2),
                reader.getAttributeValue(2));
        case 4 ->
            Map.of(
                attributeName(0),
                reader.getAttributeValue(0),
                attributeName(1),
                reader.getAttributeValue(1),
                attributeName(2),
                reader.getAttributeValue(2),
                attributeName(3),
                reader.getAttributeValue(3));
        case 5 ->
            Map.of(
                attributeName(0),
                reader.getAttributeValue(0),
                attributeName(1),
                reader.getAttributeValue(1),
                attributeName(2),
                reader.getAttributeValue(2),
                attributeName(3),
                reader.getAttributeValue(3),
                attributeName(4),
                reader.getAttributeValue(4));
        case 6 ->
            Map.of(
                attributeName(0),
                reader.getAttributeValue(0),
                attributeName(1),
                reader.getAttributeValue(1),
                attributeName(2),
                reader.getAttributeValue(2),
                attributeName(3),
                reader.getAttributeValue(3),
                attributeName(4),
                reader.getAttributeValue(4),
                attributeName(5),
                reader.getAttributeValue(5));
        default -> {
          @SuppressWarnings("unchecked")
          Map.Entry<QName, String>[] entries = new Map.Entry[attrCount];
          for (int i = 0; i < attrCount; i++) {
            entries[i] = Map.entry(attributeName(i), reader.getAttributeValue(i));
          }
          yield Map.ofEntries(entries);
        }
      };
    }

    private QName attributeName(int index) {
      String attrUri = reader.getAttributeNamespace(index);
      String attrLocal = reader.getAttributeLocalName(index);
      if (attrUri == null || attrUri.isEmpty()) {
        return XmlElement.unqualified(attrLocal);
      }
      String attrPrefix = reader.getAttributePrefix(index);
      return new QName(attrUri, attrLocal, attrPrefix == null ? "" : attrPrefix);
    }

    private XmlElement element(int depth, Map<String, String> inherited, StreamPath path)
        throws XMLStreamException, MtConnectParseException {
      Map<String, String> namespaces = checkAndReadNamespaces(depth, inherited);
      QName name = elementName();
      Map<QName, String> attributes = readAttributes();

      List<XmlElement> children = null;
      List<String> segments = null;
      String singleText = null;
      StringBuilder textBuf = null;

      while (reader.hasNext()) {
        switch (reader.next()) {
          case START_ELEMENT -> {
            StreamPath next =
                path != null && inDocumentNamespace() ? path.descend(depth, reader) : null;
            if (consumer != null && next != null) {
              if (depth == 1) {
                streamsCount++;
              }
              traverseStreamContainer(depth + 1, namespaces, next);
              continue;
            }

            XmlElement child = element(depth + 1, namespaces, next);
            if (path != null && path.category != null) {
              String dataItemId = child.attribute("dataItemId");
              if (dataItemId != null || child.name().getNamespaceURI().equals(namespace)) {
                Observation observation = observation(path, child, dataItemId);
                if (consumer == null) {
                  BigInteger seq = observation.sequence();
                  if (inOrder && lastSequence != null && seq.compareTo(lastSequence) < 0) {
                    inOrder = false;
                  }
                  lastSequence = seq;
                  observations.add(observation);
                } else {
                  consumer.accept(observation);
                }
              }
            }

            if (consumer != null && path != null && depth >= 2) {
              continue;
            }

            String segment;
            if (textBuf != null && textBuf.length() > 0) {
              segment = textBuf.toString();
              textBuf.setLength(0);
            } else if (singleText != null) {
              segment = singleText;
              singleText = null;
            } else {
              segment = "";
            }
            if (children == null) {
              children = new ArrayList<>();
              segments = new ArrayList<>();
            }
            segments.add(segment);
            children.add(child);
          }
          case CHARACTERS, CDATA, SPACE -> {
            if (consumer == null || path == null) {
              int textLen = reader.getTextLength();
              if (textLen > 0) {
                char[] chars = reader.getTextCharacters();
                int start = reader.getTextStart();
                if (textBuf != null && textBuf.length() > 0) {
                  textBuf.append(chars, start, textLen);
                } else if (singleText == null) {
                  singleText = readTextChunk(depth, chars, start, textLen);
                } else {
                  if (textBuf == null) {
                    textBuf = new StringBuilder(singleText.length() + textLen);
                  }
                  textBuf.append(singleText).append(chars, start, textLen);
                  singleText = null;
                }
              }
            }
          }
          case END_ELEMENT -> {
            String segment;
            if (textBuf != null && textBuf.length() > 0) {
              segment = textBuf.toString();
            } else if (singleText != null) {
              segment = singleText;
            } else {
              segment = "";
            }
            if (children == null) {
              List<String> leafText = segment.isEmpty() ? EMPTY_TEXT : List.of(segment);
              return new XmlElement(name, attributes, namespaces, leafText, List.of());
            }
            segments.add(segment);
            return new XmlElement(name, attributes, namespaces, segments, children);
          }
          default -> rejectDtd();
        }
      }
      throw new MtConnectParseException("Unclosed " + name);
    }

    // In incremental streaming mode, traverse Streams/DeviceStream/ComponentStream/category
    // wrappers without allocating discarded XmlElement instances, while enforcing all limits.
    private void traverseStreamContainer(int depth, Map<String, String> inherited, StreamPath path)
        throws XMLStreamException, MtConnectParseException {
      Map<String, String> namespaces = checkAndReadNamespaces(depth, inherited);
      while (reader.hasNext()) {
        switch (reader.next()) {
          case START_ELEMENT -> {
            if (path.category != null) {
              boolean standard = inDocumentNamespace();
              String dataItemId = reader.getAttributeValue("", "dataItemId");
              if (dataItemId != null || standard) {
                XmlElement child = element(depth + 1, namespaces, null);
                consumer.accept(observation(path, child, dataItemId));
              } else {
                skipElement(depth + 1, namespaces);
              }
            } else {
              StreamPath next = inDocumentNamespace() ? path.descend(depth, reader) : null;
              if (next != null) {
                traverseStreamContainer(depth + 1, namespaces, next);
              } else {
                skipElement(depth + 1, namespaces);
              }
            }
          }
          case CHARACTERS, CDATA, SPACE -> {}
          case END_ELEMENT -> {
            return;
          }
          default -> rejectDtd();
        }
      }
      throw new MtConnectParseException("Unclosed stream container");
    }

    private void skipElement(int depth, Map<String, String> inherited)
        throws XMLStreamException, MtConnectParseException {
      Map<String, String> namespaces = checkAndReadNamespaces(depth, inherited);
      while (reader.hasNext()) {
        switch (reader.next()) {
          case START_ELEMENT -> skipElement(depth + 1, namespaces);
          case CHARACTERS, CDATA, SPACE -> {}
          case END_ELEMENT -> {
            return;
          }
          default -> rejectDtd();
        }
      }
      throw new MtConnectParseException("Unclosed element");
    }

    private String readTextChunk(int depth, char[] chars, int start, int length) {
      if (depth < lastWhitespace.length) {
        String cached = lastWhitespace[depth];
        if (cached != null && cached.length() == length && matches(cached, chars, start, length)) {
          return cached;
        }
      }
      String value = new String(chars, start, length);
      if (depth < lastWhitespace.length && length <= 64 && isXmlWhitespace(chars, start, length)) {
        lastWhitespace[depth] = value;
      }
      return value;
    }

    private static boolean matches(String s, char[] chars, int start, int length) {
      for (int i = 0; i < length; i++) {
        if (s.charAt(i) != chars[start + i]) {
          return false;
        }
      }
      return true;
    }

    private static boolean isXmlWhitespace(char[] chars, int start, int length) {
      for (int i = 0; i < length; i++) {
        char c = chars[start + i];
        if (c != ' ' && c != '\n' && c != '\r' && c != '\t') {
          return false;
        }
      }
      return true;
    }

    private Observation observation(StreamPath path, XmlElement element, String dataItemId)
        throws MtConnectParseException {
      if (!path.valid) {
        throw new MtConnectParseException(
            "Observation lacks DeviceStream uuid or ComponentStream componentId");
      }
      if (dataItemId == null || dataItemId.isBlank()) {
        throw new MtConnectParseException("Missing dataItemId on " + element.name());
      }
      return new Observation(
          path.deviceUuid,
          path.componentId,
          path.category,
          dataItemId,
          Header.unsigned(element.required("sequence"), "sequence"),
          parseTimestamp(element.required("timestamp")),
          element);
    }

    private Instant parseTimestamp(String text) throws MtConnectParseException {
      if (text.equals(lastTimestampText)) {
        return lastTimestamp;
      }
      Instant parsed = Header.timestamp(text);
      lastTimestampText = text;
      lastTimestamp = parsed;
      return parsed;
    }

    private XmlElement requiredChild(XmlElement parent, String local)
        throws MtConnectParseException {
      XmlElement found = null;
      List<XmlElement> children = parent.children();
      for (int i = 0; i < children.size(); i++) {
        XmlElement child = children.get(i);
        if (child.localName().equals(local) && child.name().getNamespaceURI().equals(namespace)) {
          if (found != null) {
            throw new MtConnectParseException("Expected one " + local + " under " + parent.name());
          }
          found = child;
        }
      }
      if (found == null) {
        throw new MtConnectParseException("Expected one " + local + " under " + parent.name());
      }
      return found;
    }

    private List<XmlElement> contents(XmlElement parent, String container) {
      return parent.standardChild(namespace, container).map(XmlElement::children).orElse(List.of());
    }

    private Devices devices(Header header, XmlElement root) throws MtConnectParseException {
      QName dataItemName = new QName(namespace, "DataItem");
      QName compositionName = new QName(namespace, "Composition");
      var devices = new ArrayList<Component>();
      for (XmlElement child : requiredChild(root, "Devices").children()) {
        boolean standard =
            child.name().getNamespaceURI().equals(namespace)
                && (child.localName().equals("Agent") || child.localName().equals("Device"));
        if (standard || (child.attribute("id") != null && child.attribute("uuid") != null)) {
          devices.add(component(child, dataItemName, compositionName));
        }
      }
      return new Devices(header, devices, root);
    }

    private Component component(XmlElement source, QName dataItemName, QName compositionName)
        throws MtConnectParseException {
      source.required("id");
      var components = new ArrayList<Component>();
      var items = new ArrayList<DataItem>();
      for (XmlElement child : contents(source, "Components")) {
        if (child.attribute("id") != null || child.name().getNamespaceURI().equals(namespace)) {
          components.add(component(child, dataItemName, compositionName));
        }
      }
      for (XmlElement item : contents(source, "DataItems")) {
        String id = item.attribute("id");
        String type = item.attribute("type");
        String category = item.attribute("category");
        if (!item.name().equals(dataItemName) && (id == null || type == null || category == null)) {
          continue;
        }
        if (id == null || id.isBlank()) {
          throw new MtConnectParseException("Missing id on " + item.name());
        }
        if (type == null || type.isBlank()) {
          throw new MtConnectParseException("Missing type on " + item.name());
        }
        if (category == null || category.isBlank()) {
          throw new MtConnectParseException("Missing category on " + item.name());
        }
        items.add(new DataItem(item));
      }
      var compositions = new ArrayList<XmlElement>();
      for (XmlElement entry : contents(source, "Compositions")) {
        String id = entry.attribute("id");
        String type = entry.attribute("type");
        if (!entry.name().equals(compositionName) && (id == null || type == null)) {
          continue;
        }
        if (id == null || id.isBlank()) {
          throw new MtConnectParseException("Missing id on " + entry.name());
        }
        if (type == null || type.isBlank()) {
          throw new MtConnectParseException("Missing type on " + entry.name());
        }
        compositions.add(entry);
      }
      return new Component(source, components, items, compositions, contents(source, "References"));
    }

    private Assets assets(Header header, XmlElement root) throws MtConnectParseException {
      var assets = new ArrayList<Asset>();
      for (XmlElement asset : requiredChild(root, "Assets").children()) {
        String assetId = asset.attribute("assetId");
        if (assetId == null && !asset.name().getNamespaceURI().equals(namespace)) {
          continue;
        }
        if (assetId == null || assetId.isBlank()) {
          throw new MtConnectParseException("Missing assetId on " + asset.name());
        }
        assets.add(new Asset(assetId, parseTimestamp(asset.required("timestamp")), asset));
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
  private record StreamPath(String deviceUuid, String componentId, String category, boolean valid) {
    static final StreamPath ROOT = new StreamPath(null, null, null, false);

    StreamPath descend(int parentDepth, XMLStreamReader child) {
      String name = child.getLocalName();
      return switch (parentDepth) {
        case 1 -> name.equals("Streams") ? this : null;
        case 2 ->
            name.equals("DeviceStream")
                ? new StreamPath(child.getAttributeValue("", "uuid"), null, null, false)
                : null;
        case 3 -> {
          if (!name.equals("ComponentStream")) {
            yield null;
          }
          String compId = child.getAttributeValue("", "componentId");
          boolean isValid =
              deviceUuid != null && !deviceUuid.isBlank() && compId != null && !compId.isBlank();
          yield new StreamPath(deviceUuid, compId, null, isValid);
        }
        case 4 ->
            switch (name) {
              case "Samples" -> new StreamPath(deviceUuid, componentId, "SAMPLE", valid);
              case "Events" -> new StreamPath(deviceUuid, componentId, "EVENT", valid);
              case "Condition", "Conditions" ->
                  new StreamPath(deviceUuid, componentId, "CONDITION", valid);
              default -> null;
            };
        default -> null;
      };
    }
  }

  private static final class LimitedInput extends InputStream {
    private InputStream delegate;
    private long remaining;
    private IOException failure;

    LimitedInput(InputStream input, int limit) {
      if (limit <= 0) {
        throw new IllegalArgumentException("maxBytes must be positive");
      }
      this.delegate = Objects.requireNonNull(input);
      this.remaining = limit;
    }

    void clear() {
      delegate = null;
      failure = null;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
      InputStream in = delegate;
      if (in == null) {
        return -1;
      }
      try {
        int count = in.read(bytes, offset, (int) Math.min(length, remaining + 1));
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
      InputStream in = delegate;
      if (in == null) {
        return -1;
      }
      try {
        int value = in.read();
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
