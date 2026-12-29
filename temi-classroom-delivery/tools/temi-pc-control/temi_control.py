"""temi 노트북 조종기 (ADB).

노트북과 temi가 같은 Wi-Fi에 있고 temi의 ADB(5555)가 열려 있을 때 실행한다.

    python tools/temi-pc-control/temi_control.py

- 화면 미러: temi 화면을 보여 주고, 클릭하면 그 자리를 탭한다.
- 주행/머리/위치 이동/말하기/모드/배부/순찰/음성/바구니/설정: 앱의 PcControlReceiver(ADB 전용)를 부른다.
  이 기능들은 PcControlReceiver가 들어간 APK가 temi에 설치되어 있어야 한다.
- 볼륨, 앱 시작/종료, APK 설치, 음성 기록 가져오기: ADB만으로 한다.

키보드: W/↑ 전진, S/↓ 후진, A/← 좌회전, D/→ 우회전 (누르고 있는 동안만 움직임), Space/Esc 정지.
"""
from __future__ import annotations

import concurrent.futures
import io
import ipaddress
import json
import os
import queue
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import tkinter as tk
from datetime import datetime
from pathlib import Path
from tkinter import filedialog, messagebox, simpledialog, ttk

try:
    from PIL import Image, ImageTk
except ImportError:  # 미러는 Pillow가 있어야 한다. 나머지는 없어도 된다.
    Image = ImageTk = None

PACKAGE = "kr.hs.gwangyang.temidelivery"
RECEIVER = f"{PACKAGE}/.PcControlReceiver"
ACTION = f"{PACKAGE}.PC_CONTROL"
ADB_PORT = 5555
SPEECH_STREAM = 10  # AI 음성이 나가는 STREAM_ACCESSIBILITY (STREAM_MUSIC과 묶여 있음)

PROJECT_DIR = Path(__file__).resolve().parents[2]
LAST_IP_FILE = PROJECT_DIR / "scripts" / ".temi-last-ip"
DEFAULT_APK = PROJECT_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
VOICE_LOG_DIR = f"/sdcard/Android/data/{PACKAGE}/files/voice-log"

NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)
FONT = "Malgun Gothic"

MODES = {  # RobotMode -> (표시 이름, 색)
    "IDLE": ("대기", "#8e8e93"),
    "ROAMING": ("순찰 중", "#34c759"),
    "DELIVERING": ("배부 중", "#007aff"),
    "LISTENING": ("듣는 중", "#af52de"),
    "CHARGING": ("충전", "#ff9500"),
    "STOPPED": ("멈춤", "#ff3b30"),
}
MISSION_PHASES = {
    "IDLE": "대기", "NAVIGATING": "이동 중", "WAITING_FOR_PICKUP": "수령 기다리는 중", "RETURNING": "복귀 중",
    "COMPLETED": "완료", "FAILED": "실패", "CONFIGURATION_ERROR": "설정 오류", "CANCELLED": "취소됨",
    "EMERGENCY_STOPPED": "긴급 정지",
}
ROAM_PHASES = {
    "OFF": "꺼짐", "BLOCKED": "다른 작업 중이라 쉬는 중", "WAITING": "시작 대기", "MOVING": "이동 중",
    "DWELLING": "잠시 머무는 중", "GOING_HOME": "충전하러 가는 중", "CHARGING": "충전 중", "HALTED": "멈춤",
}
BOOL_SETTINGS = [  # (키, 표시 이름)
    ("autoRoamEnabled", "자율 순찰"),
    ("followPersonEnabled", "앞에 선 사람 따라가기"),
    ("deliveryControlsEnabled", "배부 기능"),
    ("aiAssistantEnabled", "학교 AI 안내"),
    ("voiceInputEnabled", "음성 입력"),
    ("wakeWordEnabled", "'테미야' 호출어 듣기"),
    ("speechOutputEnabled", "AI 음성으로 말하기"),
    ("personTrackingEnabled", "사람 쳐다보기(머리 추적)"),
    ("headAngleHoldEnabled", "머리 각도 고정"),
    ("keepScreenOnEnabled", "화면 항상 켜기"),
    ("immersiveModeEnabled", "전체 화면(몰입 모드)"),
    ("blockBackEnabled", "뒤로 버튼 막기"),
    ("basketIntegrationEnabled", "바구니(ESP32) 연동"),
    ("rangeGuardEnabled", "초음파 장애물 정지"),
    ("frontSonarOnScreen", "앞 초음파 센서가 화면에 달림"),
]
VOICE_MODES = {"TAP_TO_TALK": "눌러서 말하기", "HOLD_TO_TALK": "누르는 동안 말하기"}


# ---------------------------------------------------------------------------
# ADB
# ---------------------------------------------------------------------------

def find_adb() -> str | None:
    candidates = [os.environ.get("ADB"), shutil.which("adb")]
    for root in (os.environ.get("ANDROID_HOME"), os.environ.get("ANDROID_SDK_ROOT"),
                 os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk")):
        if root:
            candidates.append(os.path.join(root, "platform-tools", "adb.exe" if os.name == "nt" else "adb"))
    return next((c for c in candidates if c and os.path.isfile(c)), None)


def sh_quote(value: str) -> str:
    return "'" + value.replace("'", "'\\''") + "'"


def parse_broadcast(out: str) -> dict:
    """`am broadcast` 출력에서 PcControlReceiver의 JSON 응답을 꺼낸다."""
    marker = 'data="'
    start = out.find(marker)
    if start < 0:
        if "Broadcast completed" in out:
            raise RuntimeError("temi 앱에 PC 제어 기능이 없습니다. 새 APK를 설치해 주세요.")
        raise RuntimeError(out or "응답이 없습니다.")
    reply = json.loads(out[start + len(marker):out.rfind('"')])
    if not reply.get("ok"):
        raise RuntimeError(reply.get("error", "명령이 실패했습니다."))
    return reply


class Adb:
    def __init__(self, path: str):
        self.path = path
        self.serial: str | None = None

    def run(self, *args: str, timeout: float = 10, serial: bool = True, binary: bool = False):
        cmd = [self.path]
        if serial and self.serial:
            cmd += ["-s", self.serial]
        cmd += list(args)
        proc = subprocess.run(cmd, capture_output=True, timeout=timeout, creationflags=NO_WINDOW)
        if binary:
            return proc.returncode, proc.stdout, proc.stderr.decode("utf-8", "replace")
        out = proc.stdout.decode("utf-8", "replace") + proc.stderr.decode("utf-8", "replace")
        return proc.returncode, out.strip()

    def shell(self, command: str, timeout: float = 10) -> str:
        return self.run("shell", command, timeout=timeout)[1]

    def connect(self, address: str) -> tuple[bool, str]:
        _, out = self.run("connect", address, serial=False, timeout=8)
        return "connected to" in out, out

    def manufacturer(self, serial: str) -> str:
        code, out = self.run("-s", serial, "shell", "getprop ro.product.manufacturer", serial=False, timeout=5)
        return out.strip().lower() if code == 0 else ""

    def devices(self) -> list[str]:
        _, out = self.run("devices", serial=False)
        return [line.split()[0] for line in out.splitlines()[1:] if line.strip().endswith("device")]

    def control(self, cmd: str, timeout: float = 6, **extras) -> dict:
        """PcControlReceiver를 부르고 JSON 응답을 돌려준다."""
        parts = [f"am broadcast -n {RECEIVER} -a {ACTION} --es cmd {cmd}"]
        for key, value in extras.items():
            if isinstance(value, bool):
                parts.append(f"--ez {key} {str(value).lower()}")
            elif isinstance(value, int):
                parts.append(f"--ei {key} {value}")
            elif isinstance(value, float):
                parts.append(f"--ef {key} {value:.3f}")
            else:
                parts.append(f"--es {key} {sh_quote(str(value))}")
        return parse_broadcast(self.shell(" ".join(parts), timeout=timeout))


def local_ipv4s() -> list[str]:
    addrs: set[str] = set()
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            addrs.add(s.getsockname()[0])
    except OSError:
        pass
    try:
        addrs.update(i[4][0] for i in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET))
    except OSError:
        pass
    return sorted(a for a in addrs if not a.startswith(("127.", "169.254.")))


