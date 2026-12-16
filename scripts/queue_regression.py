"""Coordinate-free queue regression through the Debug Neutron hook."""

import argparse
import base64
import json
import re
import subprocess
import time
from pathlib import Path

from device_regression import CASES, Blocked, Device, write_json


class QueueRegression:
    def __init__(self, device, fixtures):
        self.device = device
        self.fixtures = fixtures
        self.trace = []

    def call(self, command, **arguments):
        request = {"command": command, **arguments}
        encoded = base64.b64encode(json.dumps(request).encode()).decode()
        output = self.device.adb(
            "shell", "am", "broadcast", "--receiver-registered-only",
            "-a", "io.github.neutronlyrichook.debug.QUEUE_TEST",
            "-p", "com.neutroncode.mp", "--es", "request", encoded,
        )
        match = re.search(r'data="([A-Za-z0-9+/=]+)"', output)
        if not match:
            raise Blocked("Debug bridge unavailable; start Neutron with the Debug module enabled")
        response = json.loads(base64.b64decode(match.group(1)))
        if command != "state":
            self.trace.append({"request": request, "response": response})
        if not response["ok"]:
            raise AssertionError(response["error"])
        return response["value"]

    def wait(self, **expected):
        deadline = time.monotonic() + 12
        while True:
            actual = self.call("state")
            if all(
                actual.get(key) in value if isinstance(value, frozenset) else actual.get(key) == value
                for key, value in expected.items()
            ):
                self.trace.append({"expected": self.report_expectations(expected), "state": actual})
                return actual
            if time.monotonic() >= deadline:
                self.trace.append({"expected": self.report_expectations(expected), "state": actual})
                raise AssertionError(f"Playback state did not match {expected}")
            time.sleep(0.18)

    @staticmethod
    def report_expectations(expected):
        return {key: sorted(value) if isinstance(value, frozenset) else value for key, value in expected.items()}

    def fixture(self, key):
        if not self.fixtures.get(key):
            raise Blocked(f"Missing fixture: {key}")
        return self.fixtures[key]

    def open(self, source, guid=None, shuffle=False, repeat="OFF"):
        self.call("shuffle", enabled=shuffle)
        self.wait(shuffle=shuffle)
        for _ in range(3):
            mode = self.wait()["repeat"]
            if mode == repeat:
                break
            self.call("cycle_repeat")
            deadline = time.monotonic() + 4
            while self.call("state")["repeat"] == mode:
                if time.monotonic() >= deadline:
                    raise AssertionError("Repeat mode did not change")
                time.sleep(0.18)
        self.wait(repeat=repeat)
        track = guid or source["first"]
        self.call("play_source", guid=track, container_guid=source["album"], container_type=5)
        return self.wait(container_guid=source["album"], current_guid=track, playing_guid=track, playing=True)

    def later(self, guid, expected=1):
        result = self.call("add_later", guid=guid)
        if result["added"] != expected:
            raise AssertionError(f"Unexpected add_later result: {result}")

    def append(self, album, expected):
        result = self.call("append_album", album_guid=album)
        if result["added"] != expected:
            raise AssertionError(f"Unexpected append_album result: {result}")

    def near_end(self, expected):
        before = self.wait(playing=True)
        if before["duration_ms"] <= 0 or before["playing_guid"] == "0":
            raise AssertionError("Current audio has no playable duration")
        self.call("seek", position_ms=max(0, before["duration_ms"] - 1500))
        return self.wait(current_guid=expected, playing_guid=expected, playing=True)

    def verify_progress(self, guid):
        first = self.wait(playing_guid=guid, playing=True)
        if first["duration_ms"] <= 0:
            raise AssertionError("Track has no playable duration")
        deadline = time.monotonic() + 5
        while True:
            actual = self.wait(playing_guid=guid, playing=True)
            if actual["position_ms"] > first["position_ms"] + 250:
                return
            if time.monotonic() >= deadline:
                raise AssertionError("Playback position did not advance")
            time.sleep(0.18)

    def verify_repeat_one(self, upcoming):
        self.call("cycle_repeat")
        self.wait(repeat="ALL")
        self.call("cycle_repeat")
        before = self.wait(repeat="ONE", playing=True)
        self.call("seek", position_ms=before["duration_ms"] - 1500)
        advanced = self.wait(current_guid=before["current_guid"], playing=True)
        if advanced["position_ms"] < before["duration_ms"] - 2000:
            raise AssertionError("Seek did not reach the end of the current track")
        deadline = time.monotonic() + 12
        while True:
            actual = self.wait(current_guid=before["current_guid"], playing_guid=before["playing_guid"], playing=True)
            if actual["position_ms"] < advanced["position_ms"] - 3000:
                break
            if time.monotonic() >= deadline:
                raise AssertionError("Repeat-one did not restart the current track")
            time.sleep(0.18)
        self.wait(repeat="ONE", upcoming_guids=upcoming)
        self.call("cycle_repeat")
        self.wait(repeat="OFF")

    def prefix(self, guids):
        actual = self.wait()
        if actual["upcoming_guids"][:len(guids)] != guids:
            raise AssertionError(f"Expected upcoming {guids}, got {actual['upcoming_guids']}")

    def run(self, name):
        if name in UI_CASES:
            raise Blocked("Requires the UI entry-point check in device_regression.py")
        if name == "empty_queue":
            state = self.wait()
            if state["current_guid"] is not None:
                raise Blocked("Start with a test library and no active queue")
            self.later(self.fixture("later")[0], expected=-2)
            self.append(self.fixture("source")["album"], expected=-2)
            self.wait(current_guid=None, playing=False)
            return

        source = self.fixture("source")
        later = self.fixture("later")
        # A previous case can leave temporary entries in its still-active session.
        # Start each case from a fresh Neutron process before testing its transitions.
        if name in {"album_later", "repeat_one"}:
            for shuffle in (False, True):
                self.open(source, shuffle=shuffle)
                before = self.open(self.fixture("other"), shuffle=shuffle)
                self.call("seek", position_ms=0)
                self.later(later[0])
                expected = source["tracks"]
                result = self.call("add_album_later", album_guid=source["album"])
                if result != {"added": len(expected), "requested": len(expected)}:
                    raise AssertionError(f"Unexpected add_album_later result: {result}")
                self.wait(current_guid=before["current_guid"], playing=True)
                self.prefix([later[0]] + expected)
                if name == "repeat_one":
                    self.verify_repeat_one(self.wait()["upcoming_guids"])
                else:
                    self.near_end(later[0])
                    self.near_end(expected[0])
                    self.near_end(expected[1])
            return
        self.device.execute({"restart": True}, Path("."), {})
        self.ready()
        if name == "subgroups":
            source = self.fixture("multidisc")
            for current in (source["first"], source["second_disc"]):
                self.open(source, current)
                self.later(later[0])
                self.prefix([later[0]])
                self.near_end(later[0])
                album = self.fixture("append")["album"]
                tracks = self.call("album", album_guid=album)["guids"]
                if not tracks:
                    raise Blocked("Append album is empty")
                before_append = self.wait()["queue_guids"]
                self.append(album, len(tracks))
                self.wait(queue_guids=before_append + tracks)
            return

        if name in {"source_return", "source_switch"}:
            other = self.fixture("other")
            for shuffle, repeat in ((False, "OFF"), (True, "ALL")):
                for insertion in ("later", "album"):
                    before = self.open(source, shuffle=shuffle, repeat=repeat)
                    if sorted(before["queue_guids"]) != sorted(source["tracks"]):
                        raise AssertionError("Source did not start with its original tracks")
                    if insertion == "later":
                        for guid in later[:2]:
                            self.later(guid)
                    else:
                        self.append(other["album"], len(other["tracks"]))
                    after = self.wait()
                    added = 2 if insertion == "later" else len(other["tracks"])
                    if len(after["queue_guids"]) != len(source["tracks"]) + added:
                        raise AssertionError("Temporary tracks were not present before switching")
                    switched = self.open(other, shuffle=shuffle, repeat=repeat)
                    if sorted(switched["queue_guids"]) != sorted(other["tracks"]):
                        raise AssertionError("Temporary tracks leaked into the new source")
                    if name == "source_switch":
                        continue
                    browsed = self.call("browse_album", album_guid=source["album"])["guids"]
                    if sorted(browsed) != sorted(source["tracks"]):
                        raise AssertionError("Temporary tracks leaked into the library album")
                    reopened = self.open(source, shuffle=shuffle, repeat=repeat)
                    if sorted(reopened["queue_guids"]) != sorted(source["tracks"]):
                        raise AssertionError("Temporary tracks leaked into the reopened queue")
                    next_track = (
                        frozenset(source["tracks"]) - {source["first"]}
                        if shuffle else source["tracks"][1]
                    )
                    played = self.near_end(next_track)
                    if played["playing_guid"] != played["current_guid"]:
                        raise AssertionError("Host queue and playback selected different tracks")
            return

        before = self.open(source, shuffle=name in {"shuffle_active", "shuffle_disable"})
        if name == "fifo":
            for guid in later:
                self.later(guid)
            self.wait(current_guid=before["current_guid"], playing=True)
            self.prefix(later + [source["tracks"][1]])
            for guid in later + [source["tracks"][1]]:
                self.near_end(guid)
        elif name in {"duplicate_guid", "same_title"}:
            guids = [later[0], later[0], source["first"]] if name == "duplicate_guid" else self.fixture("same_title")
            for guid in guids:
                self.later(guid)
            self.prefix(guids)
            previous = None
            for guid in guids:
                if guid == previous:
                    before = self.wait(playing=True)
                    self.call("seek", position_ms=max(0, before["duration_ms"] - 1500))
                    self.wait(current_index=before["current_index"] + 1, current_guid=guid, playing=True)
                else:
                    self.near_end(guid)
                previous = guid
        elif name in {"paused", "shuffle_active", "cloud_album"}:
            album = self.fixture("cloud_album" if name == "cloud_album" else "append")
            guids = self.call("album", album_guid=album["album"])["guids"]
            if not guids:
                raise Blocked("Test album has no available track metadata")
            if name == "paused":
                self.call("seek", position_ms=12_000)
                self.call("playback", playing=False)
                before = self.wait(playing=False)
            for guid in later[:2]:
                self.later(guid)
            with_later = self.wait()
            self.append(album["album"], len(guids))
            after = self.wait()
            if after["queue_guids"] != with_later["queue_guids"] + guids:
                raise AssertionError("Album was not appended in track order")
            self.prefix(later[:2])
            if after["current_guid"] != before["current_guid"] or after["playing"] != before["playing"]:
                raise AssertionError("Insertion changed current playback")
            if name == "paused":
                if abs(after["position_ms"] - before["position_ms"]) > 1000:
                    raise AssertionError("Paused position changed")
                self.call("playback", playing=True)
                self.wait(playing=True, playing_guid=before["playing_guid"])
                self.near_end(later[0])
            elif name == "cloud_album":
                self.call("play_queued", guid=guids[0])
                self.verify_progress(guids[0])
            else:
                self.near_end(later[0])
                self.near_end(later[1])
        elif name in {"shuffle_enable", "shuffle_disable", "tap_inserted", "restart", "reorder"}:
            for guid in later[:2]:
                self.later(guid)
            if name.startswith("shuffle_"):
                enable = name == "shuffle_enable"
                self.call("shuffle", enabled=enable)
                self.wait(shuffle=enable)
                self.prefix(later[:2])
                for guid in later[:2]:
                    self.near_end(guid)
            elif name == "tap_inserted":
                self.call("play_queued", guid=later[0])
                self.wait(current_guid=later[0], playing_guid=later[0], playing=True)
                self.prefix([later[1], source["tracks"][1]])
                self.near_end(later[1])
            elif name == "restart":
                self.near_end(later[0])
                self.device.execute({"restart": True}, Path("."), {})
                restored = self.ready()
                if restored["container_guid"] != source["album"]:
                    self.call(
                        "play_source", guid=source["tracks"][1],
                        container_guid=source["album"], container_type=5,
                    )
                reopened = self.wait(container_guid=source["album"])
                if sorted(reopened["queue_guids"]) != sorted(source["tracks"]):
                    raise AssertionError("Restart resurrected temporary queue entries")
            else:
                self.call("reorder", **{"from": later[1], "to": later[0], "after": False})
                self.wait(upcoming_guids=[later[1], later[0]] + source["tracks"][1:])
                self.near_end(later[1])
        elif name == "cloud_track":
            guid = self.fixture("cloud_track")
            self.later(guid)
            self.prefix([guid])
            self.near_end(guid)
            self.verify_progress(guid)
        elif name == "invalid_track":
            invalid = self.fixture("invalid_guid")
            result = self.call("append_tracks", guids=[later[0], invalid, later[1]])
            if result != {"added": 2, "requested": 3}:
                raise AssertionError(f"Unexpected partial append result: {result}")
            self.wait(queue_guids=before["queue_guids"] + later[:2])

    def ready(self):
        deadline = time.monotonic() + 30
        while True:
            try:
                state = self.wait()
                if state["playing_guid"] != "-1" or not state["playing"]:
                    return state
                raise Blocked("Neutron is still loading or scanning the library")
            except (Blocked, AssertionError):
                if time.monotonic() >= deadline:
                    raise
                time.sleep(0.5)


UI_CASES = {"album_artist", "album_detail", "album_library", "entry_points"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--fixtures", type=Path, required=True)
    parser.add_argument("--output", type=Path, default=Path(".tmp/queue-regression.json"))
    parser.add_argument("--only", action="append", choices=CASES)
    args = parser.parse_args()
    suite = QueueRegression(Device(args.serial), json.loads(args.fixtures.read_text(encoding="utf-8")))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    suite.ready()
    results = {}
    default_order = ["empty_queue", *(name for name in CASES if name != "empty_queue")]
    for case in args.only or default_order:
        suite.trace = []
        status, reason = "PASS", ""
        try:
            suite.run(case)
        except Blocked as exc:
            status, reason = "BLOCKED", str(exc)
        except (AssertionError, subprocess.SubprocessError, OSError, ValueError) as exc:
            status, reason = "FAIL", str(exc)
        results[case] = {"status": status, "reason": reason, "trace": suite.trace}
        print(f"{case}: {status} {reason}", flush=True)
        write_json(args.output, {"serial": args.serial, "cases": results})
    return int(any(case["status"] != "PASS" for case in results.values()))


if __name__ == "__main__":
    raise SystemExit(main())
