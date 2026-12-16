"""Run the Neutron queue regression matrix against an explicitly selected device."""

import argparse
import hashlib
import json
import re
import shlex
import subprocess
import time
from pathlib import Path
from xml.etree import ElementTree


PACKAGE = "com.neutroncode.mp"
CASES = {
    "fifo": "本地 X 播放中，从搜索和另一张专辑依次加入 A/B/C。确认当前曲和位置不变，继续播放显示当前→A→B→C→X 原待播；将进度拖到末尾，实际自然切到 A，再验证 B→C→原待播。",
    "subgroups": "打开多碟专辑，分别以第一碟、第二碟曲目为当前曲加入外部稍后曲目，再追加另一专辑。核对各组原有顺序、插入位置、末尾顺序和实际切歌。",
    "album_detail": "从多首曲目的专辑详情右上更多追加整专。确认每首按碟号/曲号追加到原队尾，数量正确，当前曲和播放状态保持。",
    "album_artist": "从歌手页长按多曲目专辑卡追加整专。确认尾部曲序、提示数量和当前状态。",
    "album_library": "从曲库专辑长按菜单追加多曲目整专。确认尾部曲序、提示数量和当前状态。",
    "album_later": "已有一首稍后播放时加入整张多曲目专辑。确认当前曲继续播放、已有稍后曲目保持优先、整专按原曲序紧随其后。",
    "repeat_one": "已有单曲和整张专辑等待稍后播放时，开启单曲循环，确认当前歌曲自然结束后重播且待播顺序保持。",
    "duplicate_guid": "把队列已有的歌连加两次，再添加当前曲。确认独立副本、当前行唯一高亮，并实际切到副本。",
    "same_title": "从两个不同专辑加入同名但不同 GUID 的歌曲。用歌手/专辑或曲目信息区分，确认两条都保留且按添加顺序播放。",
    "empty_queue": "在无活跃队列的测试状态下分别尝试加入单曲和整专。确认有清晰提示，未开始播放也未崩溃。不要清除用户数据造状态。",
    "paused": "在本地曲目中途暂停，加入稍后曲目并追加整专。确认前后保持暂停和进度，恢复后从原位置继续。",
    "shuffle_active": "开启随机后加入 A/B 和整专。确认 A/B 紧跟当前、专辑曲序在末尾，并实际切歌。",
    "shuffle_enable": "顺序模式加入 A/B 后开启随机。确认 A/B 仍紧跟当前且实际播放顺序一致。",
    "shuffle_disable": "随机模式加入 A/B 后关闭随机。确认 A/B 仍紧跟当前且实际播放顺序一致。",
    "reorder": "加入 A/B/C，验证稍后曲目及原待播曲目的手动重排和实际切歌。另在有重复 GUID 的队列检查拖动限制，确认未移动错误副本。",
    "tap_inserted": "从 X 加入外部 A/B，直接点击继续播放清单中的 A，确认 A 开播且 B 留在待播队列。",
    "source_switch": "在 X 加入外部 A/B，再从曲库选全新的 Y 作为播放来源。确认 Y 队列没有旧插入曲目。",
    "source_return": "在干净 X 加入 A/B，切去 Y 再从曲库重开 X，检查旧插入是否残留；让歌曲自然结束后再次核对。重复一次并记录循环模式。",
    "restart": "在 X 加入 A/B 并播过 A，重启 Neutron 后检查旧的临时曲目未被重新插入。",
    "cloud_track": "本地曲播放中加入 115 曲目，验证实际流式播放、曲名和封面。若 115 服务离线则标记 BLOCKED。",
    "cloud_album": "追加 115 多曲目专辑，核对尾部曲序并实际切至其中的云端曲目验证播放。若 115 服务离线则标记 BLOCKED。",
    "entry_points": "逐一从专辑页、歌手页、曲库、全曲搜索和当前队列长按歌曲入队，确认每个入口都实际改变队列。",
    "invalid_track": "使用带有一首不可加载曲目的测试专辑，确认其余曲目按曲序加入，成功和失败数量准确。缺少该数据则标记 BLOCKED。",
}


CURRENT_CASE = ""
CASE_CHECKPOINTS = []
CONTROL_DIR = None
CONTROL_SEQ = 0


