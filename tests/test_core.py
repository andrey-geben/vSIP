"""Базовые тесты конфигурации, кэша железа и утилит (без GUI/PJSIP)."""

import base64
import json
import os
import sys
import tempfile
import unittest


ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

import config
import hw_detect
import utils


class ConfigTests(unittest.TestCase):
    def setUp(self):
        self._old_dir = config.CONFIG_DIR
        self._old_file = config.CONFIG_FILE
        self._tmp = tempfile.TemporaryDirectory()
        config.CONFIG_DIR = self._tmp.name
        config.CONFIG_FILE = os.path.join(self._tmp.name, 'config.json')

    def tearDown(self):
        config.CONFIG_DIR = self._old_dir
        config.CONFIG_FILE = self._old_file
        self._tmp.cleanup()

    def test_secret_roundtrip(self):
        try:
            import win32crypt  # noqa: F401
        except ImportError:
            self.skipTest('Windows DPAPI недоступен')
        encoded = config._encode_secret('p@ssw0rd-test')
        self.assertTrue(encoded.startswith('dpapi:'))
        self.assertNotIn('p@ssw0rd-test', encoded)
        self.assertEqual(config._decode_secret(encoded), 'p@ssw0rd-test')

    def test_legacy_base64(self):
        legacy = base64.b64encode(b'old-secret').decode('ascii')
        self.assertEqual(config._decode_secret(legacy), 'old-secret')

    def test_save_load_does_not_store_plaintext(self):
        c = config.SipConfig()
        c.server = 'sip.example.org'
        c.port = '5070'
        c.local_port = '5061'
        c.user = '1001'
        c.password = 'very-secret'
        c.volume = 0.7
        c.mic_gain = 0.4
        c.stun_server = 'stun.example.org'
        c.enable_ice = True
        c.save()
        with open(config.CONFIG_FILE, encoding='utf-8') as f:
            raw = f.read()
        self.assertNotIn('very-secret', raw)
        loaded = config.SipConfig()
        self.assertEqual(loaded.password, 'very-secret')
        self.assertEqual(loaded.port, '5070')
        self.assertEqual(loaded.local_port, '5061')
        self.assertAlmostEqual(loaded.volume, 0.7)
        self.assertAlmostEqual(loaded.mic_gain, 0.4)
        self.assertEqual(loaded.stun_server, 'stun.example.org')
        self.assertTrue(loaded.enable_ice)

    def test_legacy_config_file(self):
        with open(config.CONFIG_FILE, 'w', encoding='utf-8') as f:
            json.dump({
                'server': 'sip.example.org',
                'port': '5060',
                'user': '1001',
                'password': base64.b64encode(b'legacy').decode(),
            }, f)
        c = config.SipConfig()
        self.assertEqual(c.password, 'legacy')
        self.assertEqual(c.local_port, '5060')

    def test_config_with_utf8_bom(self):
        with open(config.CONFIG_FILE, 'w', encoding='utf-8-sig') as f:
            json.dump({'server': 'sip.example.org', 'user': '1001'}, f)
        c = config.SipConfig()
        self.assertEqual(c.server, 'sip.example.org')
        self.assertEqual(c.user, '1001')


class HwProfileTests(unittest.TestCase):
    def test_roundtrip(self):
        p = hw_detect.HardwareProfile()
        p.fingerprint = 'fp'
        p.audio_devices = [
            hw_detect.AudioDevice(1, 'mic', 'WMME', 2, 0)]
        p.cameras = [
            hw_detect.CameraInfo(index=0, max_width=640, max_height=480)]
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, 'hw.json')
            hw_detect.save_profile(p, path)
            loaded = hw_detect.load_profile(path)
        self.assertIsNotNone(loaded)
        self.assertEqual(loaded.fingerprint, 'fp')
        self.assertEqual(loaded.audio_devices[0].name, 'mic')
        self.assertEqual(loaded.cameras[0].max_width, 640)


class UtilsTests(unittest.TestCase):
    def test_number_to_speech(self):
        self.assertEqual(utils.number_to_speech('12*#'),
                         'один два звёздочка решётка')

    def test_gradient_color_out_of_range(self):
        self.assertEqual(utils.gradient_color(-1), (28, 30, 34))
        self.assertEqual(utils.gradient_color(2), (28, 30, 34))


if __name__ == '__main__':
    unittest.main()
