"""Synthetic source rows; no screens, real package identifiers, or imported rules."""
import unittest
from audit import inspect

PKG = "example.reader"
ID = '[id="example.reader:id/splash_ad_skip"]'


class AuditTest(unittest.TestCase):
    def reason(self, spec=None, **group):
        group = dict(name="开屏广告", rules=spec or ID, **group)
        return list(inspect({"apps": [{"id": PKG, "groups": [group]}]}, "gkd"))[0][2]

    def test_exact_id_alone_still_requires_manual_review(self):
        self.assertEqual(self.reason(), "manual-only")

    def test_inherited_limits_are_not_lost(self):
        self.assertEqual(self.reason(matchTime=10000), "timing-or-action-limit")
        self.assertEqual(self.reason(activityIds=["example.Splash"]), "activity-or-version-scope")
        self.assertEqual(self.reason(spec={"matches": ID, "actionMaximum": 1}), "timing-or-action-limit")

    def test_selector_actions_and_unknown_fields_are_never_dropped(self):
        for expr in (ID + "[clickable=true]", ID + " > View", ID + " || [text='跳过']"):
            with self.subTest(expr=expr):
                self.assertEqual(self.reason(expr), "not-one-exact-view-id")
        self.assertEqual(self.reason({"matches": ID, "position": {"x": 1}}), "action-or-position")
        self.assertEqual(self.reason({"matches": ID, "newPredicate": True}), "other-source-constraint")

    def test_hashed_scoped_and_non_splash_records(self):
        self.assertEqual(list(inspect([{"-12345": "{}"}], "ltt")), [("-12345", "-", "hashed-package")])
        entry = {"id": "sample", "rule": {"rules": [{"package": PKG, "mode": "splash", "activity": ".A"}]}}
        self.assertEqual(list(inspect({"entries": [entry]}, "community"))[0][2], "activity-or-version-scope")
        self.assertEqual(list(inspect({"apps": [{"id": PKG, "groups": [
            {"name": "权限提示", "rules": ID}, {"name": "小程序开屏广告", "rules": ID}]}]}, "gkd")), [])


if __name__ == "__main__":
    unittest.main()
