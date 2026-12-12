package com.kevinherron.opcua.mtconnect;

import com.kevinherron.mtconnect.DataItem;
import com.kevinherron.mtconnect.XmlElement;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

final class Names {
  private Names() {}

  static String pascal(String text) {
    if (text == null) {
      return "";
    }
    StringBuilder result = new StringBuilder();
    for (String word : text.substring(text.indexOf(':') + 1).split("_")) {
      if (word.isEmpty()) {
        continue;
      }
      if ("PH".equals(word)) {
        result.append(word);
      } else {
        result
            .append(Character.toUpperCase(word.charAt(0)))
            .append(word.substring(1).toLowerCase(Locale.ROOT));
      }
    }
    return result.toString();
  }

  // Published spellings in OPC 30070 Tables 112 and 224, including the typo.
  static String className(String type) {
    return switch (type) {
      case "RESISTANCE" -> "ResistenceClassType";
      case "WORKHOLDING_ID" -> "WorkholdingClassType";
      default -> pascal(type) + "ClassType";
    };
  }

  // Published spellings in OPC 30070-1 §§9.11.22 and 9.11.65.
  static String subclassName(String type) {
    return switch (type) {
      case "JOG" -> "JobSubClassType";
      case "USEABLE" -> "UasbleSubClassType";
      default -> pascal(type) + "SubClassType";
    };
  }

  static String vendor(XmlElement context, String value) {
    if (value == null || !value.contains(":")) {
      return null;
    }
    var prefix = value.substring(0, value.indexOf(':'));
    return context.namespaces().getOrDefault(prefix, "urn:mtconnect:prefix:" + prefix);
  }

  static String item(DataItem item, Map<String, XmlElement> compositions) {
    String id = item.element().attribute("compositionId");
    var composition = id == null ? null : compositions.get(id);
    return pascal(item.element().attribute("statistic"))
        + (composition == null ? "" : pascal(composition.attribute("type")))
        + pascal(item.subType())
        + pascal(item.type())
        + (item.representation().equals("VALUE") ? "" : pascal(item.representation()))
        + (item.category().equals("CONDITION") ? "Condition" : "");
  }

  static String disambiguate(String base, XmlElement element, boolean repeated) {
    if (!repeated) {
      return base;
    }
    return base + "[" + Objects.toString(element.attribute("name"), element.attribute("id")) + "]";
  }
}
