import importlib.util
import pathlib
import unittest
from unittest.mock import Mock, patch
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

    def test_missing_root_retries_fresh_capture(self):
        missing = b'pkg\nRoot\n<hierarchy><node package="other" class="Root" text="decoy"/></hierarchy>'
        ready = b'pkg\nRoot\n<hierarchy><node package="pkg" class="Root" text="fresh"/></hierarchy>'
        fetch = Mock(side_effect=[missing, ready])
        with patch.object(client.time, "sleep"):
            root = ET.fromstring(client.fresh_hierarchy(fetch))
        self.assertEqual(fetch.call_count, 2)
        self.assertEqual(root[0].get("text"), "fresh")
        self.assertEqual(len(root), 1)

    def test_server_null_root_recovers_on_fresh_request(self):
        ready = b'pkg\nRoot\n<hierarchy><node package="pkg" class="Root" text="fresh"/></hierarchy>'
        fetch = Mock(side_effect=[b"NO_ACTIVE_ROOT", ready])
        with patch.object(client.time, "sleep"):
            root = ET.fromstring(client.fresh_hierarchy(fetch))
        self.assertEqual(fetch.call_count, 2)
        self.assertEqual(root[0].get("text"), "fresh")

    def test_server_null_root_exhaustion_fails(self):
        fetch = Mock(return_value=b"NO_ACTIVE_ROOT")
        with patch.object(client.time, "sleep"), self.assertRaises(client.MissingActiveRoot):
            client.fresh_hierarchy(fetch)
        self.assertEqual(fetch.call_count, client.MAX_ROOT_ATTEMPTS)

    def test_invalid_status_is_not_retried(self):
        fetch = Mock(return_value=b"NO_ACTIVE_ROOT_CORRUPT")
        with patch.object(client.time, "sleep") as sleep, self.assertRaises(ValueError):
            client.fresh_hierarchy(fetch)
        self.assertEqual(fetch.call_count, 1)
        sleep.assert_not_called()

    def test_persistent_missing_root_fails_at_bound(self):
        missing = b'pkg\nRoot\n<hierarchy><node package="other" class="Root"/></hierarchy>'
        fetch = Mock(return_value=missing)
        with patch.object(client.time, "sleep"), self.assertRaises(client.MissingActiveRoot):
            client.fresh_hierarchy(fetch)
        self.assertEqual(fetch.call_count, client.MAX_ROOT_ATTEMPTS)

    def test_ambiguous_malformed_and_transport_errors_never_retry(self):
        cases = (
            (Mock(return_value=b'pkg\nRoot\n<hierarchy><node package="pkg" class="Root"/><node package="pkg" class="Root"/></hierarchy>'), RuntimeError),
            (Mock(return_value=b'pkg\nRoot\n<hierarchy>'), ET.ParseError),
            (Mock(side_effect=RuntimeError("transport failed")), RuntimeError),
        )
        for fetch, error in cases:
            with self.subTest(error=error), patch.object(client.time, "sleep") as sleep, self.assertRaises(error):
                client.fresh_hierarchy(fetch)
            self.assertEqual(fetch.call_count, 1)
            sleep.assert_not_called()

    def test_truncated_xml_fails(self):
        with self.assertRaises(ET.ParseError):
            client.active_hierarchy(b'pkg\nRoot\n<hierarchy><node package="pkg"')


if __name__ == "__main__":
    unittest.main()
