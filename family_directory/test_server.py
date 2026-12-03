import io
import re
import sqlite3
import tempfile
import unittest
from pathlib import Path

from PIL import Image
from server import create_apps


class DirectoryTest(unittest.TestCase):
    def test_group_permissions_and_avatar_access(self):
        with tempfile.TemporaryDirectory() as folder:
            admin_app, api_app = create_apps(Path(folder), ingress_ip="127.0.0.1")
            admin, api = admin_app.test_client(), api_app.test_client()
            self.assertEqual(admin.get("/", environ_overrides={"REMOTE_ADDR": "192.168.0.4"}).status_code, 403)
            self.assertEqual(admin.post("/", data={"action": "save"}).status_code, 403)
            csrf = re.search(r'name="csrf" value="([^"]+)"', admin.get("/").get_data(as_text=True))[1]

            def write(**fields):
                return admin.post("/", data=dict(csrf=csrf, **fields))

            self.assertEqual(write(action="group_add", group_name="Nhà ngoại").status_code, 303)
            self.assertEqual(write(action="group_add", group_name="Nhà nội").status_code, 303)
            self.assertEqual(write(action="group_add", group_name="admin").status_code, 409)
            for number, groups in [("101", ["1", "2"]), ("102", ["2"]),
                                   ("103", ["3"]), ("104", ["2", "3"])]:
                image = io.BytesIO()
                Image.new("RGB", (160, 80), (int(number), 20, 40)).save(image, "PNG")
                image.seek(0)
                self.assertEqual(write(action="save", number=number, groups=groups, name="Máy " + number,
                                       avatar=(image, "photo.png")).status_code, 303)
            self.assertEqual(admin.get("/").status_code, 200)

            def headers(number):
                page = admin.get("/").get_data(as_text=True)
                token = re.search(r'Mã của máy ' + number + r' <input type="password" value="([^"]+)"', page)[1]
                return {"Authorization": "Bearer " + token, "X-Family-Extension": number}

            account = headers("101")
            self.assertEqual(api.get("/v1/directory").status_code, 401)
            self.assertEqual(api.get("/v1/directory", headers=dict(account, **{"X-Family-Extension": "102"})).status_code, 403)

            def entries(number):
                return api.get("/v1/directory", headers=headers(number)).json["contacts"]

            self.assertEqual([row["number"] for row in entries("101")], ["102", "103", "104"])
            self.assertEqual([row["number"] for row in entries("102")], ["101", "104"])
            self.assertEqual([row["number"] for row in entries("103")], ["104"])
            self.assertEqual([row["number"] for row in entries("104")], ["101", "102", "103"])

            response = api.get("/v1/directory", headers=account)
            digest = response.json["contacts"][0]["avatar"]
            self.assertEqual(api.get("/v1/directory", headers=dict(account, **{"If-None-Match": response.headers["ETag"]})).status_code, 304)
            avatar = "/v1/avatar/" + digest
            photo = api.get(avatar, headers=account)
            self.assertEqual(Image.open(io.BytesIO(photo.data)).size, (512, 512))
            self.assertEqual(api.get(avatar, headers=headers("103")).status_code, 404)
            self.assertEqual(api.get(avatar, headers=account).headers["Cache-Control"], "private, no-store")
            self.assertEqual(api.get("/", headers=account).status_code, 404)

            self.assertEqual(write(action="save", number="101", name="Máy 101", groups=["1", "2", "3"]).status_code, 303)
            self.assertEqual(headers("101"), account)
            self.assertEqual([row["number"] for row in entries("103")], ["101", "104"])
            self.assertEqual([row["number"] for row in entries("104")], ["101", "102", "103"])
            self.assertEqual(write(action="rotate", number="101").status_code, 303)
            self.assertEqual(api.get("/v1/directory", headers=account).status_code, 401)

    def test_upgrade_retains_codes_and_membership_without_promoting_legacy_admin(self):
        with tempfile.TemporaryDirectory() as folder:
            db = sqlite3.connect(Path(folder) / "directory.db")
            with db:
                db.execute("""CREATE TABLE contacts (number TEXT PRIMARY KEY, name TEXT NOT NULL,
                    digest TEXT NOT NULL, avatar BLOB, team TEXT NOT NULL, token TEXT NOT NULL UNIQUE,
                    restricted INTEGER NOT NULL DEFAULT 0)""")
                for number, group, char in [("101", "Nhà nội", "a"), ("102", "Nhà nội", "b"), ("103", "admin", "c")]:
                    db.execute("INSERT INTO contacts VALUES (?,?, '', NULL, ?, ?, 1)",
                               (number, number, group, char * 43))
            db.close()
            for _ in range(2):
                admin, api = create_apps(Path(folder), ingress_ip="127.0.0.1")
                self.assertIn("Admin (cũ)", admin.test_client().get("/").get_data(as_text=True))
                for number, char, expected in [("101", "a", ["102"]), ("103", "c", [])]:
                    response = api.test_client().get("/v1/directory", headers={
                        "Authorization": "Bearer " + char * 43, "X-Family-Extension": number,
                    })
                    self.assertEqual([row["number"] for row in response.json["contacts"]], expected)


if __name__ == "__main__":
    unittest.main()
