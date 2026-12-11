"""Check transport-specific eligibility using only synthetic paths."""
from pathlib import Path, PurePosixPath
import unittest
from xml.etree import ElementTree


MAIN = Path(__file__).resolve().parents[1] / "app/src/main"
RES = MAIN / "res/xml"
ANDROID = "{http://schemas.android.com/apk/res/android}"


def eligible(rules, domain, path):
    def matches(rule):
        base = PurePosixPath(rule.attrib["path"])
        return rule.attrib["domain"] == domain and PurePosixPath(path).is_relative_to(base)

    includes = rules.findall("include")
    return (not includes or any(map(matches, includes))) and not any(map(matches, rules.findall("exclude")))


class BackupRules(unittest.TestCase):
    def setUp(self):
        app = ElementTree.parse(MAIN / "AndroidManifest.xml").find("application")
        self.assertEqual(app.get(ANDROID + "allowBackup"), "true")
        self.assertEqual(app.get(ANDROID + "dataExtractionRules"), "@xml/data_extraction_rules")
        self.assertEqual(app.get(ANDROID + "fullBackupContent"), "@xml/backup_rules")
        modern = ElementTree.parse(RES / "data_extraction_rules.xml")
        self.cloud = modern.find("cloud-backup")
        self.transfer = modern.find("device-transfer")
        self.legacy = ElementTree.parse(RES / "backup_rules.xml").getroot()
        self.all_rules = (self.cloud, self.transfer, self.legacy)

    def test_personal_data_stays_eligible_without_service_credentials(self):
        for rules in self.all_rules:
            for domain, path in (
                ("sharedpref", "rhythm_preferences.xml"),
                ("sharedpref", "artwork_overrides.xml"),
                ("database", "rhythm_database"),
                ("file", "playback_history.json"),
                ("file", "artist_selections/portrait.jpg"),
                ("file", "custom_artwork/artwork_1.jpg"),
                ("file", "playlist_images/1.jpg"),
            ):
                self.assertTrue(eligible(rules, domain, path), (rules.tag, path))
            for domain, path in (
                ("root", "app_webview_music_assistant/Default/Cookies"),
                ("sharedpref", "music_assistant.xml"),
                ("sharedpref", "music_assistant_native.xml"),
                ("external", "Download/update.apk"),
            ):
                self.assertFalse(eligible(rules, domain, path), (rules.tag, path))
            for rule in rules:
                self.assertNotIn("*", rule.attrib["path"])

    def test_bulk_art_and_downloads_can_move_directly_between_devices(self):
        for path in ("artist_images/old.jpg", "embedded_artwork/album.jpg", "streaming_downloads/track"):
            self.assertFalse(eligible(self.cloud, "file", path))
            self.assertFalse(eligible(self.legacy, "file", path))
            self.assertTrue(eligible(self.transfer, "file", path))
        self.assertTrue(eligible(self.cloud, "file", "lyrics/edited.lrc"))
        self.assertTrue(eligible(self.cloud, "external", "Music/Playlists/list.m3u8"))
