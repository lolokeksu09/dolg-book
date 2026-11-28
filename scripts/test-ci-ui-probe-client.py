import importlib.util
import pathlib
import unittest
import xml.etree.ElementTree as ET

spec = importlib.util.spec_from_file_location("probe_client", pathlib.Path(__file__).with_name("ci-ui-probe-client.py"))
client = importlib.util.module_from_spec(spec)
spec.loader.exec_module(client)


class ActiveHierarchyTest(unittest.TestCase):
    def test_selects_only_active_window_and_preserves_attributes(self):
        payload = b'pkg\nRoot\n<hierarchy rotation="0"><node package="other" class="Root" text="decoy"/><node package="pkg" class="Root"><node text="800,00" content-desc="Balance" selected="true" bounds="[1,2][3,4]"/></node></hierarchy>'
        root = ET.fromstring(client.active_hierarchy(payload))
        self.assertEqual(len(root), 1)
        self.assertEqual(root[0][0].attrib, {"text": "800,00", "content-desc": "Balance", "selected": "true", "bounds": "[1,2][3,4]"})

    def test_missing_and_ambiguous_active_root_fail(self):
        for xml in (
            b'<hierarchy><node package="other" class="Root"/></hierarchy>',
            b'<hierarchy><node package="pkg" class="Root"/><node package="pkg" class="Root"/></hierarchy>',
        ):
            with self.assertRaises(RuntimeError):
                client.active_hierarchy(b"pkg\nRoot\n" + xml)

    def test_truncated_xml_fails(self):
        with self.assertRaises(ET.ParseError):
            client.active_hierarchy(b'pkg\nRoot\n<hierarchy><node package="pkg"')


if __name__ == "__main__":
    unittest.main()
