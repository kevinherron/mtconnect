"""Native device declarations and their initial SHDR fields.

The taxonomy follows MTConnect 1.4 Part 2 §§4–8 and Part 5 interfaces. Group
related signals under their equipment. Keep the version-specific exceptions
in modern(), where the 1.4 compatibility XSD lacks the corresponding token.
"""

from dataclasses import dataclass
from xml.etree import ElementTree as ET


@dataclass(frozen=True)
class Station:
    version: str
    name: str
    offset: int


STATIONS = {
    "reference": Station("1.4", "Reference", 0),
    "modern": Station("2.7", "Modern", 1),
    "behavior": Station("2.7", "Behavior", 2),
    "v13": Station("1.3", "Trial13", 3),
    "v18": Station("1.8", "Trial18", 4),
    "v28": Station("2.8", "Trial28", 5),
}

# One local name, two manufacturers. Neither denotes the standard TEMPERATURE.
VENDORS = {"op": "urn:example:optics", "cl": "urn:example:cooling"}
EPOCH = "2026-01-01T00:00:00Z"
NORMAL = "NORMAL||||"


def group(parent, name):
    existing = parent.find(name)
    return existing if existing is not None else ET.SubElement(parent, name)


def component(parent, kind, key, name=None):
    return ET.SubElement(group(parent, "Components"), kind, id=key, name=name or kind)


def composition(parent, kind, key):
    return ET.SubElement(
        group(parent, "Compositions"), "Composition", id=key, type=kind
    )


