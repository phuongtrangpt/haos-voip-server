import hashlib
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "voip_server"))
from push import firebase_access


class FirebaseCacheTest(unittest.TestCase):
    def test_valid_cache_does_not_import_google_auth(self):
        with TemporaryDirectory() as temporary:
            key = Path(temporary) / "key.json"
            key.write_text("{}")
            cache = Path(temporary) / "token.json"
            cache.write_text(json.dumps({
                "key": hashlib.sha256(key.read_bytes()).hexdigest(),
                "expires": time.time() + 600,
                "project": "test-project",
                "token": "test-token",
            }))
            timings = {}
            with patch.dict(sys.modules, {"google": None}):
                self.assertEqual(firebase_access(key, cache, timings),
                                 ("test-project", "test-token"))
            self.assertEqual(timings["cache"], "hit")
            self.assertNotIn("auth_import_ms", timings)

    def test_warm_margin_refreshes_token_close_to_expiry(self):
        with TemporaryDirectory() as temporary:
            key = Path(temporary) / "key.json"
            key.write_text("{}")
            cache = Path(temporary) / "token.json"
            cache.write_text(json.dumps({
                "key": hashlib.sha256(key.read_bytes()).hexdigest(),
                "expires": time.time() + 600,
                "project": "test-project",
                "token": "test-token",
            }))
            # Cuộc gọi vẫn dùng cache, còn tiến trình làm nóng (margin 900) phải đi làm mới.
            with patch.dict(sys.modules, {"google": None, "google.auth.transport.requests": None}):
                self.assertEqual(firebase_access(key, cache)[1], "test-token")
                with self.assertRaises(ImportError):
                    firebase_access(key, cache, margin=900)
