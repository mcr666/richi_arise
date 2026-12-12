#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""riichi_arise 内网端口（RichiNet）读取客户端，仅依赖 Python 标准库。

服务端：游戏内管理员执行 /richi net start [端口]（默认 127.0.0.1:45678）。
协议：TCP + NDJSON，每行一个 JSON，字段 type 区分；
      定义见 src/main/java/mcr/riichi_arise/net/RichiNetProtocol.java。

示例：
    python richinet_reader.py                           # 列出牌桌，交互订阅
    python richinet_reader.py --auto                    # 自动订阅第一张桌并持续显示
    python richinet_reader.py --table 100,64,-8 --once  # 读一帧快照后退出
    python richinet_reader.py --json                    # 机器可读：原样输出 JSON 流

注意：默认订阅 hide_others=false，服务端会下发全部四家手牌（内部工具视角）；
      加 --hide-others 则他家手牌显示为 "?"。
"""

import argparse
import json
import queue
import socket
import sys
import threading
import time
import unicodedata

DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 45678

PHASE_NAMES = {0: "等候", 1: "对局中", 2: "已结束"}
GAME_NAMES = {0: "一局", 1: "东风战", 2: "半庄战"}
ROUND_WINDS = {0: "東", 1: "南"}
SEAT_WINDS = ("東", "南", "西", "北")

HELP_TEXT = "命令: l=列出牌桌  s <x,y,z>=订阅  u =退订当前桌  h=帮助  q=退出"


# ----------------------------------------------------------------------
# 协议客户端
# ----------------------------------------------------------------------
class RichiClient:
    """一个 RichiNet 会话：hello 握手后即可收发 NDJSON 消息。"""

    def __init__(self, host, port, timeout=5.0):
        self.host = host
        self.port = port
        self.timeout = timeout
        self.sock = None
        self.closed = False
        # 收到的消息（已解析为 dict）由读线程投递，主线程消费
        self.messages = queue.Queue()

    def connect(self):
        self.sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
        self.sock.settimeout(None)  # 之后由读线程阻塞等待
        threading.Thread(target=self._read_loop, name="richinet-reader", daemon=True).start()
        self._start_ping()

    def send(self, obj):
        if self.closed or self.sock is None:
            return
        data = json.dumps(obj, ensure_ascii=False, separators=(",", ":")) + "\n"
        try:
            self.sock.sendall(data.encode("utf-8"))
        except OSError:
            self.closed = True

    def close(self):
        if self.closed:
            return
        self.send({"type": "quit"})  # 通知服务端离开牌局并断开
        self.closed = True
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.sock.close()
        except OSError:
            pass

    # ---- 内部线程 ----

    def _read_loop(self):
        buf = b""
        try:
            while not self.closed:
                chunk = self.sock.recv(65536)
                if not chunk:
                    break
                buf += chunk
                while b"\n" in buf:
                    line, buf = buf.split(b"\n", 1)
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        self.messages.put(json.loads(line.decode("utf-8")))
                    except (json.JSONDecodeError, UnicodeDecodeError):
                        continue
        except OSError:
            pass
        finally:
            self.closed = True
            self.messages.put({"type": "__closed__"})

    def _start_ping(self):
        def loop():
            while not self.closed:
                time.sleep(20)
                if self.closed:
                    return
                self.send({"type": "ping"})

        threading.Thread(target=loop, name="richinet-ping", daemon=True).start()


# ----------------------------------------------------------------------
# 文本渲染工具
# ----------------------------------------------------------------------
def disp_width(text):
    """按终端显示宽度计算（CJK 全角字符占 2 列）。"""
    return sum(2 if unicodedata.east_asian_width(ch) in "WF" else 1 for ch in text)


def pad(text, width):
    return text + " " * max(0, width - disp_width(text))


def format_codes(codes):
    """牌面代码列表 → 记法字符串（同花色连续段合并，如 12345m123p456s11z）。

    代码映射：0m..9m=0..9，0p..9p=10..19，0s..9s=20..29，1z..7z=30..36（0 = 红五，-1 = 未知牌）。
    """
    parts = []
    digits = ""
    last_suit = None
    for code in codes:
        if code < 0:  # 未知牌占位
            if digits:
                parts.append(digits + last_suit)
                digits, last_suit = "", None
            parts.append("?")
            continue
        if code < 10:
            suit = "m"
        elif code < 20:
            suit = "p"
        elif code < 30:
            suit = "s"
        else:
            suit = "z"
        digit = str(code - 29 if suit == "z" else code % 10)
        if last_suit is not None and suit != last_suit and digits:
            parts.append(digits + last_suit)
            digits = ""
        last_suit = suit
        digits += digit
    if digits:
        parts.append(digits + (last_suit or ""))
    return "".join(parts)


def round_label(snapshot):
    wind = ROUND_WINDS.get(snapshot.get("round_wind"), "?")
    return "%s%d局%d本场" % (wind, snapshot.get("round", 1), snapshot.get("honba", 0))


def render_table_list(msg):
    tables = msg.get("tables") or []
    if not tables:
        return "可用牌桌 0 张（先在游戏里放置/开启牌桌）"
    lines = ["可用牌桌 %d 张：" % len(tables)]
    for table in tables:
        names = [name or "-" for name in (table.get("players") or [])]
        lines.append(
            "  %s%s%s%s  %s"
            % (
                pad(table.get("table", "?"), 16),
                pad(GAME_NAMES.get(table.get("game_type"), "?"), 7),
                pad(PHASE_NAMES.get(table.get("phase"), "?"), 7),
                "明牌" if table.get("open_hand") else "暗牌",
                " | ".join(names),
            )
        )
    return "\n".join(lines)


def render_snapshot(msg):
    players = msg.get("players") or []
    hands = msg.get("hands") or []
    melds = msg.get("melds") or []
    points = msg.get("points") or []
    exposed = msg.get("hands_exposed") or []
    ai_seats = msg.get("ai_seat") or []
    rivers = msg.get("rivers") or []
    turn = msg.get("turn_seat", -1)
    sticks = msg.get("riichi_sticks") or []

    out = [
        "── 牌桌 %s ─────────────────────────" % msg.get("table", "?"),
        "%s · %s · %s · 宝牌指示 %s (%d/5) · 供托 %d"
        % (
            round_label(msg),
            PHASE_NAMES.get(msg.get("phase"), "?"),
            GAME_NAMES.get(msg.get("game_type"), "?"),
            msg.get("dora_wall") or "-",
            msg.get("revealed_indicators", 0),
            sum(sticks),
        ),
    ]
    if msg.get("banner"):
        out.append("公告: %s" % msg["banner"])

    out.append(
        "   "
        + pad("座", 4)
        + pad("玩家", 16)
        + pad("点数", 8)
        + pad("副露", 12)
        + "手牌"
    )
    for seat in range(4):
        name = players[seat] if seat < len(players) and players[seat] else "空位"
        if seat < len(ai_seats) and ai_seats[seat]:
            name += "(AI)"
        hand = hands[seat] if seat < len(hands) else ""
        hand = hand or ""
        if seat < len(exposed) and exposed[seat]:
            hand = "[明]" + hand
        meld = melds[seat] if seat < len(melds) and melds[seat] else "-"
        point = points[seat] if seat < len(points) else 0
        mark = ">" if seat == turn else " "
        out.append(
            "%s  %s%s%s%s%s"
            % (
                mark,
                pad(SEAT_WINDS[seat] + str(seat), 4),
                pad(name, 16),
                pad(str(point), 8),
                pad(meld, 12),
                hand,
            )
        )

    river_parts = [
        "%s%d:%s" % (SEAT_WINDS[seat], seat, rivers[seat])
        for seat in range(4)
        if seat < len(rivers) and rivers[seat]
    ]
    if river_parts:
        out.append("河 " + "  ".join(river_parts))
    if 0 <= turn < 4:
        who = players[turn] if turn < len(players) and players[turn] else "?"
        out.append("当前回合: %s%d %s" % (SEAT_WINDS[turn], turn, who))
    return "\n".join(out)


def render_your_turn(msg):
    return "[轮到你] %s %s家 · 立直:%s\n  手牌: %s\n  可选: %s" % (
        msg.get("table", "?"),
        msg.get("wind", "?"),
        "是" if msg.get("riichi") else "否",
        format_codes(msg.get("hand") or []),
        " / ".join(msg.get("options") or []) or "-",
    )


def render_claim_options(msg):
    return "[鸣牌机会] %s · 打牌者座位 %s\n  可选: %s" % (
        msg.get("table", "?"),
        msg.get("discarder", "?"),
        " / ".join(msg.get("options") or []) or "-",
    )


def render_riichi_pick(msg):
    return "[立直选牌] %s\n  手牌: %s\n  （随后发送 discard 指定打出哪张）" % (
        msg.get("table", "?"),
        format_codes(msg.get("hand") or []),
    )


# ----------------------------------------------------------------------
# 主流程
# ----------------------------------------------------------------------
def wait_message(client, types, timeout):
    """在指定时间内等待某类消息（期间其它消息丢弃）。"""
    deadline = time.time() + timeout
    while True:
        remaining = deadline - time.time()
        if remaining <= 0:
            return None
        try:
            msg = client.messages.get(timeout=remaining)
        except queue.Empty:
            return None
        if msg.get("type") in types:
            return msg


def emit_json(msg):
    print(json.dumps(msg, ensure_ascii=False, separators=(",", ":")), flush=True)


def start_stdin_reader():
    """交互命令线程：从标准输入读一行，投递到队列。"""
    commands = queue.Queue()

    def loop():
        try:
            for line in sys.stdin:
                commands.put(line.strip())
        except Exception:
            pass

    threading.Thread(target=loop, name="richinet-stdin", daemon=True).start()
    return commands


def subscribe(client, table, hide_others):
    client.send({"type": "subscribe", "table": table, "hide_others": hide_others})


def run(args):
    client = RichiClient(args.host, args.port, timeout=args.timeout)
    try:
        client.connect()
    except OSError as exc:
        print("连接 %s:%d 失败: %s" % (args.host, args.port, exc), file=sys.stderr)
        print("请确认服务端已执行 /richi net start（并检查端口/token）", file=sys.stderr)
        return 2

    # ---- 握手 ----
    hello = {"type": "hello", "name": args.name}
    if args.token:
        hello["token"] = args.token
    client.send(hello)
    welcome = wait_message(client, ("welcome", "error", "__closed__"), args.timeout)
    if welcome is None or welcome.get("type") != "welcome":
        if welcome and welcome.get("type") == "error":
            print("[error] %s" % welcome.get("msg"), file=sys.stderr)
        else:
            print("握手失败（服务端可能要求 token，或端口未开启）", file=sys.stderr)
        client.close()
        return 2
    if args.json:
        emit_json(welcome)
    else:
        print(
            "已连接 %s:%d · %s v%s · uuid=%s"
            % (
                args.host,
                args.port,
                welcome.get("server", "?"),
                welcome.get("version", "?"),
                welcome.get("uuid", "?"),
            )
        )

    # ---- 订阅 / 列表 ----
    subscribed = None
    if args.table:
        subscribe(client, args.table, args.hide_others)
        subscribed = args.table
    client.send({"type": "list_tables"})

    if not args.json and sys.stdin.isatty() and not args.once:
        print(HELP_TEXT)

    commands = None if args.once else start_stdin_reader()
    last_snapshot_sig = None
    auto_done = False
    once_deadline = time.time() + args.timeout if args.once else None

    try:
        while True:
            if client.closed and client.messages.empty():
                print("（连接已断开）")
                break

            # ---- 收消息 ----
            try:
                msg = client.messages.get(timeout=0.2)
            except queue.Empty:
                msg = None
            if msg is not None:
                kind = msg.get("type")
                if kind == "__closed__":
                    print("（连接已断开）")
                    break
                if args.json:
                    emit_json(msg)
                elif kind == "tables":
                    print(render_table_list(msg))
                elif kind == "snapshot":
                    sig = json.dumps(msg, sort_keys=True, ensure_ascii=False)
                    if sig != last_snapshot_sig:
                        last_snapshot_sig = sig
                        print(render_snapshot(msg))
                elif kind == "your_turn":
                    print(render_your_turn(msg))
                elif kind == "claim_options":
                    print(render_claim_options(msg))
                elif kind == "riichi_pick":
                    print(render_riichi_pick(msg))
                elif kind == "ack":
                    print("[ack] %s %s" % ("成功" if msg.get("ok") else "失败", msg.get("msg") or ""))
                elif kind == "error":
                    print("[error] %s" % msg.get("msg"))
                elif kind == "pong":
                    pass
                else:
                    print("[%s] %s" % (kind, json.dumps(msg, ensure_ascii=False)))

                # 牌桌列表到达后按需自动订阅（两种输出模式一致）
                if kind == "tables":
                    if args.auto and not auto_done:
                        tables = msg.get("tables") or []
                        if tables:
                            auto_done = True
                            subscribed = tables[0]["table"]
                            subscribe(client, subscribed, args.hide_others)
                            if not args.json:
                                print("已自动订阅牌桌 %s" % subscribed)

                # 单次模式：拿到快照即完成；未指定牌桌时列完牌桌即退出
                if args.once:
                    if kind == "snapshot" and subscribed:
                        return 0
                    if kind == "tables" and not subscribed:
                        return 0
                    if kind == "error" and last_snapshot_sig is None:
                        return 1

            # ---- 单次模式超时 ----
            if once_deadline is not None and time.time() > once_deadline:
                if subscribed:
                    print("等待牌桌 %s 的快照超时" % subscribed, file=sys.stderr)
                return 1

            # ---- 交互命令 ----
            if commands is not None:
                try:
                    line = commands.get_nowait()
                except queue.Empty:
                    line = None
                if line is not None:
                    parts = line.split(None, 1)
                    head = parts[0].lower() if parts else ""
                    if head in ("q", "quit", "exit"):
                        break
                    elif head in ("l", "list", "ls"):
                        client.send({"type": "list_tables"})
                    elif head in ("h", "help", "?"):
                        print(HELP_TEXT)
                    elif head in ("s", "sub", "subscribe"):
                        if len(parts) < 2:
                            print("用法: s <x,y,z>（牌桌坐标键，可由 l 查看）")
                        else:
                            subscribed = parts[1].strip()
                            subscribe(client, subscribed, args.hide_others)
                            print("已订阅 %s" % subscribed)
                    elif head in ("u", "unsub", "unsubscribe"):
                        if subscribed:
                            client.send({"type": "unsubscribe", "table": subscribed})
                            print("已退订 %s" % subscribed)
                            subscribed = None
                        else:
                            print("当前没有订阅的牌桌")
                    elif line:
                        print("未知命令，输入 h 查看帮助")
    except KeyboardInterrupt:
        print()
    finally:
        client.close()
    return 0


def parse_args(argv):
    parser = argparse.ArgumentParser(
        description="riichi_arise 内网端口（RichiNet）读取客户端",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter,
    )
    parser.add_argument("--host", default=DEFAULT_HOST, help="服务端地址")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help="服务端端口")
    parser.add_argument("--token", default="", help="访问 token（服务端 /richi net token 设置）")
    parser.add_argument("--name", default="观察者", help="hello 时上报的显示名")
    parser.add_argument("--table", help="启动即订阅的牌桌键，如 100,64,-8")
    parser.add_argument("--auto", action="store_true", help="自动订阅列表里的第一张牌桌")
    parser.add_argument("--hide-others", action="store_true", help="隐藏他家手牌（显示为 ?）")
    parser.add_argument("--once", action="store_true", help="读取一次后退出（脚本/管道用）")
    parser.add_argument("--json", action="store_true", help="原样输出 JSON 消息流（机器可读）")
    parser.add_argument("--timeout", type=float, default=5.0, help="连接/等待消息超时（秒）")
    return parser.parse_args(argv)


def main(argv=None):
    return run(parse_args(argv))


if __name__ == "__main__":
    sys.exit(main())
