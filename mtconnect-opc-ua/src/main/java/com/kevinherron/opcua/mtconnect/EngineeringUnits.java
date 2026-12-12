package com.kevinherron.opcua.mtconnect;

import java.util.Map;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;

/** OPC 30070-1 Tables 10 and 11. Pack the UN/CEFACT common code in big-endian order. */
final class EngineeringUnits {
  private static final String CEFACT = "http://www.opcfoundation.org/UA/units/un/cefact";

  private EngineeringUnits() {}

  private static Map.Entry<String, EUInformation> unit(
      String name, String code, String display, String description) {
    int id = code.isEmpty() ? -1 : code.chars().reduce(0, (n, c) -> (n << 8) | c);
    return Map.entry(
        name,
        new EUInformation(
            CEFACT, id, LocalizedText.english(display), LocalizedText.english(description)));
  }

  private static final Map<String, EUInformation> UNITS =
      Map.ofEntries(
          unit("AMPERE", "AMP", "A", "Amps"),
          unit("CELSIUS", "CEL", "°C", "Degrees Celsius"),
          unit("DECIBEL", "2N", "dB", "Sound Level"),
          unit("DEGREE", "DD", "°", "degree [unit of angle]"),
          unit("DEGREE/SECOND", "E96", "°/s", "Angular degrees per second"),
          unit(
              "DEGREE/SECOND^2",
              "M45",
              "°/s²",
              "Angular acceleration in degrees per second squared"),
          unit("HERTZ", "HTZ", "Hz", "Frequency measured in cycles per second"),
          unit("JOULE", "JOU", "J", "A measurement of energy."),
          unit("KILOGRAM", "KGM", "kg", "kilogram"),
          unit("LITER", "LTR", "l", "Litre"),
          unit("LITER/SECOND", "G51", "l/s", "Litre per second"),
          unit("MICRO_RADIAN", "B97", "µrad", "microradian - Measurement of Tilt"),
          unit("MILLIMETER", "MMT", "mm", "millimetre"),
          unit("MILLIMETER/SECOND", "C16", "mm/s", "millimetre per second"),
          unit(
              "MILLIMETER/SECOND^2",
              "M41",
              "mm/s²",
              "Acceleration in millimeters per second squared"),
          unit(
              "MILLIMETER_3D",
              "MMT",
              "mm(R³)",
              "A point in space identified by X, Y, and Z coordinates."),
          unit("NEWTON", "NEW", "N", "Force in Newtons"),
          unit("NEWTON_METER", "NU", "N·m", "Torque, a unit for force times distance."),
          unit("OHM", "OHM", "Ω", "Measure of Electrical Resistance"),
          unit("PASCAL", "PAL", "Pa", "Pressure in Newtons per square meter"),
          unit("PASCAL_SECOND", "C65", "Pa·s", "Measurement of Viscosity"),
          unit("PERCENT", "P1", "%", "Percent"),
          unit(
              "PH",
              "Q30",
              "pH",
              "pH (potential of Hydrogen) - A measure of the acidity or alkalinity of a solution"),
          unit("REVOLUTION/MINUTE", "RPM", "r/min", "revolutions per minute"),
          unit("SECOND", "SEC", "s", "second [unit of time]"),
          unit(
              "SIEMENS/METER",
              "D10",
              "S/m",
              "siemens per metre - A measurement of Electrical Conductivity"),
          unit("VOLT", "VLT", "V", "volt"),
          unit("VOLT_AMPERE", "D46", "VA", "volt - ampere"),
          unit("VOLT_AMPERE_REACTIVE", "", "VAR", "Volt-Ampere Reactive (VAR)"),
          unit("WATT", "WTT", "W", "watt"),
          unit(
              "WATT_SECOND", "J55", "W·s", "Measurement of electrical energy, equal to one Joule"));

  // The asset extension adds units outside the companion's DataItem tables.
  private static final Map<String, EUInformation> ASSET_UNITS =
      Map.ofEntries(
          unit("GRAM", "GRM", "g", "gram"),
          unit("MINUTE", "MIN", "min", "minute"),
          unit("CUBIC_MILLIMETER", "MMQ", "mm³", "cubic millimetre"));

  static EUInformation forAsset(String unit) {
    EUInformation extra = ASSET_UNITS.get(unit);
    return extra != null ? extra : of(unit);
  }

  static EUInformation of(String unit) {
    EUInformation known = UNITS.get(unit);
    if (known != null) {
      return known;
    }
    var label = LocalizedText.english(unit);
    return new EUInformation(MtConnectBinding.NAMESPACE_URI, -1, label, label);
  }
}
