package com.kevinherron.opcua.mtconnect;

import com.kevinherron.mtconnect.Component;
import com.kevinherron.mtconnect.DataItem;
import com.kevinherron.mtconnect.XmlElement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalQueries;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.eclipse.milo.opcua.sdk.server.nodes.UaNode;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.structured.Range;

/** Instance declarations from OPC 30070-1 §9. Non-model properties use the instance namespace. */
record Metadata(Nodes nodes, UaNode owner) {
  private static final String[] CALIBRATION_DATES = {"CalibrationDate", "NextCalibrationDate"};
  private static final String[] CONSTRAINT_BOUNDS = {"Minimum", "Maximum", "Nominal"};

  // Within a standard declaration only a child in its own namespace supplies metadata.
  // A vendor may legally reuse names like Filters, Minimum or SensorConfiguration.
  static List<XmlElement> elements(XmlElement parent, String name) {
    String parentNs = parent.name().getNamespaceURI();
    List<XmlElement> children = parent.children();
    List<XmlElement> matches = null;
    for (int i = 0, size = children.size(); i < size; i++) {
      XmlElement child = children.get(i);
      if (child.localName().equals(name) && child.name().getNamespaceURI().equals(parentNs)) {
        if (matches == null) {
          matches = new ArrayList<>();
        }
        matches.add(child);
      }
    }
    return matches == null ? List.of() : matches;
  }

  private static XmlElement element(XmlElement parent, String name) {
    String parentNs = parent.name().getNamespaceURI();
    List<XmlElement> children = parent.children();
    for (int i = 0, size = children.size(); i < size; i++) {
      XmlElement child = children.get(i);
      if (child.localName().equals(name) && child.name().getNamespaceURI().equals(parentNs)) {
        return child;
      }
    }
    return null;
  }

  private void property(String name, NodeId type, Object value) {
    if (value != null) {
      nodes.property(owner, nodes.model.name(name), type, value);
    }
  }

  private void extension(String name, String value) {
    if (value != null) {
      nodes.property(owner, nodes.local(name), NodeIds.String, value);
    }
  }

  private void string(String name, String value) {
    property(name, NodeIds.String, value);
  }

  private void number(String name, NodeId type, String value, Function<String, Number> parse) {
    if (value == null) {
      return;
    }
    try {
      property(name, type, parse.apply(value.strip()));
    } catch (NumberFormatException e) {
      extension("Raw" + name, value);
    }
  }

  private void enumeration(String name, String type, String value) {
    if (value == null) {
      return;
    }
    NodeId dataType = nodes.model.id(type);
    Integer field = nodes.model.enumeration(dataType).get(value);
    if (field != null) {
      property(name, dataType, field);
    } else {
      extension("Raw" + name, value);
    }
  }

  private Metadata child(String name, NodeId type) {
    String path = owner.getNodeId().getIdentifier() + "/" + name;
    var node = nodes.object(path, nodes.model.name(name), type, false);
    nodes.link(owner.getNodeId(), NodeIds.HasComponent, node.getNodeId());
    return new Metadata(nodes, node);
  }

  void component(Component component, boolean device) {
    var xml = component.element();
    string("XmlId", component.id());
    string(
        "Name",
        device ? Objects.requireNonNullElse(component.name(), component.id()) : component.name());
    string(
        "Uuid",
        device ? Objects.requireNonNullElse(component.uuid(), component.id()) : component.uuid());
    string("NativeName", xml.attribute("nativeName"));
    number("SampleRate", NodeIds.Float, xml.attribute("sampleRate"), Float::valueOf);
    number("SampleInterval", NodeIds.Float, xml.attribute("sampleInterval"), Float::valueOf);
    if (device) {
      // Include the complete device subtree once, so post-companion metadata on
      // components and compositions can be recovered without duplicating every branch.
      extension("Declaration", xml.toXml());
      string("Iso841Class", xml.attribute("iso841Class"));
      string("Version", xml.attribute("version"));
      extension("MTConnectVersion", xml.attribute("mtconnectVersion"));
    }

    component
        .description()
        .ifPresent(
            d -> {
              var description = child("Description", nodes.model.id("MTDescriptionType"));
              description.string("Data", d.text().strip());
              description.string("Manufacturer", d.attribute("manufacturer"));
              description.string("SerialNumber", d.attribute("serialNumber"));
              description.string("Station", d.attribute("station"));
              description.extension("Model", d.attribute("model"));
            });
    component.configuration().ifPresent(this::configuration);
  }

  private void configuration(XmlElement configuration) {
    XmlElement sensor = element(configuration, "SensorConfiguration");
    NodeId type =
        sensor != null
            ? nodes.model.id("MTSensorConfigurationType")
            : nodes.model.resolve("ConfigurationType", "MTConfigurationType", null);
    var config = child("Configuration", type);
    config.extension("Xml", configuration.toXml());
    if (sensor != null) {
      config.sensorConfiguration(sensor);
    }
  }

  private void sensorConfiguration(XmlElement xml) {
    // The spelling in the published declaration is intentional here.
    XmlElement firmware = element(xml, "FirmwareVersion");
    string("FirwareVersion", firmware == null ? "" : firmware.text());
    calibration(xml);
    XmlElement channels = element(xml, "Channels");
    if (channels != null) {
      channels(channels);
    }
  }

