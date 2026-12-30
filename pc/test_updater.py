# -*- coding: utf-8 -*-
"""Update判定: same version but different hash must update (2.7 bug)."""
import ap2_updater as u

m = {"version": "2.7.175", "sha256": "aa" * 32}
assert u.is_latest(m, "2.7.175", "aa" * 32) is True
assert u.is_latest(m, "2.7", "bb" * 32) is False
# The shipped bug: manifest and client both "2.7", package already newer.
m2 = {"version": "2.7", "sha256": "cc" * 32}
assert u.is_latest(m2, "2.7", "bb" * 32) is False
assert u.is_latest(m2, "2.7", "cc" * 32) is True
# No hash in manifest: fall back to version equality.
assert u.is_latest({"version": "2.7"}, "2.7", "bb" * 32) is True
assert u.is_latest({"version": "2.7.9"}, "2.7", "bb" * 32) is False
print("test_updater ok")
