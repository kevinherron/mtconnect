"""The historical agent audit must distinguish a removed entry from an empty one."""

import sys
import unittest
from pathlib import Path
from xml.etree import ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from audit_mapping import entries


class CompatibilityTest(unittest.TestCase):
    def test_current_asset_counts(self):
        counts = ET.fromstring("""<AssetCountDataSet>
          <Entry key="CuttingTool" removed="true"/>
          <Entry key="File" removed="1"/>
          <Entry key="Pallet" removed="false"/>
          <Entry key="RawMaterial">2</Entry>
        </AssetCountDataSet>""")
        self.assertEqual(entries(counts), [("Pallet", ""), ("RawMaterial", "2")])