  private void channels(XmlElement channels) {
    String path = owner.getNodeId().getIdentifier() + "/channels";
    var folder = nodes.folder(owner.getNodeId(), path, nodes.model.name("Channels"));
    for (var channel : elements(channels, "Channel")) {
      String number = channel.attribute("number");
      if (number == null) {
        continue;
      }

      var node =
          nodes.object(
              path + "/" + Nodes.segment(number),
              nodes.local("Channel[" + number + "]"),
              nodes.model.id("MTChannelType"),
              false);
      nodes.link(folder.getNodeId(), NodeIds.Organizes, node.getNodeId());

      var metadata = new Metadata(nodes, node);
      metadata.number("Number", NodeIds.Int32, number, Integer::valueOf);
      metadata.string("Name", channel.attribute("name"));
      XmlElement description = element(channel, "Description");
      if (description != null) {
        metadata.string("MTDescription", description.text());
      }
      metadata.calibration(channel);
    }
  }

  // Native calibration fields can be xs:date. Interpret a date without a
  // zone at midnight UTC, independent of the host machine's default zone.
  private static Instant calibrationTime(String value) {
    String text = value.strip();
    if (text.contains("T")) {
      return Instant.parse(text);
    }
    var date = DateTimeFormatter.ISO_DATE.parse(text);
    var offset = date.query(TemporalQueries.offset());
    return LocalDate.from(date)
        .atStartOfDay()
        .toInstant(Objects.requireNonNullElse(offset, ZoneOffset.UTC));
  }

  private void calibration(XmlElement xml) {
    XmlElement initials = element(xml, "CalibrationInitials");
    if (initials != null) {
      string("CalibrationInitials", initials.text());
    }
    for (String name : CALIBRATION_DATES) {
      XmlElement date = element(xml, name);
      if (date != null) {
        try {
          property(name, NodeIds.UtcTime, new DateTime(calibrationTime(date.text())));
        } catch (java.time.DateTimeException e) {
          extension("Raw" + name, date.text());
        }
      }
    }
  }

  void composition(XmlElement c) {
    string("XmlId", c.attribute("id"));
    string("MTTypeName", c.attribute("type"));
    string("Name", c.attribute("name"));
    string("Uuid", c.attribute("uuid"));
  }

  void item(DataItem item) {
    XmlElement xml = item.element();
    string("XmlId", item.id());
    string("Name", item.name());
    string("MTTypeName", item.type());
    string("MTSubTypeName", item.subType());
    enumeration("Category", "MTCategoryType", item.category());
    enumeration("Representation", "MTRepresentationType", item.representation());
    enumeration("CoordinateSystem", "MTCoordinateSystemType", xml.attribute("coordinateSystem"));
    enumeration("Statistic", "MTStatisticType", xml.attribute("statistic"));
    if (!"TIME_SERIES".equals(item.representation())) {
      number("SampleRate", NodeIds.Double, xml.attribute("sampleRate"), Double::valueOf);
    }
    number("SignificantDigits", NodeIds.Int16, xml.attribute("significantDigits"), Short::valueOf);
    string("Units", item.units());
    string("NativeUnits", xml.attribute("nativeUnits"));
    item.source().ifPresent(source -> string("SourceData", source.text()));
    XmlElement initialValue = element(xml, "InitialValue");
    if (initialValue != null) {
      number("InitialValue", NodeIds.Double, initialValue.text(), Double::valueOf);
    }
    XmlElement resetTrigger = element(xml, "ResetTrigger");
    if (resetTrigger != null) {
      enumeration("ResetTrigger", "MTResetTriggerType", resetTrigger.text().strip());
    }
    XmlElement filters = element(xml, "Filters");
    if (filters != null) {
      for (var filter : elements(filters, "Filter")) {
        String filterType = filter.attribute("type");
        if ("MINIMUM_DELTA".equals(filterType)) {
          number("MinimumDeltaFilter", NodeIds.Float, filter.text(), Float::valueOf);
        } else if ("PERIOD".equals(filterType)) {
          number("PeriodFilter", NodeIds.Float, filter.text(), Float::valueOf);
        }
      }
    }

    if ("SAMPLE".equals(item.category())) {
      String unit =
          Objects.toString(
              item.units(), "PATH_POSITION".equals(item.type()) ? "MILLIMETER_3D" : "");
      nodes.property(
          owner,
          vector(item) ? nodes.model.name("EngineeringUnits") : Nodes.ENGINEERING_UNITS,
          NodeIds.EUInformation,
          EngineeringUnits.of(unit));
    }
    item.constraints().ifPresent(c -> constraints(item, c));
    // Preserve metadata introduced after the companion release and vendor extensions.
    extension("Declaration", xml.toXml());
  }

  static boolean vector(DataItem item) {
    return "PATH_POSITION".equals(item.type())
        || Objects.toString(item.units(), "").endsWith("_3D");
  }

  private void constraints(DataItem item, XmlElement xml) {
    var constraints = child("Constraints", nodes.model.id("MTConstraintType"));
    XmlElement min = null;
    XmlElement max = null;
    for (String key : CONSTRAINT_BOUNDS) {
      XmlElement bound = element(xml, key);
      if (bound != null) {
        constraints.number(key, NodeIds.Float, bound.text(), Float::valueOf);
        if ("Minimum".equals(key)) {
          min = bound;
        } else if ("Maximum".equals(key)) {
          max = bound;
        }
      }
    }
    var values = elements(xml, "Value");
    if (!values.isEmpty()) {
      String[] texts = new String[values.size()];
      for (int i = 0; i < texts.length; i++) {
        texts[i] = values.get(i).text();
      }
      constraints.property("Values", NodeIds.String, texts);
    }
    if ("SAMPLE".equals(item.category()) && !vector(item) && min != null && max != null) {
      try {
        var range = new Range(Double.valueOf(min.text()), Double.valueOf(max.text()));
        nodes.property(owner, Nodes.EU_RANGE, NodeIds.Range, range);
      } catch (NumberFormatException ignored) {
        // Both raw constraints are still available in Declaration.
      }
    }
  }
}
