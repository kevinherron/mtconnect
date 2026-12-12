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
    int len = text.length();
    int i = text.indexOf(':') + 1;
    if (i >= len) {
      return "";
    }
    StringBuilder result = new StringBuilder(len - i);
    while (i < len) {
      while (i < len && text.charAt(i) == '_') {
        i++;
      }
      if (i >= len) {
        break;
      }
      int start = i;
      while (i < len && text.charAt(i) != '_') {
        i++;
      }
      int end = i;
      if (end - start == 2 && text.charAt(start) == 'P' && text.charAt(start + 1) == 'H') {
        result.append("PH");
      } else {
        result.append(Character.toUpperCase(text.charAt(start)));
        for (int j = start + 1; j < end; j++) {
          char c = text.charAt(j);
          if (c >= 'A' && c <= 'Z') {
            result.append((char) (c + ('a' - 'A')));
          } else if (c < 128) {
            result.append(c);
          } else {
            result.append(text.substring(j, end).toLowerCase(Locale.ROOT));
            break;
          }
        }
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
    if (value == null) {
      return null;
    }
    int colon = value.indexOf(':');
    if (colon < 0) {
      return null;
    }
    var prefix = value.substring(0, colon);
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
