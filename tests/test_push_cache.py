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