class Machine:
    def __init__(self, agent, replacement=False):
        station = STATIONS[agent]
        version = station.version
        self.document = ET.Element(
            "MTConnectDevices", xmlns=f"urn:mtconnect.org:MTConnectDevices:{version}"
        )
        if agent == "modern":
            for prefix, uri in VENDORS.items():
                self.document.set(f"xmlns:{prefix}", uri)
        header = ET.SubElement(
            self.document,
            "Header",
            creationTime=EPOCH,
            version="2.8.0.7",
            instanceId="1",
            sender="simulation",
            bufferSize="4096",
            assetCount="0",
            assetBufferSize="1024",
        )
        if version >= "1.7":
            header.set("deviceModelChangeTime", EPOCH)
        devices = ET.SubElement(self.document, "Devices")
        if version == "1.8":
            # Required by the 1.8 response schema. cppagent synthesizes its
            # own Agent when loading the actual equipment from this file.
            ET.SubElement(devices, "Agent", id="agent", name="Agent", uuid="mtc-agent")
        self.device = ET.SubElement(
            devices,
            "Device",
            id="machine",
            name=station.name,
            uuid=f"mtc-{agent}",
            nativeName=f"CNC-{station.offset + 1}",
        )
        ET.SubElement(
            self.device,
            "Description",
            manufacturer="ExampleWorks",
            model="MX",
            serialNumber=f"MX-{station.offset}",
        ).text = f"{station.name} cell"
        if agent == "reference":
            # This deprecated classification survives on older CNC deployments.
            self.device.set("iso841Class", "1")
            self.device.find("Description").set("station", "Turn01")
        self.values = {}
        self.choices = {}
        self.common(agent, replacement)
        if agent == "reference":
            self.reference()
        elif agent == "modern":
            self.modern()
        elif agent == "v28":
            # MTConnect 2.8 normative XMI, SampleEnum::ELEVATION.
            self.sample(self.device, "ELEVATION", "METER", 123.5, "MEAN_SEA_LEVEL")
        elif agent == "behavior":
            self.behavior(replacement)

        # MTConnect's component children are ordered regardless of the order
        # in which related signals were declared above.
        order = [
            "Description",
            "Configuration",
            "DataItems",
            "Components",
            "Compositions",
            "References",
        ]
        for node in [self.device, *self.device.findall(".//Components/*")]:
            node[:] = sorted(node, key=lambda child: order.index(child.tag))

    def item(self, parent, category, kind, value, subtype=None, key=None, **attrs):
        name = key or "_".join(filter(None, (kind, subtype))).lower()
        if name in self.values:
            raise ValueError(f"Duplicate data item {name}")
        self.values[name] = str(value)
        if subtype:
            attrs["subType"] = subtype
        return ET.SubElement(
            group(parent, "DataItems"),
            "DataItem",
            id=name,
            category=category,
            type=kind,
            **attrs,
        )

    def sample(self, parent, kind, units, value, subtype=None, **attrs):
        return self.item(parent, "SAMPLE", kind, value, subtype, units=units, **attrs)

    def event(self, parent, kind, value, subtype=None, **attrs):
        return self.item(parent, "EVENT", kind, value, subtype, **attrs)

    def state(self, parent, kind, labels, subtype=None, **attrs):
        values = labels.split()
        item = self.event(parent, kind, values[0], subtype, **attrs)
        self.choices[item.get("id")] = values
        return item

    def common(self, agent, replacement):
        self.state(self.device, "AVAILABILITY", "AVAILABLE UNAVAILABLE", key="avail")
        self.event(self.device, "MESSAGE", "|Check power", key="note")

        self.control = component(self.device, "Controller", "control")
        self.path = component(self.control, "Path", "channel", "Channel1")
        if agent != "v13":
            self.event(
                self.path, "BLOCK", "G01 X1", key="block", representation="DISCRETE"
            )
            counter = self.event(
                self.path,
                "LINE_NUMBER" if replacement else "BLOCK_COUNT",
                123,
                "ABSOLUTE" if replacement else None,
                key="count",
                units="COUNT",
            )
            ET.SubElement(counter, "InitialValue").text = "0"
            ET.SubElement(counter, "ResetTrigger").text = "SHIFT"

        self.systems = component(self.device, "Systems", "systems")
        self.electric = component(self.systems, "Electric", "electric")
        voltage = self.sample(
            self.electric,
            "VOLTAGE",
            "VOLT",
            19.25,
            "DIRECT",
            key="voltage",
            significantDigits="6" if replacement else "4",
        )
        bounds = ET.SubElement(voltage, "Constraints")
        for tag, value in [("Minimum", "-48"), ("Maximum", "48"), ("Nominal", "24")]:
            if agent != "v13" or tag != "Nominal":
                ET.SubElement(bounds, tag).text = value
        self.sample(
            self.electric,
            "AMPERAGE",
            "AMPERE",
            "3|100|2.0 2.1 2.2",
            key="current",
            representation="TIME_SERIES",
            sampleRate="100",
        )
        hw = self.item(self.electric, "CONDITION", "HARDWARE", NORMAL, key="hw")
        if agent != "v13":
            ET.SubElement(hw, "Source", dataItemId="voltage").text = "DC_BUS"

    def reference(self):
        """A turning center with a bar feeder, loader and inspection station."""
        self.state(
            self.device,
            "FUNCTIONAL_MODE",
            "PRODUCTION SETUP MAINTENANCE TEARDOWN PROCESS_DEVELOPMENT",
        )
        self.item(self.device, "CONDITION", "SYSTEM", NORMAL)
        self.event(self.device, "SERIAL_NUMBER", "481020")
        uptime = self.sample(self.device, "ACCUMULATED_TIME", "SECOND", 1280)
        ET.SubElement(uptime, "ResetTrigger").text = "POWER_ON"
        for mode, period in [
            ("DELAY", "MANUAL"),
            ("LOADED", "DAY"),
            ("OPERATING", "WEEK"),
            ("POWERED", "ANNUAL"),
            ("WORKING", "MONTH"),
        ]:
            timer = self.sample(self.device, "EQUIPMENT_TIMER", "SECOND", 100, mode)
            ET.SubElement(timer, "ResetTrigger").text = period
            self.state(self.device, "EQUIPMENT_MODE", "ON OFF", mode)

        self.controller()
        self.motion()
        self.utilities()
        self.handling()
        self.interfaces()

    def controller(self):
        c, p = self.control, self.path
        c.set("sampleInterval", "100")
        c.set("uuid", "mtc-reference-control")
        stop = self.state(c, "EMERGENCY_STOP", "ARMED TRIGGERED", name="Estop")
        ET.SubElement(stop, "Source").text = "Panel interlock"
        choices = ET.SubElement(stop, "Constraints")
        for state in ("ARMED", "TRIGGERED"):
            ET.SubElement(choices, "Value").text = state
        self.state(
            c,
            "CONTROLLER_MODE",
            "AUTOMATIC EDIT MANUAL MANUAL_DATA_INPUT SEMI_AUTOMATIC",
        )
        for mode in (
            "DRY_RUN",
            "MACHINE_AXIS_LOCK",
            "OPTIONAL_STOP",
            "SINGLE_BLOCK",
            "TOOL_CHANGE_STOP",
        ):
            self.state(c, "CONTROLLER_MODE_OVERRIDE", "OFF ON", mode)
        self.state(c, "PROGRAM_EDIT", "READY ACTIVE NOT_READY")
        self.event(c, "PROGRAM_EDIT_NAME", "next.nc")
        for kind in ("LOGIC_PROGRAM", "COMMUNICATIONS"):
            self.item(c, "CONDITION", kind, NORMAL)

        self.state(
            p,
            "EXECUTION",
            "ACTIVE FEED_HOLD INTERRUPTED OPTIONAL_STOP READY PROGRAM_COMPLETED PROGRAM_STOPPED STOPPED",
        )
        self.state(p, "PATH_MODE", "INDEPENDENT MASTER MIRROR SYNCHRONOUS")
        self.item(p, "CONDITION", "MOTION_PROGRAM", NORMAL)
        self.sample(
            p,
            "PATH_POSITION",
            "MILLIMETER_3D",
            "1.5 0 -2.75",
            "PROBE",
            coordinateSystem="WORK",
        )
        self.sample(p, "PATH_FEEDRATE", "MILLIMETER/SECOND", 25, "PROGRAMMED")
        cycle = self.sample(p, "PROCESS_TIMER", "SECOND", 37.5, "PROCESS")
        ET.SubElement(cycle, "ResetTrigger").text = "ACTION_COMPLETE"
        self.event(p, "PATH_FEEDRATE_OVERRIDE", 25, "JOG", units="PERCENT")
        self.event(p, "PATH_FEEDRATE_OVERRIDE", 95, "RAPID", units="PERCENT")
        self.event(p, "LINE_NUMBER", 22, "ABSOLUTE")
        self.event(p, "LINE_NUMBER", 2, "INCREMENTAL")
        for kind, text in [
            ("PROGRAM", "turn.nc"),
            ("PROGRAM_HEADER", "O2001"),
            ("PROGRAM_COMMENT", "Finish OD"),
            ("LINE_LABEL", "N200"),
            ("TOOL_ASSET_ID", "EM-12"),
            ("TOOL_NUMBER", "12"),
            ("WORKHOLDING_ID", "COLLET-3"),
            ("WORK_OFFSET", "G54"),
            ("PALLET_ID", "A"),
            ("PART_ID", "PIN-001"),
            ("PART_NUMBER", "10021"),
        ]:
            self.event(p, kind, text)
        # LINE and OPERATOR_ID remain addressable as legacy vocabulary in 1.4.
        for subtype, limit in [("MINIMUM", 1), ("MAXIMUM", 250)]:
            self.event(p, "LINE", limit, subtype)
        for subtype, offset in [("RADIAL", "D12"), ("LENGTH", "H12")]:
            self.event(p, "TOOL_OFFSET", offset, subtype)
        for subtype, count in [
            ("ALL", 10),
            ("GOOD", 9),
            ("BAD", 1),
            ("TARGET", 20),
            ("REMAINING", 10),
        ]:
            self.event(p, "PART_COUNT", count, subtype, units="COUNT")

    def motion(self):
        axes = component(self.device, "Axes", "axes")
        x, z = (component(axes, "Linear", name.lower(), name) for name in ("X", "Z"))
        for axis, pos, key in [(x, 17.25, "xpos"), (z, -30, "zpos")]:
            self.sample(
                axis,
                "POSITION",
                "MILLIMETER",
                pos,
                "ACTUAL",
                key=key,
                coordinateSystem="MACHINE",
            )
        self.sample(x, "POSITION", "MILLIMETER", 20, "COMMANDED")
        self.sample(x, "ACCELERATION", "MILLIMETER/SECOND^2", -50, statistic="MINIMUM")
        self.sample(
            x,
            "VELOCITY",
            "MILLIMETER/SECOND",
            -2,
            name="VelocityX",
            representation="VALUE",
        )
        self.sample(
            x, "DISPLACEMENT", "MILLIMETER", 0.15, statistic="STANDARD_DEVIATION"
        )
        self.sample(x, "LINEAR_FORCE", "NEWTON", 14, statistic="MAXIMUM")
        self.sample(x, "AXIS_FEEDRATE", "MILLIMETER/SECOND", 2, "ACTUAL")
        self.sample(x, "AXIS_FEEDRATE", "PERCENT", 90, "OVERRIDE")
        self.event(x, "AXIS_FEEDRATE_OVERRIDE", 90, "PROGRAMMED", units="PERCENT")
        self.event(x, "COUPLED_AXES", "Z")
        self.state(x, "AXIS_COUPLING", "MASTER SLAVE SYNCHRONOUS TANDEM")
        self.state(x, "AXIS_STATE", "HOME PARKED STOPPED TRAVEL")
        self.state(x, "AXIS_INTERLOCK", "INACTIVE ACTIVE")
        self.state(x, "DIRECTION", "NEGATIVE POSITIVE", "LINEAR")
        composition(x, "BALLSCREW", "xscrew")
        motor = composition(x, "MOTOR", "xmotor")
        motor.set("name", "ServoX")
        motor.set("uuid", "mtc-xmotor")
        composition(x, "POSITION_FEEDBACK", "xencoder")
        temp = self.sample(
            x,
            "TEMPERATURE",
            "CELSIUS",
            95,
            compositionId="xmotor",
            statistic="AVERAGE",
            significantDigits="4",
            nativeUnits="FAHRENHEIT",
        )
        ET.SubElement(temp, "Source", compositionId="xmotor").text = "MOTOR_RTD"
        ET.SubElement(
            ET.SubElement(temp, "Filters"), "Filter", type="MINIMUM_DELTA"
        ).text = "0.1"
        links = ET.SubElement(axes, "References")
        ET.SubElement(
            links, "DataItemRef", idRef="temperature", name="MotorTemperature"
        )
        ET.SubElement(links, "ComponentRef", idRef="x", name="CrossSlide")

        spindle = component(axes, "Rotary", "spindle", "C")
        self.sample(spindle, "ANGULAR_ACCELERATION", "DEGREE/SECOND^2", 100)
        self.sample(spindle, "ANGULAR_VELOCITY", "DEGREE/SECOND", 180)
        self.sample(spindle, "ANGLE", "DEGREE", 90, "ACTUAL")
        self.sample(spindle, "ROTARY_VELOCITY", "REVOLUTION/MINUTE", 30, "ACTUAL")
        self.sample(spindle, "TORQUE", "NEWTON_METER", 12.5)
        self.sample(spindle, "LOAD", "PERCENT", 25, statistic="MODE")
        self.event(spindle, "ROTARY_VELOCITY_OVERRIDE", 100, units="PERCENT")
        self.state(spindle, "ROTARY_MODE", "SPINDLE CONTOUR INDEX")
        self.state(spindle, "SPINDLE_INTERLOCK", "INACTIVE ACTIVE")
        self.state(spindle, "DIRECTION", "CLOCKWISE COUNTER_CLOCKWISE", "ROTARY")
        composition(spindle, "CHUCK", "jaws")
        self.state(
            spindle, "CHUCK_STATE", "CLOSED OPEN UNLATCHED", compositionId="jaws"
        )

    def utilities(self):
        electric = self.electric
        self.sample(
            electric,
            "VOLTAGE",
            "VOLT",
            220,
            "ALTERNATING",
            statistic="ROOT_MEAN_SQUARE",
        )
        self.sample(electric, "VOLTAGE", "VOLT", 24, "TARGET")
        self.sample(electric, "FREQUENCY", "HERTZ", 60)
        energy = self.sample(electric, "ELECTRICAL_ENERGY", "WATT_SECOND", 75000)
        ET.SubElement(energy, "ResetTrigger").text = "MAINTENANCE"
        self.sample(electric, "WATTAGE", "WATT", 2200)
        self.sample(electric, "POWER_FACTOR", "PERCENT", 80)
        self.sample(electric, "RESISTANCE", "OHM", 15.5)
        self.sample(electric, "VOLT_AMPERE", "VOLT_AMPERE", 2750)
        self.sample(electric, "VOLT_AMPERE_REACTIVE", "VOLT_AMPERE_REACTIVE", 1650)
        for subtype in ("LINE", "CONTROL"):
            self.state(electric, "POWER_STATE", "ON OFF", subtype)
        for kind in (
            "TRANSFORMER",
            "CIRCUIT_BREAKER",
            "BATTERY",
            "POWER_SUPPLY",
            "AMPLIFIER",
        ):
            composition(electric, kind, f"bus_{kind.lower()}")

        coolant = component(self.systems, "Coolant", "coolant")
        self.sample(coolant, "CONCENTRATION", "PERCENT", 6)
        self.sample(coolant, "CONDUCTIVITY", "SIEMENS/METER", 0.13)
        flow = self.sample(coolant, "FLOW", "LITER/SECOND", 1.25)
        ET.SubElement(flow, "Source", componentId="gauge").text = "Flow channel"
        ET.SubElement(
            ET.SubElement(flow, "Filters"), "Filter", type="PERIOD"
        ).text = "0.25"
        self.sample(coolant, "PH", "PH", 8)
        for kind in ("PUMP", "TANK", "FILTER"):
            composition(coolant, kind, kind.lower())
        self.sample(coolant, "FILL_LEVEL", "PERCENT", 72, compositionId="tank")
        self.state(
            coolant,
            "COMPOSITION_STATE",
            "ACTIVE INACTIVE",
            "ACTION",
            compositionId="pump",
        )
        air = component(self.systems, "Pneumatic", "air")
        self.sample(air, "PRESSURE", "PASCAL", 1500, statistic="RANGE")
        oil = component(self.systems, "Hydraulic", "oil")
        composition(oil, "VALVE", "valve")
        self.state(
            oil,
            "COMPOSITION_STATE",
            "OPEN CLOSED UNLATCHED TRANSITIONING",
            "MOTION",
            compositionId="valve",
        )
        lubrication = component(self.systems, "Lubrication", "lubrication")
        self.sample(lubrication, "VISCOSITY", "PASCAL_SECOND", 0.29)

    def handling(self):
        aux = component(self.device, "Auxiliaries", "aux")
        bar = component(aux, "BarFeeder", "feed")
        for subtype in ("PRIMARY", "AUXILIARY"):
            self.state(bar, "END_OF_BAR", "NO YES", subtype)
        self.sample(bar, "LENGTH", "MILLIMETER", 460, "REMAINING")
        loader = component(aux, "Loader", "loader")
        actuator = component(loader, "Actuator", "lift")
        self.item(
            actuator,
            "CONDITION",
            "ACTUATOR",
            NORMAL,
            key="lift_condition",
            name="LiftStatus",
        )
        self.state(actuator, "ACTUATOR_STATE", "ACTIVE INACTIVE")
        composition(actuator, "GRIPPER", "gripper")
        self.state(
            actuator,
            "COMPOSITION_STATE",
            "UP DOWN TRANSITIONING",
            "VERTICAL",
            compositionId="gripper",
        )
        delivery = component(aux, "ToolingDelivery", "delivery")
        composition(delivery, "CHAIN", "chain")
        self.state(
            delivery,
            "COMPOSITION_STATE",
            "LEFT RIGHT TRANSITIONING",
            "LATERAL",
            compositionId="chain",
        )
        chips = component(aux, "WasteDisposal", "conveyor")
        for kind in ("BELT", "CHUTE", "HOPPER"):
            composition(chips, kind, kind.lower())

        guard = component(self.device, "Door", "guard")
        self.state(guard, "DOOR_STATE", "CLOSED OPEN UNLATCHED")
        composition(guard, "SWITCH", "door_switch")
        self.state(
            guard,
            "COMPOSITION_STATE",
            "ON OFF",
            "SWITCHED",
            compositionId="door_switch",
        )

        resources = component(self.device, "Resources", "resources")
        people = component(resources, "Personnel", "operators")
        self.event(people, "OPERATOR_ID", "OP-1")
        for subtype in ("OPERATOR", "MAINTENANCE", "SET_UP"):
            self.event(people, "USER", f"TEAM-{subtype}", subtype)
        material = component(resources, "Materials", "materials")
        stock = component(material, "Stock", "stock")
        self.event(stock, "MATERIAL", "316L")
        self.event(stock, "WIRE", "W-25")
        self.sample(stock, "TENSION", "NEWTON", 12)
        self.sample(stock, "MASS", "KILOGRAM", 8)
        self.sample(stock, "STRAIN", "PERCENT", 0.01)
        gauge = component(aux, "Sensor", "gauge", "Inspection")
        config = ET.SubElement(
            ET.SubElement(gauge, "Configuration"), "SensorConfiguration"
        )
        for key, value in [
            ("FirmwareVersion", "1.2.3"),
            ("CalibrationDate", "2026-01-01"),
            ("NextCalibrationDate", "2027-01-01"),
            ("CalibrationInitials", "MT"),
        ]:
            ET.SubElement(config, key).text = value
        channel = ET.SubElement(
            ET.SubElement(config, "Channels"), "Channel", number="1", name="Tilt"
        )
        ET.SubElement(channel, "Description").text = "Inspection table level"
        ET.SubElement(channel, "CalibrationDate").text = "2026-01-02"
        ET.SubElement(channel, "NextCalibrationDate").text = "2027-01-02"
        ET.SubElement(channel, "CalibrationInitials").text = "JL"
        self.sample(gauge, "TILT", "MICRO_RADIAN", -0.5)
        for method, value in [
            ("BRINELL", 120),
            ("LEEB", 412),
            ("MOHS", 4),
            ("ROCKWELL", 68),
            ("SHORE", 22),
            ("VICKERS", 128),
        ]:
            self.event(gauge, "HARDNESS", value, method)

    def interfaces(self):
        interfaces = component(self.device, "Interfaces", "interfaces")
        for kind, events in [
            (
                "BarFeederInterface",
                ["MATERIAL_FEED", "MATERIAL_RETRACT", "MATERIAL_CHANGE"],
            ),
            (
                "MaterialHandlerInterface",
                ["MATERIAL_LOAD", "MATERIAL_UNLOAD", "PART_CHANGE"],
            ),
            ("DoorInterface", ["OPEN_DOOR", "CLOSE_DOOR"]),
            ("ChuckInterface", ["OPEN_CHUCK", "CLOSE_CHUCK"]),
        ]:
            endpoint = component(interfaces, kind, kind.lower())
            self.state(
                endpoint,
                "INTERFACE_STATE",
                "ENABLED DISABLED",
                key=f"{kind.lower()}_state",
            )
            for event in events:
                for subtype in ("REQUEST", "RESPONSE"):
                    self.state(
                        endpoint, event, "READY ACTIVE COMPLETE FAIL NOT_READY", subtype
                    )

    def modern(self):
        """A wire EDM with independent power, enclosure and fluid controls."""
        self.event(
            self.control,
            "VARIABLE",
            "speed=75 station='A' feed=2.5",
            key="vars",
            representation="DATA_SET",
        )
        self.event(
            self.path,
            "WORK_OFFSET",
            "G54={X=1 Y=2} G55={X=4 Y=6}",
            key="offsets",
            representation="TABLE",
        )
        self.event(self.control, "CLOCK_TIME", EPOCH)
        self.event(self.control, "op:EXECUTION", "REFRACTIVE_SCAN", key="vendor_event")
        self.sample(self.path, "PATH_POSITION", "MILLIMETER_3D", "1 2 3", "ACTUAL")
        chuck = component(self.device, "Chuck", "clamp")
        composition(chuck, "CLAMP", "collet")
        self.state(chuck, "CHUCK_INTERLOCK", "ACTIVE INACTIVE", "MANUAL_UNCLAMP")
        self.item(chuck, "CONDITION", "DATA_RANGE", NORMAL)

        protection = component(self.systems, "Protective", "protection")
        enclosure = component(self.systems, "Enclosure", "enclosure")
        composition(enclosure, "FAN", "fan")
        self.state(protection, "EMERGENCY_STOP", "ARMED TRIGGERED")
        power = component(self.systems, "ProcessPower", "generator")
        self.sample(power, "VOLTAGE", "VOLT", 110, "ACTUAL")
        fluid = component(self.systems, "Dielectric", "dielectric")
        self.sample(fluid, "CONDUCTIVITY", "SIEMENS/METER", 0.0002)
        feeder = component(self.systems, "Feeder", "wire")
        for subtype, length in [("STANDARD", 30000), ("USEABLE", 28000)]:
            self.sample(feeder, "LENGTH", "MILLIMETER", length, subtype)
        aux = component(self.device, "Auxiliaries", "aux")
        room = component(aux, "Environmental", "room")
        for scale in ("NO_SCALE", "A_SCALE", "B_SCALE", "C_SCALE", "D_SCALE"):
            self.sample(room, "SOUND_LEVEL", "DECIBEL", 51, scale)
        # Equipment-specific measurements. The manufacturer supplies the semantics.
        self.sample(fluid, "cl:RESERVOIR_VOLUME", "LITER", 300, key="volume")
        self.sample(power, "op:PULSE_ENERGY", "JOULE", 0.005, key="pulse")
        for prefix, value in [("op", 30), ("cl", 22)]:
            self.sample(
                room,
                f"{prefix}:TEMPERATURE",
                "CELSIUS",
                value,
                key=f"{prefix}_temperature",
            )
        self.sample(
            room, "TEMPERATURE", "CELSIUS", 21.5, key="ambient", statistic="MEDIAN"
        )
        self.sample(
            room,
            "TEMPERATURE",
            "CELSIUS",
            "3|20|20.1 20.2 20.3",
            key="ambient_series",
            representation="TIME_SERIES",
        )
        links = ET.SubElement(self.control, "References")
        ET.SubElement(links, "ComponentRef", idRef="generator", name="Pulse supply")
        ET.SubElement(links, "DataItemRef", idRef="pulse", name="Pulse energy")

    def behavior(self, replacement):
        self.state(self.control, "EXECUTION", "ACTIVE READY STOPPED")
        if replacement:
            inspect = component(self.device, "Sensor", "inspection")
            self.sample(inspect, "LENGTH", "MILLIMETER", 10, key="gauged")
        else:
            axis = component(
                component(self.device, "Axes", "axes"), "Rotary", "spindle", "S"
            )
            self.sample(
                axis, "ROTARY_VELOCITY", "REVOLUTION/MINUTE", 1500, "ACTUAL", key="rpm"
            )