class Device:
    def __init__(self, serial):
        self.serial = serial
        self.log_cleared = False

    def adb(self, *args, binary=False):
        result = subprocess.run(
            ["adb", "-s", self.serial, *map(str, args)],
            capture_output=True, check=True, timeout=120,
        )
        return result.stdout if binary else result.stdout.decode("utf-8", errors="replace").strip()

    def session(self):
        dump = self.adb("shell", "dumpsys", "media_session")
        block = re.search(r"(?m)^( +)package=com\.neutroncode\.mp\s*$", dump)
        if not block:
            return {}
        data = dump[block.end():]
        next_package = re.search(r"(?m)^ *package=", data)
        if next_package:
            data = data[:next_package.start()]
        state = re.search(r"state=([A-Z_]+)\(\d+\), position=(-?\d+)", data)
        metadata = re.search(r"metadata: .*?description=(.+)", data)
        return {
            "state": state.group(1) if state else None,
            "position_ms": int(state.group(2)) if state else None,
            "description": metadata.group(1).strip() if metadata else None,
        }

    def queue_count(self):
        dump = self.adb("logcat", "-d")
        matches = re.findall(r"loadQueueAndHistoryAsync\([^)]*\) count=(\d+)", dump)
        return int(matches[-1]) if matches else None

    def modes(self):
        dump = self.adb("logcat", "-d")
        matches = re.findall(r"readModes .*?-> shuf=(true|false) rep=(OFF|ALL|ONE)", dump)
        if not matches:
            return {}
        shuffle, repeat = matches[-1]
        return {"shuffle": shuffle == "true", "repeat": repeat}

    def evidence(self, directory, label):
        (directory / f"{label}.png").write_bytes(
            self.adb("exec-out", "screencap", "-p", binary=True)
        )
        snapshot = self.session()
        write_json(directory / f"{label}.json", snapshot)
        return snapshot

    def tap_queue_action(self, action):
        resource, label = {
            "later": ("action_queue_play_later", "加入稍后播放"),
            "append_album": ("action_queue_append_album", "加入队列"),
            "album_later": ("action_queue_play_album_later", "整张专辑加入稍后播放"),
        }[action]
        output = self.adb("shell", "uiautomator", "dump", "/dev/tty")
        start = output.find("<?xml")
        end = output.rfind("</hierarchy>")
        if start < 0 or end < 0:
            raise AssertionError("UI hierarchy unavailable")
        nodes = list(ElementTree.fromstring(output[start:end + len("</hierarchy>")]).iter("node"))
        matches = [node for node in nodes if node.get("resource-id", "").endswith(f":id/{resource}")]
        if not matches:
            matches = [node for node in nodes if node.get("text") == label]
        if len(matches) != 1:
            raise AssertionError(f"Expected one visible queue action {action}, found {len(matches)}")
        left, top, right, bottom = map(int, re.findall(r"\d+", matches[0].get("bounds", "")))
        self.adb("shell", "input", "tap", (left + right) // 2, (top + bottom) // 2)

    def execute(self, step, directory, snapshots):
        action, value = next(iter(step.items()))
        if action in {"tap", "swipe", "long_press"}:
            if action == "long_press":
                x, y, duration = value
                value = [x, y, x, y, duration]
            self.adb("shell", "input", "swipe" if action == "long_press" else action, *value)
        elif action == "text":
            self.adb("shell", "input", "text", shlex.quote(value.replace(" ", "%s")))
        elif action == "key":
            self.adb("shell", "input", "keyevent", value)
        elif action == "restart":
            self.adb("shell", "am", "force-stop", PACKAGE)
            self.adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.NeutronMPCore")
        elif action == "sleep":
            time.sleep(float(value))
        elif action == "wait_ready":
            deadline = time.monotonic() + float(value)
            while True:
                actual = self.session()
                desc = actual.get("description") or ""
                if actual.get("state") in {"PLAYING", "PAUSED"} and desc and "-/-" not in desc and "null" not in desc:
                    break
                if time.monotonic() >= deadline:
                    raise AssertionError(f"Neutron 未就绪，实测 {actual}")
                time.sleep(0.5)
        elif action == "clear_log":
            self.adb("logcat", "-c")
            self.log_cleared = True
        elif action == "capture":
            snapshots[value] = self.evidence(directory, value)
        elif action == "expect":
            deadline = time.monotonic() + value.get("timeout", 12)
            while True:
                actual = self.session()
                count = self.queue_count() if "queue_count" in value else None
                modes = self.modes() if ("mode_shuffle" in value or "mode_repeat" in value) else {}
                log_text = self.adb("logcat", "-d") if ("log_contains" in value or "log_not_contains" in value) else ""
                problem = check_session(actual, value, snapshots)
                if not problem and "queue_count" in value and count != value["queue_count"]:
                    problem = f"队列数量应为 {value['queue_count']}，实测 {count}"
                if not problem and "mode_shuffle" in value and modes.get("shuffle") != value["mode_shuffle"]:
                    problem = f"随机模式应为 {value['mode_shuffle']}，实测 {modes}"
                if not problem and "mode_repeat" in value and modes.get("repeat") != value["mode_repeat"]:
                    problem = f"循环模式应为 {value['mode_repeat']}，实测 {modes}"
                if not problem and "log_contains" in value and value["log_contains"] not in log_text:
                    problem = f"日志应包含 {value['log_contains']}"
                if not problem and "log_not_contains" in value and value["log_not_contains"] in log_text:
                    problem = f"日志不应包含 {value['log_not_contains']}"
                if not problem:
                    return
                if time.monotonic() >= deadline:
                    extra = f"，队列数量 {count}" if "queue_count" in value else ""
                    if modes:
                        extra += f"，模式 {modes}"
                    raise AssertionError(f"{problem}，实测 {actual}{extra}")
                time.sleep(0.25)
        elif action == "checkpoint":
            checkpoint(value)
        elif action == "tap_queue_action":
            self.tap_queue_action(value)
        else:
            raise ValueError(f"未知步骤 {action}")


def check_session(actual, expected, snapshots):
    if "state" in expected and actual.get("state") != expected["state"]:
        return f"播放状态应为 {expected['state']}"
    if "contains" in expected and expected["contains"] not in (actual.get("description") or ""):
        return f"当前曲目信息应包含 {expected['contains']}"
    if "not_contains" in expected and expected["not_contains"] in (actual.get("description") or ""):
        return f"当前曲目信息不应包含 {expected['not_contains']}"
    if "same_as" in expected:
        before = snapshots[expected["same_as"]]
        if not before.get("description") or before["description"] != actual.get("description"):
            return "当前曲目应保持"
        if "position_tolerance_ms" in expected:
            if before.get("position_ms") is None or actual.get("position_ms") is None:
                return "缺少播放进度"
            if abs(before["position_ms"] - actual["position_ms"]) > expected["position_tolerance_ms"]:
                return "播放进度超出容差"
    return None


class Blocked(Exception):
    pass


def checkpoint(instruction):
    global CONTROL_SEQ
    if CONTROL_DIR is not None:
        CONTROL_SEQ += 1
        control_id = CONTROL_SEQ
        CONTROL_DIR.mkdir(parents=True, exist_ok=True)
        prompt = CONTROL_DIR / "prompt.json"
        answer = CONTROL_DIR / "answer.json"
        if answer.exists():
            answer.unlink()
        write_json(prompt, {"id": control_id, "case": CURRENT_CASE, "instruction": instruction})
        print(f"\n[CHECKPOINT {control_id}][{CURRENT_CASE}] {instruction}")
        while True:
            if answer.exists():
                try:
                    payload = json.loads(answer.read_text(encoding="utf-8-sig"))
                except (OSError, json.JSONDecodeError):
                    time.sleep(0.2)
                    continue
                if payload.get("id") != control_id:
                    time.sleep(0.2)
                    continue
                action = str(payload.get("action", "")).strip().lower()
                note = str(payload.get("note", "")).strip()
                try:
                    prompt.unlink()
                except OSError:
                    pass
                try:
                    answer.unlink()
                except OSError:
                    pass
                break
            time.sleep(0.2)
        if action == "p":
            CASE_CHECKPOINTS.append({"instruction": instruction, "result": "p", "note": note})
            return
        if action == "f":
            CASE_CHECKPOINTS.append({"instruction": instruction, "result": "f", "note": note})
            raise AssertionError(note or "人工检查失败")
        if action == "b":
            CASE_CHECKPOINTS.append({"instruction": instruction, "result": "b", "note": note})
            raise Blocked(note or "前置条件不足")
        raise ValueError(f"未知 checkpoint 响应：{payload}")
    print(f"\n{instruction}")
    while True:
        result = input("实测通过 [p] / 失败 [f] / 前置条件不足 [b]：").strip().lower()
        if result == "p":
            CASE_CHECKPOINTS.append({"instruction": instruction, "result": "p"})
            return
        if result == "f":
            note = input("记录实际结果：").strip() or "人工检查失败"
            CASE_CHECKPOINTS.append({"instruction": instruction, "result": "f", "note": note})
            raise AssertionError(note)
        if result == "b":
            note = input("缺少的前置条件：").strip() or "前置条件不足"
            CASE_CHECKPOINTS.append({"instruction": instruction, "result": "b", "note": note})
            raise Blocked(note)


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


def validate_profile(profile):
    actions = {"tap", "swipe", "long_press", "text", "key", "restart", "sleep", "wait_ready", "clear_log", "capture", "expect", "checkpoint", "tap_queue_action"}
    for name, steps in profile.items():
        if name not in CASES or not isinstance(steps, list) or not steps:
            raise ValueError(f"无效的用例配置：{name}")
        labels = {"before"}
        for step in steps:
            if not isinstance(step, dict) or len(step) != 1 or not (step.keys() <= actions):
                raise ValueError(f"{name} 无效步骤：{step}")
            if "capture" in step:
                label = step["capture"]
                if not re.fullmatch(r"[A-Za-z0-9_-]+", label) or label in labels | {"after"}:
                    raise ValueError(f"{name} 无效或重复的截图名：{label}")
                labels.add(label)
            if "expect" in step:
                expected = step["expect"]
                if not expected.keys() & {"state", "contains", "not_contains", "same_as", "queue_count", "mode_shuffle", "mode_repeat", "log_contains", "log_not_contains"}:
                    raise ValueError(f"{name} expect 必须有实质断言")
                if "same_as" in expected and expected["same_as"] not in labels:
                    raise ValueError(f"{name} 引用了尚未采集的状态")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", help="ADB serial of the dedicated test phone")
    parser.add_argument("--apk", type=Path, help="Build to install and verify before testing")
    parser.add_argument("--sha256", help="Expected SHA-256 of --apk")
    parser.add_argument("--profile", type=Path, help="Optional recorded steps keyed by case")
    parser.add_argument("--output", type=Path, default=Path(".tmp/device-regression"))
    parser.add_argument("--list", action="store_true", help="List all cases without touching a phone")
    parser.add_argument("--control-dir", type=Path, help="Directory for non-blocking checkpoint prompts and answers")
    parser.add_argument("--only", action="append", default=[], help="Run only the named case(s); development aid, default runs all")
    args = parser.parse_args()
    if args.only:
        unknown = [name for name in args.only if name not in CASES]
        if unknown:
            parser.error(f"未知用例：{', '.join(unknown)}")
    profile = json.loads(args.profile.read_text(encoding="utf-8-sig")) if args.profile else {}
    validate_profile(profile)
    if args.list:
        for name, description in CASES.items():
            print(f"{name:<18} {description}")
        return 0
    if not args.serial or not args.apk or not args.sha256:
        parser.error("--serial, --apk and --sha256 are required for a device run")

    apk_hash = hashlib.sha256(args.apk.read_bytes()).hexdigest()
    if apk_hash != args.sha256.lower():
        parser.error("APK SHA-256 mismatch")

    device = Device(args.serial)
    if device.adb("get-state") != "device":
        parser.error("Selected device is not ready")
    print(device.adb("install", "-r", args.apk))
    module = "io.github.neutronlyrichook"
    installed = device.adb("shell", "pm", "path", module).splitlines()[0].removeprefix("package:")
    if device.adb("shell", "sha256sum", installed).split()[0] != apk_hash:
        parser.error("Installed APK SHA-256 mismatch")
    time.sleep(2.0)
    device.execute({"restart": True}, args.output, {})

    global CONTROL_DIR, CURRENT_CASE, CASE_CHECKPOINTS
    CONTROL_DIR = args.control_dir
    output = args.output / time.strftime("%Y%m%d-%H%M%S")
    output.mkdir(parents=True, exist_ok=False)
    report = {"serial": args.serial, "apk_sha256": apk_hash, "cases": {}}
    for name, description in CASES.items():
        if args.only and name not in args.only:
            continue
        CURRENT_CASE = name
        CASE_CHECKPOINTS = []
        directory = output / name
        directory.mkdir()
        print(f"\n[{name}] {description}")
        status, note = "PASS", ""
        try:
            snapshots = {"before": device.evidence(directory, "before")}
            for step in profile.get(name, []):
                device.execute(step, directory, snapshots)
            checkpoint("确认上述所有断言，包含队列顺序及需要的音频或画面检查。")
        except Blocked as exc:
            status, note = "BLOCKED", str(exc)
        except (AssertionError, ValueError, subprocess.SubprocessError) as exc:
            status, note = "FAIL", str(exc)
        except (EOFError, KeyboardInterrupt):
            status, note = "BLOCKED", "验证中断"
        try:
            device.evidence(directory, "after")
            if status == "FAIL":
                log = device.adb("logcat", "-d", "-t", 600)
                (directory / "logcat.txt").write_text(log, encoding="utf-8")
        except (OSError, subprocess.SubprocessError) as exc:
            if status == "PASS":
                status, note = "FAIL", f"证据采集失败：{exc}"
        report["cases"][name] = {"status": status, "note": note, "checkpoints": list(CASE_CHECKPOINTS)}
        write_json(output / "report.json", report)
        print(f"{name} {status} {note}")
        if note == "验证中断":
            break
    for name in CASES:
        report["cases"].setdefault(name, {"status": "BLOCKED", "note": "本轮未执行"})
    write_json(output / "report.json", report)
    print(output / "report.json")
    return int(any(result["status"] != "PASS" for result in report["cases"].values()))


if __name__ == "__main__":
    raise SystemExit(main())