def scan_hosts() -> list[str]:
    """노트북의 /24와, 학교망에서 temi가 잡혔던 192.168.100~107 대역을 후보로 만든다."""
    hosts: list[str] = []
    seen: set[str] = set()
    nets = [ipaddress.ip_network(f"{ip}/24", strict=False) for ip in local_ipv4s()]
    nets += [ipaddress.ip_network(f"192.168.{n}.0/24") for n in range(100, 108)]
    for net in nets:
        for host in net.hosts():
            text = str(host)
            if text not in seen:
                seen.add(text)
                hosts.append(text)
    return hosts


def port_open(host: str, port: int = ADB_PORT, timeout: float = 0.35) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


# ---------------------------------------------------------------------------
# GUI
# ---------------------------------------------------------------------------

class TemiControlApp:
    MIRROR_W = 640
    MIRROR_H = 360

    def __init__(self, root: tk.Tk, adb: Adb):
        self.root = root
        self.adb = adb
        self.ui_queue: queue.Queue = queue.Queue()
        self.status_lock = threading.Lock()
        self.screen_size = (1920, 1080)
        self.mirror_photo = None
        self.mirror_running = False
        self.held: set[str] = set()
        self.drive_thread: threading.Thread | None = None
        self.locations: list[str] = []
        self.polling = False
        self.setting_vars: dict[str, tk.Variable] = {}

        root.title("temi 노트북 조종기")
        root.geometry("1400x840")
        root.minsize(1200, 760)
        self._build()
        self._bind_keys()
        root.after(50, self._drain_ui_queue)
        root.after(300, self._auto_connect)

    # ----- layout ----------------------------------------------------------

    def _build(self):
        style = ttk.Style()
        style.configure("TButton", font=(FONT, 10))
        style.configure("TCheckbutton", font=(FONT, 10))
        style.configure("TLabel", font=(FONT, 10))
        style.configure("TNotebook.Tab", font=(FONT, 10, "bold"), padding=(10, 4))
        style.configure("Stop.TButton", font=(FONT, 15, "bold"), foreground="#b00020")
        style.configure("Big.TButton", font=(FONT, 11, "bold"), padding=6)
        style.configure("Pad.TButton", font=(FONT, 14, "bold"), padding=8)

        # 상단: 연결
        top = ttk.Frame(self.root, padding=(10, 8))
        top.pack(fill="x")
        ttk.Label(top, text="temi 주소").pack(side="left")
        self.addr_var = tk.StringVar(value=self._last_address())
        ttk.Entry(top, textvariable=self.addr_var, width=22).pack(side="left", padx=6)
        ttk.Button(top, text="연결", command=self.on_connect).pack(side="left")
        ttk.Button(top, text="temi 찾기", command=self.on_scan).pack(side="left", padx=4)
        ttk.Button(top, text="연결 끊기", command=self.on_disconnect).pack(side="left")
        self.conn_var = tk.StringVar(value="연결 안 됨")
        self.conn_label = ttk.Label(top, textvariable=self.conn_var, foreground="#888")
        self.conn_label.pack(side="left", padx=12)
        ttk.Button(top, text="■ 전부 정지", style="Stop.TButton", command=self.on_stop_all).pack(side="right")

        # 상태 줄: 모드 배지 + 로봇 상태
        bar = ttk.Frame(self.root, padding=(10, 0, 10, 6))
        bar.pack(fill="x")
        self.mode_badge = tk.Label(bar, text="  모드 —  ", bg="#c7c7cc", fg="white", font=(FONT, 12, "bold"), padx=10)
        self.mode_badge.pack(side="left")
        self.status_var = tk.StringVar(value="")
        ttk.Label(bar, textvariable=self.status_var, font=(FONT, 10)).pack(side="left", padx=10)

        body = ttk.Frame(self.root, padding=(10, 0, 10, 8))
        body.pack(fill="both", expand=True)

        # 왼쪽: 화면 미러 + 기록
        left = ttk.Frame(body)
        left.pack(side="left", fill="both")
        mirror_box = ttk.LabelFrame(left, text="temi 화면 (클릭하면 그 자리를 탭)", padding=6)
        mirror_box.pack(fill="x")
        self.canvas = tk.Canvas(mirror_box, width=self.MIRROR_W, height=self.MIRROR_H,
                                bg="#111", highlightthickness=0, cursor="hand2")
        self.canvas.pack()
        self.canvas.create_text(self.MIRROR_W // 2, self.MIRROR_H // 2, fill="#777",
                                text="연결한 뒤 '화면 보기'를 켜 주세요", font=(FONT, 12))
        self.canvas.bind("<Button-1>", self.on_mirror_click)
        row = ttk.Frame(mirror_box)
        row.pack(fill="x", pady=(6, 0))
        self.mirror_var = tk.BooleanVar(value=False)
        ttk.Checkbutton(row, text="화면 보기 (자동 새로고침)", variable=self.mirror_var,
                        command=self.on_mirror_toggle).pack(side="left")
        ttk.Button(row, text="한 번 캡처", command=lambda: self._bg(self._capture_once)).pack(side="left", padx=6)
        ttk.Button(row, text="◀ 뒤로", command=lambda: self._key("KEYCODE_BACK")).pack(side="right")
        ttk.Button(row, text="● 홈", command=lambda: self._key("KEYCODE_HOME")).pack(side="right", padx=4)
        ttk.Button(row, text="스크린샷 저장", command=self.on_save_screenshot).pack(side="right")

        log_box = ttk.LabelFrame(left, text="기록", padding=6)
        log_box.pack(fill="both", expand=True, pady=(8, 0))
        self.log_text = tk.Text(log_box, height=8, width=80, state="disabled", font=("Consolas", 9), wrap="word")
        self.log_text.pack(fill="both", expand=True)

        # 오른쪽: 탭
        tabs = ttk.Notebook(body)
        tabs.pack(side="left", fill="both", expand=True, padx=(10, 0))
        for title, builder in (
            ("주행", self._tab_drive), ("모드", self._tab_mode), ("배부", self._tab_delivery),
            ("음성·AI", self._tab_voice), ("바구니", self._tab_basket), ("설정", self._tab_settings),
            ("시스템", self._tab_system),
        ):
            frame = ttk.Frame(tabs, padding=10)
            tabs.add(frame, text=title)
            builder(frame)

    def _buttons(self, parent, items, columns=2, style=None):
        grid = ttk.Frame(parent)
        grid.pack(fill="x", pady=(4, 0))
        for i, (label, fn) in enumerate(items):
            kwargs = {"style": style} if style else {}
            ttk.Button(grid, text=label, command=fn, **kwargs).grid(
                row=i // columns, column=i % columns, sticky="ew", padx=2, pady=2)
        for c in range(columns):
            grid.columnconfigure(c, weight=1)
        return grid

    def _tab_drive(self, tab):
        drive = ttk.LabelFrame(tab, text="주행 (누르는 동안만 이동 · WASD/방향키 · Space 정지)", padding=8)
        drive.pack(fill="x")
        pad = ttk.Frame(drive)
        pad.pack()
        self._pad_button(pad, "▲", "up", 0, 1)
        self._pad_button(pad, "◀", "left", 1, 0)
        ttk.Button(pad, text="정지", style="Stop.TButton", width=6,
                   command=self.on_stop).grid(row=1, column=1, padx=4, pady=4, ipady=6)
        self._pad_button(pad, "▶", "right", 1, 2)
        self._pad_button(pad, "▼", "down", 2, 1)
        sp = ttk.Frame(drive)
        sp.pack(fill="x", pady=(6, 0))
        ttk.Label(sp, text="속도").pack(side="left")
        self.speed_var = tk.DoubleVar(value=0.4)
        ttk.Scale(sp, from_=0.1, to=1.0, variable=self.speed_var,
                  command=lambda _=None: self.speed_label.config(text=f"{self.speed_var.get():.1f}")
                  ).pack(side="left", fill="x", expand=True, padx=6)
        self.speed_label = ttk.Label(sp, text="0.4", width=4)
        self.speed_label.pack(side="left")
        self._buttons(drive, [
            ("↺ 왼쪽 90°", lambda: self._control("turn", deg=90, speed=0.5)),
            ("↻ 오른쪽 90°", lambda: self._control("turn", deg=-90, speed=0.5)),
            ("뒤돌기 180°", lambda: self._control("turn", deg=180, speed=0.5)),
            ("나 따라오기", lambda: self._control("follow")),
        ], columns=4)

        head = ttk.LabelFrame(tab, text="머리 각도 (-25° 아래 ~ 55° 위)", padding=8)
        head.pack(fill="x", pady=(8, 0))
        self.tilt_var = tk.IntVar(value=0)
        hs = ttk.Frame(head)
        hs.pack(fill="x")
        ttk.Scale(hs, from_=-25, to=55, variable=self.tilt_var,
                  command=lambda _=None: self.tilt_label.config(text=f"{int(self.tilt_var.get())}°")
                  ).pack(side="left", fill="x", expand=True)
        self.tilt_label = ttk.Label(hs, text="0°", width=5)
        self.tilt_label.pack(side="left")
        self._buttons(head, [
            ("적용", lambda: self._tilt(int(self.tilt_var.get()))),
            ("정면 0°", lambda: self._tilt(0)), ("위 45°", lambda: self._tilt(45)),
            ("아래 -20°", lambda: self._tilt(-20)),
        ], columns=4)

        go = ttk.LabelFrame(tab, text="저장된 위치로 이동", padding=8)
        go.pack(fill="x", pady=(8, 0))
        row = ttk.Frame(go)
        row.pack(fill="x")
        self.loc_var = tk.StringVar()
        self.loc_combo = ttk.Combobox(row, textvariable=self.loc_var, state="readonly")
        self.loc_combo.pack(side="left", fill="x", expand=True)
        ttk.Button(row, text="이동", command=lambda: self._goto(self.loc_var.get())).pack(side="left", padx=4)
        ttk.Button(row, text="충전기로", command=lambda: self._goto("home base")).pack(side="left")
        self.loc_hint = ttk.Label(go, text="위치 목록은 temi에 연결되면 채워집니다.", foreground="#888")
        self.loc_hint.pack(anchor="w", pady=(4, 0))

        talk = ttk.LabelFrame(tab, text="temi 기본 음성으로 말하기", padding=8)
        talk.pack(fill="x", pady=(8, 0))
        self.speak_var = tk.StringVar()
        self._entry_with_button(talk, self.speak_var, "말하기", lambda t: self._control("speak", text=t))

    def _tab_mode(self, tab):
        box = ttk.LabelFrame(tab, text="지금 모드", padding=10)
        box.pack(fill="x")
        self.mode_big = tk.Label(box, text="—", font=(FONT, 26, "bold"), fg="white", bg="#c7c7cc", pady=8)
        self.mode_big.pack(fill="x")
        self.mode_detail = ttk.Label(box, text="", wraplength=560, justify="left")
        self.mode_detail.pack(anchor="w", pady=(6, 0))

        modes = ttk.LabelFrame(tab, text="모드 바꾸기", padding=10)
        modes.pack(fill="x", pady=(8, 0))
        self._buttons(modes, [
            ("▶ 순찰 시작 (자율 순찰 켜기 + 재개)", self.on_roam_start),
            ("■ 순찰 끄기", lambda: self._app("roam_off")),
            ("🚚 배부 시작", lambda: self._app("delivery_start")),
            ("🎤 듣기 시작 (음성 입력)", lambda: self._app("voice_start")),
            ("🔌 충전기로 보내기", lambda: self._goto("home base")),
            ("🚶 사람 따라가기", lambda: self._control("follow")),
            ("⏸ 멈춤 / ▶ 다시 시작 (모드 화면 버튼)", lambda: self._app("mode_stop")),
            ("⏹ 그 자리에서 정지", self.on_stop),
        ], columns=2, style="Big.TButton")

        roam = ttk.LabelFrame(tab, text="순찰 세부", padding=10)
        roam.pack(fill="x", pady=(8, 0))
        self._buttons(roam, [
            ("순찰 잠시 멈춤", lambda: self._app("roam_halt")),
            ("순찰 재개", lambda: self._app("roam_resume")),
            ("지도·순찰 경로 다시 읽기", lambda: self._app("roam_reload")),
        ], columns=3)

        screen = ttk.LabelFrame(tab, text="temi 화면", padding=10)
        screen.pack(fill="x", pady=(8, 0))
        self._buttons(screen, [
            ("모드 화면 보이기", lambda: self._app("show_mode_screen")),
            ("관리자 화면 열기", lambda: self._app("show_admin")),
        ], columns=2)

    def _tab_delivery(self, tab):
        box = ttk.LabelFrame(tab, text="배부 상태", padding=8)
        box.pack(fill="x")
        self.mission_var = tk.StringVar(value="—")
        ttk.Label(box, textvariable=self.mission_var, wraplength=560, justify="left").pack(anchor="w")
        self.stops_tree = ttk.Treeview(box, columns=("now", "recipient", "supply", "qty", "dest"),
                                       show="headings", height=7)
        for col, title, width in (("now", "", 30), ("recipient", "받는 사람", 140), ("supply", "물품", 140),
                                  ("qty", "수량", 50), ("dest", "위치", 140)):
            self.stops_tree.heading(col, text=title)
            self.stops_tree.column(col, width=width, anchor="w")
        self.stops_tree.pack(fill="x", pady=(6, 0))

        ctl = ttk.LabelFrame(tab, text="배부 조작", padding=8)
        ctl.pack(fill="x", pady=(8, 0))
        self._buttons(ctl, [
            ("배부 시작", lambda: self._app("delivery_start")),
            ("수령 확인", lambda: self._app("pickup")),
            ("다시 시도", lambda: self._app("retry")),
            ("이 지점 건너뛰기", lambda: self._app("skip")),
            ("지금 복귀", lambda: self._app("return")),
            ("배부 취소", lambda: self._app("cancel")),
            ("초기화", lambda: self._app("reset")),
            ("경로 다시 읽기", lambda: self._app("reload_route")),
            ("물품 AI 설명", lambda: self._app("supply_guide")),
        ], columns=3)
        ttk.Button(ctl, text="⚠ 긴급 정지", style="Stop.TButton",
                   command=lambda: self._app("estop")).pack(fill="x", pady=(6, 0))

    def _tab_voice(self, tab):
        box = ttk.LabelFrame(tab, text="음성 상태", padding=8)
        box.pack(fill="x")
        self.voice_var = tk.StringVar(value="—")
        ttk.Label(box, textvariable=self.voice_var, wraplength=560, justify="left").pack(anchor="w")
        self._buttons(box, [
            ("🎤 듣기 시작", lambda: self._app("voice_start")),
            ("듣기 취소", lambda: self._app("voice_cancel")),
            ("말 멈추기", lambda: self._app("speech_stop")),
        ], columns=3)

        ask = ttk.LabelFrame(tab, text="학교 AI에게 질문 (temi가 답을 말함)", padding=8)
        ask.pack(fill="x", pady=(8, 0))
        self.ask_var = tk.StringVar()
        self._entry_with_button(ask, self.ask_var, "질문", lambda t: self._app("ask", text=t))
        self.answer_var = tk.StringVar(value="")
        ttk.Label(ask, textvariable=self.answer_var, wraplength=560, justify="left",
                  foreground="#333").pack(anchor="w", pady=(6, 0))

        say = ttk.LabelFrame(tab, text="AI 목소리로 말하기 (Gemini 음성)", padding=8)
        say.pack(fill="x", pady=(8, 0))
        self.say_var = tk.StringVar()
        self._entry_with_button(say, self.say_var, "말하기", lambda t: self._app("say", text=t))

    def _tab_basket(self, tab):
        box = ttk.LabelFrame(tab, text="바구니 상태", padding=8)
        box.pack(fill="x")
        self.basket_var = tk.StringVar(value="—")
        ttk.Label(box, textvariable=self.basket_var, wraplength=560, justify="left").pack(anchor="w")
        self._buttons(tab, [
            ("상태 새로고침", lambda: self._app("basket_refresh")),
            ("열기 (비밀번호)", self.on_basket_unlock),
            ("잠그기", lambda: self._app("basket_lock")),
            ("안전 잠금", lambda: self._app("basket_safe_lock")),
        ], columns=2, style="Big.TButton")
        ttk.Label(tab, text="바구니 연동 켜기/끄기와 주소는 '설정' 탭에 있습니다.", foreground="#888").pack(anchor="w", pady=8)

    def _tab_settings(self, tab):
        ttk.Label(tab, text="체크하면 바로 temi에 저장됩니다. (temi 관리자 화면 설정과 같은 값)",
                  foreground="#666").pack(anchor="w")
        grid = ttk.Frame(tab)
        grid.pack(fill="x", pady=(6, 0))
        for i, (key, label) in enumerate(BOOL_SETTINGS):
            var = tk.BooleanVar(value=False)
            self.setting_vars[key] = var
            ttk.Checkbutton(grid, text=label, variable=var,
                            command=lambda k=key, v=var: self._set(k, "true" if v.get() else "false")
                            ).grid(row=i // 2, column=i % 2, sticky="w", padx=4, pady=2)

        row = ttk.Frame(tab)
        row.pack(fill="x", pady=(10, 0))
        ttk.Label(row, text="음성 버튼 방식").pack(side="left")
        self.voice_mode_var = tk.StringVar()
        combo = ttk.Combobox(row, textvariable=self.voice_mode_var, state="readonly", width=18,
                             values=list(VOICE_MODES.values()))
        combo.pack(side="left", padx=6)
        combo.bind("<<ComboboxSelected>>", lambda _e: self._set(
            "voiceActivationMode", next(k for k, v in VOICE_MODES.items() if v == self.voice_mode_var.get())))
        ttk.Label(row, text="고정 머리 각도").pack(side="left", padx=(16, 0))
        self.head_hold_var = tk.IntVar(value=0)
        ttk.Spinbox(row, from_=-25, to=55, textvariable=self.head_hold_var, width=5).pack(side="left", padx=6)
        ttk.Button(row, text="저장", command=lambda: self._set("headAngleDegrees", str(self.head_hold_var.get()))
                   ).pack(side="left")

        basket = ttk.LabelFrame(tab, text="바구니 연결", padding=8)
        basket.pack(fill="x", pady=(10, 0))
        self.text_settings: dict[str, tk.StringVar] = {}
        for i, (key, label) in enumerate((("basketBaseUrl", "주소"), ("basketDeviceId", "기기 ID"),
                                          ("basketDeviceToken", "토큰"))):
            ttk.Label(basket, text=label).grid(row=i, column=0, sticky="w")
            var = tk.StringVar()
            self.text_settings[key] = var
            ttk.Entry(basket, textvariable=var, width=40, show="•" if key == "basketDeviceToken" else ""
                      ).grid(row=i, column=1, sticky="ew", padx=6, pady=2)
            ttk.Button(basket, text="저장", command=lambda k=key, v=var: self._set(k, v.get())
                       ).grid(row=i, column=2)
        basket.columnconfigure(1, weight=1)
        self.token_hint = ttk.Label(basket, text="토큰은 보안상 temi에서 읽어 오지 않습니다. 바꿀 때만 입력하세요.",
                                    foreground="#888")
        self.token_hint.grid(row=3, column=0, columnspan=3, sticky="w", pady=(4, 0))

    def _tab_system(self, tab):
        vol = ttk.LabelFrame(tab, text="음성 볼륨 (0~15)", padding=8)
        vol.pack(fill="x")
        self.vol_var = tk.IntVar(value=8)
        ttk.Scale(vol, from_=0, to=15, variable=self.vol_var,
                  command=lambda _=None: self.vol_label.config(text=str(int(self.vol_var.get())))
                  ).pack(side="left", fill="x", expand=True)
        self.vol_label = ttk.Label(vol, text="8", width=3)
        self.vol_label.pack(side="left")
        ttk.Button(vol, text="적용", command=self.on_volume).pack(side="left")

        app = ttk.LabelFrame(tab, text="앱 관리", padding=8)
        app.pack(fill="x", pady=(8, 0))
        self._buttons(app, [
            ("앱 실행", self.on_launch), ("앱 재시작", self.on_restart),
            ("APK 설치", self.on_install), ("음성 기록 받기", self.on_pull_voice_log),
            ("키오스크 설정 다시 하기", lambda: self._app("kiosk_setup")),
            ("로봇 정보 새로고침", lambda: self._app("refresh_robot")),
        ], columns=2)

        info = ttk.LabelFrame(tab, text="temi 시스템", padding=8)
        info.pack(fill="x", pady=(8, 0))
        self.kiosk_var = tk.StringVar(value="—")
        ttk.Label(info, textvariable=self.kiosk_var, wraplength=560, justify="left").pack(anchor="w")

    def _entry_with_button(self, parent, var, label, send):
        row = ttk.Frame(parent)
        row.pack(fill="x")
        entry = ttk.Entry(row, textvariable=var)
        entry.pack(side="left", fill="x", expand=True)

        def go():
            text = var.get().strip()
            if text:
                send(text)
                var.set("")
        entry.bind("<Return>", lambda _e: go())
        ttk.Button(row, text=label, command=go).pack(side="left", padx=4)

    def _pad_button(self, parent, text, direction, row, col):
        btn = ttk.Button(parent, text=text, style="Pad.TButton", width=4)
        btn.grid(row=row, column=col, padx=4, pady=4)
        btn.bind("<ButtonPress-1>", lambda _e: self._press(direction))
        btn.bind("<ButtonRelease-1>", lambda _e: self._release(direction))

    def _bind_keys(self):
        keymap = {"w": "up", "Up": "up", "s": "down", "Down": "down",
                  "a": "left", "Left": "left", "d": "right", "Right": "right"}

        def typing() -> bool:
            return isinstance(self.root.focus_get(), (tk.Entry, ttk.Entry, ttk.Combobox, ttk.Spinbox))

        def on_press(event):
            if typing():
                return
            if event.keysym in ("space", "Escape"):
                self.on_stop()
            elif event.keysym in keymap:
                self._press(keymap[event.keysym])

        def on_release(event):
            if event.keysym in keymap:
                self._release(keymap[event.keysym])

        self.root.bind_all("<KeyPress>", on_press)
        self.root.bind_all("<KeyRelease>", on_release)
        # 창을 벗어나면 키를 뗀 것으로 본다 (계속 달리지 않도록).
        self.root.bind("<FocusOut>", lambda e: self.held.clear() if e.widget is self.root else None)

    # ----- helpers ---------------------------------------------------------

    def log(self, message: str):
        stamp = datetime.now().strftime("%H:%M:%S")
        self.ui_queue.put(lambda: self._append_log(f"[{stamp}] {message}\n"))

    def _append_log(self, line: str):
        self.log_text.config(state="normal")
        self.log_text.insert("end", line)
        self.log_text.see("end")
        self.log_text.config(state="disabled")

    def _drain_ui_queue(self):
        try:
            while True:
                self.ui_queue.get_nowait()()
        except queue.Empty:
            pass
        self.root.after(50, self._drain_ui_queue)

    def ui(self, fn):
        self.ui_queue.put(fn)

    def _bg(self, fn, *args):
        threading.Thread(target=self._guard, args=(fn, *args), daemon=True).start()

    def _guard(self, fn, *args):
        try:
            fn(*args)
        except subprocess.TimeoutExpired:
            self.log("시간 초과: temi가 응답하지 않습니다.")
        except Exception as exc:  # noqa: BLE001 - GUI는 오류를 기록하고 계속 돈다
            self.log(f"오류: {exc}")

    def _need_device(self) -> bool:
        if self.adb.serial:
            return True
        self.log("먼저 temi에 연결해 주세요.")
        return False

    def _control(self, cmd: str, **extras):
        """로봇 명령과 앱 명령 모두 여기로 보낸다. 끝나면 상태를 바로 새로 읽는다."""
        if not self._need_device():
            return

        def work():
            self.adb.control(cmd, **extras)
            shown = {k: ("••••" if k in ("password",) else v) for k, v in extras.items()}
            detail = " ".join(f"{k}={v}" for k, v in shown.items())
            self.log(f"보냄: {cmd} {detail}".rstrip())
            time.sleep(0.4)
            self._read_status()
        self._bg(work)

    _app = _control  # 읽기 쉽게: 앱 기능 명령

    def _set(self, key: str, value: str):
        if not self._need_device():
            return

        def work():
            self.adb.control("set", key=key, value=value)
            self.log(f"설정 저장: {key} = {'(입력됨)' if key == 'basketDeviceToken' else value}")
            self._read_status()
        self._bg(work)

    def _key(self, keycode: str):
        if self._need_device():
            self._bg(lambda: self.adb.shell(f"input keyevent {keycode}"))

    def _tilt(self, deg: int):
        self.tilt_var.set(deg)
        self.tilt_label.config(text=f"{deg}°")
        self._control("tilt", deg=deg, speed=0.5)

    def _goto(self, location: str):
        if not location:
            self.log("이동할 위치를 골라 주세요.")
            return
        self._control("goto", location=location)

    @staticmethod
    def _last_address() -> str:
        try:
            ip = LAST_IP_FILE.read_text(encoding="utf-8").strip()
        except OSError:
            return ""
        if not ip:
            return ""
        return ip if ":" in ip else f"{ip}:{ADB_PORT}"

    @staticmethod
    def _remember(address: str):
        try:
            LAST_IP_FILE.write_text(address.split(":")[0], encoding="utf-8")
        except OSError:
            pass

    # ----- connection ------------------------------------------------------

    def _auto_connect(self):
        def work():
            for serial in self.adb.devices():
                if self.adb.manufacturer(serial) == "temi":
                    self._connected(serial)
                    return
            address = self.addr_var.get().strip()
            if address:
                self.log(f"지난번 주소 {address}로 연결을 시도합니다...")
                try:
                    ok = self._connect(address, quiet=True)
                except subprocess.TimeoutExpired:
                    ok = False
                if not ok:
                    self.log("지난번 주소로는 연결되지 않았습니다. 'temi 찾기'를 눌러 주세요.")
        self._bg(work)

    def on_connect(self):
        address = self.addr_var.get().strip()
        if not address:
            self.on_scan()
            return
        if ":" not in address:
            address = f"{address}:{ADB_PORT}"
            self.addr_var.set(address)
        self._bg(self._connect, address)

    def _connect(self, address: str, quiet: bool = False) -> bool:
        if not quiet:
            self.log(f"{address}에 연결하는 중...")
        ok, out = self.adb.connect(address)
        if not ok:
            if not quiet:
                self.log(f"연결 실패: {out}")
            return False
        maker = self.adb.manufacturer(address)
        if maker != "temi":
            self.adb.run("disconnect", address, serial=False)
            self.log(f"{address}는 temi가 아닙니다 (제조사: {maker or '알 수 없음'}).")
            return False
        self._connected(address)
        return True

    def _connected(self, serial: str):
        self.adb.serial = serial
        if ":" in serial:
            self._remember(serial)
            self.ui(lambda: self.addr_var.set(serial))
        self.ui(lambda: (self.conn_var.set(f"● 연결됨  {serial}"), self.conn_label.config(foreground="#0a7d2c")))
        self.log(f"temi에 연결되었습니다: {serial}")
        self._bg(self._read_volume)
        self.ui(self._start_polling)

    def on_disconnect(self):
        serial = self.adb.serial
        self.held.clear()
        self.adb.serial = None
        self.mirror_var.set(False)
        self.conn_var.set("연결 안 됨")
        self.conn_label.config(foreground="#888")
        self.status_var.set("")
        self._show_mode(None)
        if serial and ":" in serial:
            self._bg(lambda: self.adb.run("disconnect", serial, serial=False))
        self.log("연결을 끊었습니다.")

    def on_scan(self):
        self._bg(self._scan)

    def _scan(self):
        hosts = scan_hosts()
        self.log(f"Wi-Fi에서 temi를 찾는 중... ({len(hosts)}개 주소 확인, 몇 초 걸립니다)")
        with concurrent.futures.ThreadPoolExecutor(max_workers=256) as pool:
            open_hosts = [h for h, ok in zip(hosts, pool.map(port_open, hosts)) if ok]
        if not open_hosts:
            self.log("ADB(5555)가 열린 기기를 찾지 못했습니다. temi와 노트북이 같은 Wi-Fi인지 확인해 주세요.")
            return
        self.log(f"ADB가 열린 기기: {', '.join(open_hosts)}")
        for host in open_hosts:
            if self._connect(f"{host}:{ADB_PORT}", quiet=True):
                return
        self.log("ADB 기기는 있지만 temi는 아니었습니다.")

    # ----- status ----------------------------------------------------------

    def _start_polling(self):
        if not self.polling:
            self.polling = True
            self._poll_status()

    def _poll_status(self):
        if not self.adb.serial:
            self.polling = False
            return
        self._bg(self._read_status)
        self.root.after(3000, self._poll_status)

    def _read_status(self):
        if not self.status_lock.acquire(blocking=False):
            return
        try:
            st = self.adb.control("status", timeout=6)
        except RuntimeError as exc:
            message = str(exc)
            self.ui(lambda: self.status_var.set(f"상태: {message}"))
            return
        except subprocess.TimeoutExpired:
            self.ui(lambda: self.status_var.set("상태: 응답 없음"))
            return
        finally:
            self.status_lock.release()
        self.ui(lambda: self._apply_status(st))

    def _apply_status(self, st: dict):
        parts = ["로봇 준비됨" if st.get("ready") else "로봇 준비 안 됨"]
        if "battery" in st:
            parts.append(f"배터리 {st['battery']}%" + (" (충전 중)" if st.get("charging") else ""))
        if "x" in st:
            parts.append(f"좌표 ({st['x']:.2f}, {st['y']:.2f})  머리 {st.get('tilt', 0)}°")
        app = st.get("app")
        if not app:
            parts.append("앱 화면이 꺼져 있음 → '시스템 › 앱 실행'")
        self.status_var.set("  ·  ".join(parts))

        locations = st.get("locations") or []
        if locations != self.locations:
            self.locations = locations
            self.loc_combo["values"] = locations
            if self.loc_var.get() not in locations:
                self.loc_var.set("")
        self.loc_hint.config(text=f"저장된 위치 {len(locations)}곳" if locations else
                             ("temi에 저장된 위치가 없습니다." if st.get("ready") else "로봇이 준비되면 위치 목록이 채워집니다."))

        if not app:
            self._show_mode(None)
            return
        self._show_mode(app.get("mode"))
        roam = app.get("roam", {})
        mission = app.get("mission", {})
        roam_text = ROAM_PHASES.get(roam.get("phase"), roam.get("phase", ""))
        detail = [f"순찰: {roam_text} — {roam.get('message', '')}"]
        if roam.get("target"):
            detail.append(f"순찰 목적지: {roam['target']}")
        detail.append(f"배부: {MISSION_PHASES.get(mission.get('phase'), mission.get('phase', ''))} — {mission.get('message', '')}")
        if app.get("adminOpen"):
            detail.append("temi에 관리자 화면이 열려 있습니다 (순찰이 쉬는 중).")
        self.mode_detail.config(text="\n".join(detail))

        self.mission_var.set(
            f"{MISSION_PHASES.get(mission.get('phase'), mission.get('phase'))} · {mission.get('message', '')}\n"
            f"경로: {mission.get('routeName') or '—'}"
            + (f"\n경로 오류: {mission['routeError']}" if mission.get("routeError") else ""))
        self.stops_tree.delete(*self.stops_tree.get_children())
        for stop in mission.get("stops", []):
            self.stops_tree.insert("", "end", values=(
                "▶" if stop.get("current") else "", stop.get("recipient"), stop.get("supply"),
                stop.get("quantity"), stop.get("destination")))

        voice = app.get("voice", {})
        state = "녹음 중" if voice.get("recording") else ("알아듣는 중" if voice.get("transcribing") else "대기")
        lines = [f"{state} · {voice.get('status', '')}"]
        if voice.get("transcript"):
            lines.append(f"들은 말: {voice['transcript']}")
        if voice.get("error"):
            lines.append(f"오류: {voice['error']}")
        self.voice_var.set("\n".join(lines))
        self.answer_var.set(f"답: {voice['answer']}" if voice.get("answer") else "")

        b = app.get("basket", {})
        weight = f"{b['weightGrams']} g" if b.get("weightGrams") is not None else "—"
        self.basket_var.set(
            f"{'연동 켜짐' if b.get('enabled') else '연동 꺼짐'} · 연결 {b.get('connection')} · {b.get('status', '')}\n"
            f"문 {b.get('door')} · 잠금 {b.get('lock')} · 적재 {b.get('load')} · 무게 {weight}"
            + (f"\n{b['message']}" if b.get("message") else ""))

        k = app.get("kiosk", {})
        self.kiosk_var.set(
            f"키오스크 앱으로 선택됨: {'예' if k.get('selected') else '아니오'} · "
            f"키오스크 모드: {'켜짐' if k.get('kioskMode') else '꺼짐'} · "
            f"설정 권한: {'있음' if k.get('settingsPermission') else '없음'}")

        self._apply_settings(app.get("settings", {}))

    def _apply_settings(self, settings: dict):
        for key, var in self.setting_vars.items():
            if key in settings:
                var.set(bool(settings[key]))
        mode = settings.get("voiceActivationMode")
        if mode in VOICE_MODES:
            self.voice_mode_var.set(VOICE_MODES[mode])
        focus = self.root.focus_get()
        if "headAngleDegrees" in settings and not isinstance(focus, ttk.Spinbox):
            self.head_hold_var.set(settings["headAngleDegrees"])
        for key in ("basketBaseUrl", "basketDeviceId"):
            if key in settings and not isinstance(focus, ttk.Entry):
                self.text_settings[key].set(settings[key])
        self.token_hint.config(text="토큰: " + ("설정되어 있음" if settings.get("basketDeviceTokenSet") else "없음")
                               + " (보안상 값은 읽어 오지 않습니다. 바꿀 때만 입력하세요.)")

    def _show_mode(self, mode: str | None):
        name, color = MODES.get(mode or "", ("—", "#c7c7cc"))
        self.mode_badge.config(text=f"  {name}  ", bg=color)
        self.mode_big.config(text=name, bg=color)
        if mode is None:
            self.mode_detail.config(text="")

    # ----- driving ---------------------------------------------------------

    def _press(self, direction: str):
        if not self._need_device() or direction in self.held:
            return
        self.held.add(direction)
        if self.drive_thread is None or not self.drive_thread.is_alive():
            self.drive_thread = threading.Thread(target=self._drive_loop, daemon=True)
            self.drive_thread.start()

    def _release(self, direction: str):
        self.held.discard(direction)

    def _vector(self) -> tuple[float, float]:
        speed = round(float(self.speed_var.get()), 2)
        x = (speed if "up" in self.held else 0) - (speed if "down" in self.held else 0)
        y = (speed if "left" in self.held else 0) - (speed if "right" in self.held else 0)
        return x, y

    def _drive_loop(self):
        """키를 누르고 있는 동안 짧은 주행 명령을 계속 보낸다. 연결이 끊기면 temi가 0.7초 안에 스스로 멈춘다."""
        try:
            while self.held and self.adb.serial:
                started = time.monotonic()
                x, y = self._vector()
                self.adb.control("drive", timeout=3, x=float(x), y=float(y), ms=700)
                time.sleep(max(0.0, 0.3 - (time.monotonic() - started)))
        except Exception as exc:  # noqa: BLE001
            self.log(f"주행 오류: {exc}")
        finally:
            if self.adb.serial:
                try:
                    self.adb.control("stop", timeout=3)
                except Exception:  # noqa: BLE001
                    pass

    def on_stop(self):
        self.held.clear()
        self._control("stop")

    def on_stop_all(self):
        """바퀴 정지 + 배부 긴급 정지 + 순찰 멈춤 + 말 멈춤."""
        self.held.clear()
        if not self._need_device():
            return

        def work():
            for cmd in ("stop", "estop", "roam_halt", "speech_stop"):
                try:
                    self.adb.control(cmd, timeout=4)
                except Exception as exc:  # noqa: BLE001
                    self.log(f"{cmd}: {exc}")
            self.log("전부 정지: 바퀴·배부·순찰·말을 멈췄습니다. 다시 움직이려면 '모드' 탭에서 재개하세요.")
            self._read_status()
        self._bg(work)

    # ----- actions ---------------------------------------------------------

    def on_roam_start(self):
        if not self._need_device():
            return

        def work():
            self.adb.control("roam_on")
            self.adb.control("roam_resume")
            self.log("자율 순찰을 켰습니다. 잠시 아무도 안 쓰면 순찰을 시작합니다.")
            self._read_status()
        self._bg(work)

    def on_basket_unlock(self):
        if not self._need_device():
            return
        password = simpledialog.askstring("바구니 열기", "바구니 비밀번호", show="•", parent=self.root)
        if password:
            self._app("basket_unlock", password=password)

    def _read_volume(self):
        out = self.adb.shell(f"cmd media_session volume --stream {SPEECH_STREAM} --get")
        match = re.search(r"volume is (\d+)", out)
        if match:
            value = int(match.group(1))
            self.ui(lambda: (self.vol_var.set(value), self.vol_label.config(text=str(value))))

    def on_volume(self):
        if not self._need_device():
            return
        level = int(self.vol_var.get())

        def work():
            self.adb.shell(f"cmd media_session volume --stream {SPEECH_STREAM} --set {level}")
            self.log(f"음성 볼륨을 {level}/15로 맞췄습니다.")
        self._bg(work)

    def _launch_app(self):
        self.adb.shell(f"monkey -p {PACKAGE} -c android.intent.category.LAUNCHER 1")

    def on_launch(self):
        if self._need_device():
            self._bg(lambda: (self._launch_app(), self.log("앱을 실행했습니다.")))

    def on_restart(self):
        if not self._need_device():
            return
        if not messagebox.askyesno("앱 재시작", "temi 앱을 강제로 종료하고 다시 실행할까요?\n진행 중인 배달은 멈춥니다."):
            return

        def work():
            self.adb.shell(f"am force-stop {PACKAGE}")
            time.sleep(1)
            self._launch_app()
            self.log("앱을 다시 실행했습니다.")
        self._bg(work)

    def on_install(self):
        if not self._need_device():
            return
        path = filedialog.askopenfilename(
            title="설치할 APK", filetypes=[("Android 앱", "*.apk")],
            initialdir=str(DEFAULT_APK.parent if DEFAULT_APK.parent.exists() else PROJECT_DIR),
            initialfile=DEFAULT_APK.name if DEFAULT_APK.exists() else "")
        if not path:
            return

        def work():
            self.log(f"설치하는 중: {path}")
            code, out = self.adb.run("install", "-r", path, timeout=300)
            if code == 0 and "Success" in out:
                self.log("설치 완료. 앱을 다시 실행합니다.")
                self._launch_app()
            else:
                self.log(f"설치 실패: {out}")
        self._bg(work)

    def on_pull_voice_log(self):
        if not self._need_device():
            return
        target = filedialog.askdirectory(title="음성 기록을 저장할 폴더", initialdir=str(PROJECT_DIR / "artifacts"))
        if not target:
            return
        dest = Path(target) / f"voice-log-{datetime.now():%Y%m%d-%H%M%S}"

        def work():
            self.log("음성 기록을 가져오는 중...")
            code, out = self.adb.run("pull", VOICE_LOG_DIR, str(dest), timeout=600)
            self.log(f"저장했습니다: {dest}" if code == 0 else f"가져오기 실패: {out}")
        self._bg(work)

    # ----- screen mirror ---------------------------------------------------

    def _grab_png(self) -> bytes:
        code, data, err = self.adb.run("exec-out", "screencap -p", timeout=8, binary=True)
        if code != 0 or not data.startswith(b"\x89PNG"):
            raise RuntimeError(f"화면 캡처 실패 {err}".strip())
        return data

    def _show_png(self, data: bytes):
        if Image is None:
            self.log("화면 보기에는 Pillow가 필요합니다: pip install pillow")
            return
        img = Image.open(io.BytesIO(data))
        size = img.size
        img = img.convert("RGB").resize((self.MIRROR_W, self.MIRROR_H), Image.BILINEAR)

        def apply():
            self.screen_size = size
            self.mirror_photo = ImageTk.PhotoImage(img)
            self.canvas.delete("all")
            self.canvas.create_image(0, 0, anchor="nw", image=self.mirror_photo)
        self.ui(apply)

    def _capture_once(self):
        if self._need_device():
            self._show_png(self._grab_png())

    def on_mirror_toggle(self):
        if self.mirror_var.get() and not self.mirror_running:
            if not self._need_device():
                self.mirror_var.set(False)
                return
            self.mirror_running = True
            threading.Thread(target=self._mirror_loop, daemon=True).start()

    def _mirror_loop(self):
        try:
            while self.mirror_var.get() and self.adb.serial:
                started = time.monotonic()
                try:
                    self._show_png(self._grab_png())
                except Exception as exc:  # noqa: BLE001
                    self.log(f"화면 보기 오류: {exc}")
                    time.sleep(2)
                time.sleep(max(0.0, 0.8 - (time.monotonic() - started)))
        finally:
            self.mirror_running = False

    def on_mirror_click(self, event):
        if not self._need_device():
            return
        sw, sh = self.screen_size
        x = int(event.x * sw / self.MIRROR_W)
        y = int(event.y * sh / self.MIRROR_H)
        self._bg(lambda: (self.adb.shell(f"input tap {x} {y}"), self.log(f"탭 ({x}, {y})")))
        if not self.mirror_var.get():
            self.root.after(700, lambda: self._bg(self._capture_once))

    def on_save_screenshot(self):
        if not self._need_device():
            return
        path = filedialog.asksaveasfilename(
            title="스크린샷 저장", defaultextension=".png", filetypes=[("PNG", "*.png")],
            initialfile=f"temi-{datetime.now():%Y%m%d-%H%M%S}.png")
        if path:
            self._bg(lambda: (Path(path).write_bytes(self._grab_png()), self.log(f"저장했습니다: {path}")))

    def close(self):
        self.held.clear()
        self.mirror_var.set(False)
        if self.adb.serial:
            try:
                self.adb.control("stop", timeout=3)
            except Exception:  # noqa: BLE001
                pass
        self.root.destroy()


def main():
    adb_path = find_adb()
    root = tk.Tk()
    if not adb_path:
        root.withdraw()
        messagebox.showerror("temi 조종기", "adb를 찾지 못했습니다.\n"
                             "Android SDK platform-tools를 설치하거나 ADB 환경 변수에 adb.exe 경로를 넣어 주세요.")
        sys.exit(1)
    app = TemiControlApp(root, Adb(adb_path))
    root.protocol("WM_DELETE_WINDOW", app.close)
    root.mainloop()


if __name__ == "__main__":
    main()
