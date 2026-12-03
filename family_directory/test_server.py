import io
import re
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

            for number, team in [("101", "Nhà"), ("102", "Nhà"), ("103", "Khác"), ("104", "Nhà")]:
                image = io.BytesIO()
                Image.new("RGB", (160, 80), (int(number), 20, 40)).save(image, "PNG")
                image.seek(0)
                self.assertEqual(write(action="save", number=number, team=team, name="Máy " + number,
                                       avatar=(image, "photo.png")).status_code, 303)
            self.assertEqual(admin.get("/").status_code, 200)

            def headers(number):
                page = admin.get("/").get_data(as_text=True)
                token = re.search(r'Mã của máy ' + number + r' <input type="password" value="([^"]+)"', page)[1]
                return {"Authorization": "Bearer " + token, "X-Family-Extension": number}

            account = headers("101")
            self.assertEqual(api.get("/v1/directory").status_code, 401)
            self.assertEqual(api.get("/v1/directory", headers=dict(account, **{"X-Family-Extension": "102"})).status_code, 403)
            self.assertEqual(api.get("/v1/directory", headers=account).json["contacts"], [])
            self.assertEqual(write(action="permissions", number="101", restricted="yes", visible=["103"]).status_code, 400)
            self.assertEqual(write(action="permissions", number="101", restricted="yes", visible=["102"]).status_code, 303)
            response = api.get("/v1/directory", headers=account)
            entry, = response.json["contacts"]
            self.assertEqual(entry["number"], "102")
            self.assertEqual(api.get("/v1/directory", headers=dict(account, **{"If-None-Match": response.headers["ETag"]})).status_code, 304)
            avatar = "/v1/avatar/" + entry["avatar"]
            photo = api.get(avatar, headers=account)
            self.assertEqual(Image.open(io.BytesIO(photo.data)).size, (512, 512))
            self.assertEqual(api.get(avatar, headers=headers("103")).status_code, 404)
            self.assertEqual(api.get(avatar, headers=account).headers["Cache-Control"], "private, no-store")
            self.assertEqual(api.get("/", headers=account).status_code, 404)
            self.assertEqual(write(action="permissions", number="101").status_code, 303)
            self.assertEqual([row["number"] for row in api.get("/v1/directory", headers=account).json["contacts"]], ["102", "104"])
            self.assertEqual(write(action="save", number="102", name="Máy 102", team="Khác").status_code, 303)
            self.assertEqual(api.get(avatar, headers=account).status_code, 404)
            self.assertEqual(write(action="rotate", number="101").status_code, 303)
            self.assertEqual(api.get("/v1/directory", headers=account).status_code, 401)


if __name__ == "__main__":
    unittest.main()
