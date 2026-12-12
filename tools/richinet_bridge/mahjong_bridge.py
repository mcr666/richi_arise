#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""雀魂牌局 → riichi_arise 风盘牌桌 简易桥接器（仅依赖 Python 标准库）。

链路：
    [雀魂客户端/注入脚本] --WebSocket(12121)--> 本桥 --TCP NDJSON--> 游戏内 /richi net 端口

本桥做的事，对应 mod 内 RichiNetProtocol.C_MIRROR（镜面接入）：
  1. 解析雀魂 liqi protobuf 动作（Actions: 摸牌/打牌/吃碰杠/立直/和牌/流局 等），
     维护"全视角"牌局状态（四家手牌/牌河/副露/立直/点数）。
  2. 把状态换算成 mod 的牌面记法（123m123p456s11z / 红五 0m0p0s），
     通过 mirror 消息整体投影到牌桌（手牌/牌河/副露/拔北/立直），并让牌桌自己走完摸打。
  3. 牌桌侧的 mirror_turn / mirror_claim 可用于回读牌桌进度（--verbose）。

用法：
    # 1) 游戏内：/richi net start 45678
    # 2) 牌桌上摆一盘 AI 对局（或让桥自动 join 并接管 AI 座位）
    python mahjong_bridge.py --table 100,64,-8 --mirror-seat east

    # 牌谱文件回放（无需雀魂，调试桥与牌桌用）：
    python mahjong_bridge.py --table 100,64,-8 --file paipu.json --speed 1.0

    # 雀魂实时：先用 --dump 把 ws 消息存成 jsonl，再用 --file 回放
    python mahjong_bridge.py --dump ws.jsonl --listen 12121

数据源（任选其一）：
    --file PATH     雀魂牌谱/消息 jsonl（每行一条 {"method":..., "data":...} 或 action 数组）
    --listen PORT   本地 WebSocket 端口，等待雀魂注入脚本推送消息（默认 12121，同 mahjong-helper）

雀魂消息格式（mahjong-helper 同源）：
    notifyGame / actionPrototype 等：{"method": "...ActionPrototype", "data": {"name": "ActionDealTile", "data": <bytes>}}
    data 为 liqi protobuf 编码（base64 或 hex），本桥用内置的极简 parser 解出 action 里的 name 与关键字段。
"""

import argparse
import base64
import binascii
import hashlib
import json
import socket
import struct
import sys
import threading
import time
import queue

# ======================================================================
# 牌面工具：雀魂 tile 字符串 ↔ mod 牌码
# ======================================================================
SUITS = "mpsz"
# mod 牌码：0-9 = 1m..9m（0 = 红五万），10-19 = 1p..9p（10 = 红五饼），
#           20-29 = 1s..9s（20 = 红五索），30-36 = 1z..7z；红五用 0/10/20 表示。
UNKNOWN = -1


def tile_to_code(tile):
    """'5m' / '0m'(红五) / '1z' → mod 牌码；未知牌/占位 → UNKNOWN。"""
    if not tile or tile == "?":
        return UNKNOWN
    tile = tile.strip().lower()
    if len(tile) != 2:
        return UNKNOWN
    num, suit = tile[0], tile[1]
    if not num.isdigit() or suit not in SUITS:
        return UNKNOWN
    n = int(num)
    if suit == "z":
        return 30 + n - 1 if 1 <= n <= 7 else UNKNOWN
    base = SUITS.index(suit) * 10
    if n == 0:
        return base  # 红五
    return base + n


def code_to_tile(code):
    if code < 0:
        return "?"
    if code >= 30:
        return "%dz" % (code - 29)
    suit = SUITS[code // 10]
    n = code % 10
    return ("0" if n == 0 else str(n)) + suit


def codes_to_notation(codes):
    """牌码列表 → mod 记法（同花色连续段）。"""
    out = []
    digits = ""
    last = None
    for code in codes:
        if code < 0:
            if digits:
                out.append(digits + last)
                digits, last = "", None
            continue
        if code >= 30:
            suit, digit = "z", str(code - 29)
        else:
            suit, digit = SUITS[code // 10], str(code % 10)
        if last is not None and suit != last and digits:
            out.append(digits + last)
            digits = ""
        last = suit
        digits += digit
    if digits:
        out.append(digits + (last or ""))
    return "".join(out)


def notation_to_codes(text):
    """mod 记法 → 牌码列表（如 '123m0p' → [1,2,3,10]）。"""
    codes = []
    digits = ""
    for ch in text or "":
        if ch.isdigit():
            digits += ch
        elif ch in SUITS:
            base = SUITS.index(ch) * 10
            for d in digits:
                n = int(d)
                codes.append(base + (n if ch != "z" else n + 29))
            digits = ""
    return codes


def sort_key(code):
    if code < 0:
        return 999
    base = {0: 5, 10: 15, 20: 25}.get(code, code)
    return base


def sorted_hand(codes):
    return sorted(codes, key=sort_key)


# ======================================================================
# liqi protobuf 极简解析
# ======================================================================
def read_varint(buf, i):
    val = 0
    shift = 0
    while i < len(buf):
        b = buf[i]
        i += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            break
        shift += 7
    return val, i


def pb_decode(buf):
    """解码一个 protobuf message → {field_no: [value...]}（string/bytes 保留为 bytes）。"""
    out = {}
    i = 0
    while i < len(buf):
        key, i = read_varint(buf, i)
        field, wire = key >> 3, key & 7
        if wire == 0:
            val, i = read_varint(buf, i)
        elif wire == 2:
            ln, i = read_varint(buf, i)
            val = buf[i:i + ln]
            i += ln
        elif wire == 5:
            val = buf[i:i + 4]
            i += 4
        elif wire == 1:
            val = buf[i:i + 8]
            i += 8
        else:
            break
        out.setdefault(field, []).append(val)
    return out


def pb_str(v):
    if isinstance(v, bytes):
        try:
            return v.decode("utf-8")
        except UnicodeDecodeError:
            return ""
    return str(v)


def pb_actions(buf):
    """GameRestore/ActionPrototype：递归收集所有 "Action*" 名字及其子消息 bytes。"""
    acts = []
    stack = [buf]
    while stack:
        cur = stack.pop()
        try:
            msg = pb_decode(cur)
        except Exception:
            continue
        for field, values in msg.items():
            for v in values:
                if not isinstance(v, bytes):
                    continue
                txt = pb_str(v)
                if txt.startswith("Action") and len(txt) < 40:
                    acts.append(txt)
                elif txt.startswith("Action") and len(txt) >= 40:
                    pass
                # 子消息：可打印短文本 + 含 0x0A 的二进制都继续下钻
                if b"\x0a" in v or (len(v) > 2 and v[0] in (0x0A, 0x12, 0x1A, 0x22, 0x2A)):
                    stack.append(v)
    return acts


# ======================================================================
# MsMcode (MajsoulMax) JSON 适配：tile 整数编码 → 牌名
# ======================================================================
# 雀魂 liqi 4.x：牌 id 0-8=1m..9m，9-17=1p..9p，18-26=1s..9s，
# 27-33=1z..7z，34/35/36=红五(0m/0p/0s)；tile 字段为逗号分隔整数串。
MS_TILE_NAMES = (
    ["%dm" % (i + 1) for i in range(9)]
    + ["%dp" % (i + 1) for i in range(9)]
    + ["%ds" % (i + 1) for i in range(9)]
    + ["%dz" % (i + 1) for i in range(7)]
    + ["0m", "0p", "0s"]
)


def ms_tile_name(v):
    try:
        i = int(v)
    except (TypeError, ValueError):
        return None
    return MS_TILE_NAMES[i] if 0 <= i < len(MS_TILE_NAMES) else None


def ms_tiles(v):
    """逗号分隔整数串（或 list）→ 牌名列表。"""
    if v is None or v == "":
        return []
    if isinstance(v, list):
        return [ms_tile_name(x) for x in v if ms_tile_name(x)]
    return [ms_tile_name(x) for x in str(v).split(",") if ms_tile_name(x)]


def ms_tile_one(v):
    """单个 tile 字段（"12" 或 "12,3" 取首张）→ 牌名。"""
    names = ms_tiles(v)
    return names[0] if names else None


def normalize_ms_action(name, data):
    """把 MsMcode 解出的 Action* dict 规范化为桥内部格式（tile 名、字段名对齐）。"""
    out = dict(data)
    for key in ("tiles", "doras", "hand", "ming", "hu_tile"):
        if key in out:
            out[key] = ms_tiles(out[key])
    if "tile" in out:
        t = ms_tile_one(out["tile"])
        if t:
            out["tile"] = t
        else:
            out.pop("tile")
    if "froms" in out:
        out["froms"] = [int(x) for x in str(out["froms"]).split(",") if str(x).isdigit()] \
            if not isinstance(out["froms"], list) else [int(x) for x in out["froms"]]
    if "is_liqi" in out:
        out["is_riichi"] = out.pop("is_liqi")
    for key in ("scores", "delta_scores", "old_scores"):
        if key in out and not isinstance(out[key], list):
            out[key] = [int(x) for x in str(out[key]).split(",") if x.strip()]
    if name == "ActionAnGangAddGang":
        # 雀魂 type：2=暗杠 3=加杠
        kong = out.get("type")
        out["type"] = "kakan" if kong == 3 else "ankan"
    if name == "ActionHule":
        # delta_scores 每家一项；hules[].hand/ming/hu_tile 为逗号串 → 牌名列表
        for w in out.get("hules") or []:
            for key in ("hand", "ming", "hu_tile"):
                if key in w:
                    w[key] = ms_tiles(w[key])
        for key in ("scores", "delta_scores", "old_scores"):
            if key in out and not isinstance(out[key], list):
                out[key] = [int(x) for x in str(out[key]).split(",") if x.strip()]
    if name == "ActionNoTile":
        # scores 为 NoTileScoreInfo 列表（seat/old_scores/delta_scores）→ 合成点数数组
        pts = {}
        for item in data.get("scores") or []:
            s = item.get("seat")
            if isinstance(s, int):
                pts[s] = int(item.get("old_scores", 0)) + int(item.get("delta_scores", 0))
        if pts:
            out["scores"] = [pts.get(i, 25000) for i in range(4)]
        out.pop("players", None)
    if name == "ActionNewRound":
        # tiles 顶部循环已转牌名列表（庄家起每人 13 张顺排）；假 md5 无关可去
        out.pop("md5", None)
    return out


def ms_helper_kind(data):
    """识别 MajsoulMax helper 插件发来的 JSON（动作无名字，按字段特征判定）。返回 (kind, name)。"""
    if not isinstance(data, dict):
        return None, None
    if "sync_game_actions" in data:
        return "sync", None
    if "players" in data and "seat_list" in data:
        return "names", None
    if "ready_id_list" in data and "players" not in data:
        return "ignore", None
    if "liujumanguan" in data or "hules_history" in data or (
            "players" in data and "scores" in data and "gameend" in data):
        return "action", "ActionNoTile"
    if "hules" in data:
        return "action", "ActionHule"
    if "froms" in data and "tiles" in data:
        return "action", "ActionChiPengGang"
    if "tiles" in data and "type" in data and "seat" in data:
        return "action", "ActionAnGangAddGang"
    if "moqie" in data and "tile" not in data and "seat" in data:
        return "action", "ActionBaBei"
    if "ju" in data and "chang" in data and "tiles" in data:
        return "action", "ActionNewRound"
    if "tile" in data and "seat" in data:
        # DiscardTile 独有 doodle/is_wliqi/revealed/is_liqi；DealTile 独有 tile_index
        if "tile_index" in data:
            return "action", "ActionDealTile"
        if "doodle" in data or "is_wliqi" in data or "is_liqi" in data or "revealed" in data:
            return "action", "ActionDiscardTile"
        return "action", "ActionDiscardTile"
    return "ignore", None


def handle_ms_message(table, bridge, msg, dump=None):
    """处理 MajsoulMax 发来的一条 JSON：兼容 richi 插件格式（带 kind）与 helper 插件格式（字段特征）。"""
    if not isinstance(msg, dict):
        return
    if "kind" in msg:
        kind, name = msg.get("kind"), None
        payload = msg
        if kind == "action":
            name = msg.get("name") or ""
            if not name.startswith("Action"):
                return
        elif kind == "names":
            for p in msg.get("players") or []:
                s = p.get("seat")
                nick = p.get("nickname")
                if isinstance(s, int) and 0 <= s < 4 and nick:
                    table.seat_names[s] = nick
            bridge.advance()
            return
    else:
        # helper 插件格式：动作字段直发（无名字）；syncGame 已解码 actions；authGame 带玩家列表
        kind, name = ms_helper_kind(msg)
        if kind == "sync":
            payload = {"actions": msg["sync_game_actions"]}
        elif kind == "names":
            seat_list = msg.get("seat_list") or []
            players = []
            for i, p in enumerate(msg.get("players") or []):
                seat = seat_list[i] if i < len(seat_list) else i
                nick = p.get("nickname")
                if isinstance(seat, int) and 0 <= seat < 4 and nick:
                    table.seat_names[seat] = nick
                players.append(p)
            bridge.advance()
            return
        elif kind == "action":
            payload = {"actions": [{"name": name, "data": msg}]}
        else:
            return
    if kind == "sync":
        # 重进对局：回放 GameRestore.actions（已解码）
        for item in payload.get("actions") or []:
            name = item.get("name") or ""
            if not name.startswith("Action"):
                continue
            data = normalize_ms_action(name, item.get("data") or {})
            apply_action(table, name, data)
        bridge.advance()
    elif kind == "action":
        data = normalize_ms_action(name, payload.get("data") or msg)
        apply_action(table, name, data)
        bridge.advance()



# ======================================================================
# 牌局状态（全视角，与雀魂 server 视角一致）
# ======================================================================
class Table:
    """某张牌桌的全视角对局状态。seat 0..3 = 东/南/西/北（雀魂的座次编号）。"""

    def __init__(self):
        self.seats = [None] * 4
        self.hands = [dict() for _ in range(4)]  # 牌名 → 数量（暗牌，含摸到的）
        self.drawn = [None] * 4  # 刚摸的牌名（雀魂 ActionDealTile.tile）
        self.rivers = [[] for _ in range(4)]
        self.melds = [[] for _ in range(4)]  # [(type, tiles, from_seat)]
        self.riichi = [False] * 4
        self.kita = [0] * 4
        self.points = [25000] * 4
        self.turn = -1
        self.started = False
        # 只留 DiscardTile（桥按巡投影，其余动作只改状态）；all_actions 保留全量供监听模式落盘
        self.all_actions = []
        self.actions = []
        # 与 actions 等长：该动作执行"之前"的最近一次摸牌（牌名或 None），桥据此填 mirror.draw
        self.drawn_snapshot = []
        # 与 actions 等长：该巡打出后本席的 river/melds/hand/kita/riichi（桥逐条投影用）
        self.snapshots = []
        self._last_draw = None
        self._last_draw_seat = -1
        # 本场次数（ActionNewRound 递增）：桥据此判断换局并重置投影进度
        self.round_index = 0
        # 局终展示：0=立牌 1=推倒 2=盖牌（和牌/流局后由牌桌渲染）
        self.ended = False
        self.hands_exposed = [0] * 4
        # 局终手牌展示（推倒/盖牌时用手牌字符串，缺省取当前手牌）
        self.hand_display = [None] * 4
        # 立直宣言牌在本家牌河中的下标（-1 = 未立直；牌桌据此把该张横摆）
        self.riichi_river_idx = [-1] * 4
        # 局目/本场/供托/宝牌指示（ActionNewRound：ju/chang/ben/liqibang/doras）
        self.round_no = None
        self.round_wind = None
        self.honba = 0
        self.carried_sticks = 0
        self.dora_indicators = []
        # 座位 → 雀魂玩家昵称（由 ActionNewRound 的 nicknames/players 解析）
        self.seat_names = [None] * 4

    # ---- 手牌改动用牌名计数表，输出时展开成牌码列表 ----
    def hand_codes(self, seat):
        codes = []
        for tile, n in self.hands[seat].items():
            code = tile_to_code(tile)
            if code < 0:
                continue
            codes.extend([code] * n)
        return sorted_hand(codes)

    def add_tile(self, seat, tile):
        self.hands[seat][tile] = self.hands[seat].get(tile, 0) + 1

    def remove_tile(self, seat, tile, count=1):
        n = self.hands[seat].get(tile, 0)
        if n <= count:
            self.hands[seat].pop(tile, None)
        else:
            self.hands[seat][tile] = n - count

    def meld_notation(self, seat):
        parts = []
        for kind, tiles, frm in self.melds[seat]:
            suffix = "!" if kind == "kakan" else ""
            parts.append("%d:%s%s" % (frm, codes_to_notation([tile_to_code(t) for t in tiles]), suffix))
        return ";".join(parts)

    def plain_melds(self, seat):
        """副露（不带来源席前缀）：供 mirror 直接替换该席副露。"""
        parts = []
        for kind, tiles, _frm in self.melds[seat]:
            suffix = "!" if kind == "kakan" else ""
            parts.append(codes_to_notation([tile_to_code(t) for t in tiles]) + suffix)
        return ";".join(parts)

    def river_notation(self, seat):
        return codes_to_notation([tile_to_code(t) for t in self.rivers[seat]])


# ======================================================================
# 雀魂 action → Table
# ======================================================================
def apply_action(table, name, data):
    """按雀魂 Action* 名字更新状态；返回受影响的座位或 None。"""
    # 记录全量动作（监听模式 dump 用）
    table.all_actions.append((name, data))
    if name == "ActionDiscardTile":
        # 动作流只留打牌：桥按"巡"投影，摸牌/鸣牌/杠只改状态
        table.drawn_snapshot.append(table._last_draw)
        table.actions.append((name, data))
        table._last_draw = None
    if name == "ActionNewRound":
        table.started = True
        table.round_index += 1
        table.all_actions = [(name, data)]
        table.actions = []
        table.drawn_snapshot = []
        table.snapshots = []
        table._last_draw = None
        table.ended = False
        table.hands_exposed = [0] * 4
        table.hand_display = [None] * 4
        table.riichi_river_idx = [-1] * 4
        dealer = data.get("dealer") or 0
        table.turn = dealer
        scores = data.get("scores") or []
        for s in range(4):
            if s < len(scores):
                table.points[s] = scores[s]
        table.hands = [dict() for _ in range(4)]
        table.rivers = [[] for _ in range(4)]
        table.melds = [[] for _ in range(4)]
        table.riichi = [False] * 4
        table.kita = [0] * 4
        # 局目/宝牌/本场/供托（雀魂字段：ju=局数 0 起，chang=场风 0 起，ben=本场，liqibang=供托）
        ju = data.get("ju")
        chang = data.get("chang")
        if isinstance(ju, int):
            table.round_no = ju % 4 + 1
        if isinstance(chang, int):
            table.round_wind = chang
        ben = data.get("ben")
        if isinstance(ben, int):
            table.honba = ben
        liqibang = data.get("liqibang")
        if isinstance(liqibang, int):
            table.carried_sticks = liqibang
        doras = data.get("doras") or []
        if doras:
            table.dora_indicators = list(doras)
        tiles = data.get("tiles") or []
        # 每人 13 张（三麻 13 张），庄家随后 ActionDealTile 摸牌
        per = 13
        for s in range(4):
            for t in tiles[s * per:(s + 1) * per]:
                table.add_tile(s, t)
        return None

    if name == "ActionDealTile":
        seat = data.get("seat", 0)
        tile = data.get("tile")
        if tile:
            table.add_tile(seat, tile)
            table.drawn[seat] = tile
            table._last_draw = tile
            table._last_draw_seat = seat
        table.turn = seat
        return seat

    if name == "ActionDiscardTile":
        seat = data.get("seat", 0)
        tile = data.get("tile")
        if tile:
            table.remove_tile(seat, tile)
            table.rivers[seat].append(tile)
            if table.drawn[seat] == tile:
                table.drawn[seat] = None
        if data.get("is_riichi"):
            table.riichi[seat] = True
            table.riichi_river_idx[seat] = len(table.rivers[seat]) - 1
        table.turn = (seat + 1) % 4
        # 打牌后的全视角快照：桥逐条投影时用"当时"的牌河/副露/手牌，而不是最终值
        table.snapshots.append({
            "river": list(table.rivers[seat]),
            "melds": list(table.melds[seat]),
            "hand": table.hand_codes(seat),
            "kita": table.kita[seat],
            "riichi": table.riichi[seat],
        })
        return seat

    if name in ("ActionChiPengGang",):
        seat = data.get("seat", 0)
        tiles = data.get("tiles") or []
        froms = data.get("froms") or []
        # 被鸣的那张来自 froms[x] != seat 的那一家
        frm = seat
        for f in froms:
            if f != seat:
                frm = f
        kind = "chi"
        if len(tiles) >= 4:
            kind = "ankan" if frm == seat else "minkan"
        elif len(tiles) == 3 and tiles[0] == tiles[1] == tiles[2]:
            kind = "pon"
        for t in tiles:
            table.remove_tile(seat, t)
        table.melds[seat].append((kind, list(tiles), frm))
        # 被打出的那张从放铳家牌河移除
        if frm != seat and table.rivers[frm] and table.rivers[frm][-1] in tiles:
            table.rivers[frm].pop()
        table.turn = seat
        return seat

    if name == "ActionAnGangAddGang":
        seat = data.get("seat", 0)
        tile = data.get("tiles")
        kong = data.get("type") or "ankan"
        if kong == "kakan":
            # 加杠：牌河/副露里的碰升级为加杠
            for i, (kind, tiles, frm) in enumerate(table.melds[seat]):
                if kind == "pon" and tiles and tiles[0] == tile:
                    table.remove_tile(seat, tile)
                    table.melds[seat][i] = ("kakan", tiles + [tile], frm)
                    break
        else:
            table.remove_tile(seat, tile, 3)
            table.melds[seat].append(("ankan", [tile] * 4, seat))
        table.turn = seat
        return seat

    if name == "ActionBaBei":
        seat = data.get("seat", 0)
        table.remove_tile(seat, "4z")
        table.kita[seat] += 1
        table.turn = seat
        return seat

    if name == "ActionHule":
        # 和牌：和牌家推倒手牌，其余盖牌，并把最终点数/立直棒交给牌桌展示
        table.turn = -1
        table.ended = True
        table.hands_exposed = [2] * 4
        wins = data.get("hules") or []
        for w in wins:
            seat = w.get("seat", -1)
            tiles = w.get("hand") or []
            if seat >= 0 and tiles:
                table.hands_exposed[seat] = 1
                table.hand_display[seat] = codes_to_notation(
                    sorted_hand([tile_to_code(x) for x in tiles]))
            elif seat >= 0:
                table.hands_exposed[seat] = 1
            delta_scores = w.get("delta_scores") or []
            for s, d in enumerate(delta_scores):
                if s < 4:
                    table.points[s] += d
        if data.get("scores"):
            table.points = list(data["scores"])
        return None

    if name == "ActionNoTile":
        # 流局：手中暗牌全部推倒展示（听牌与否由牌桌自行高亮）
        table.turn = -1
        table.ended = True
        table.hands_exposed = [1] * 4
        for s in range(4):
            table.hand_display[s] = codes_to_notation(table.hand_codes(s))
        if data.get("scores"):
            table.points = list(data["scores"])
        return None
    return None


# ======================================================================
# RichiNet 客户端
# ======================================================================
class RichiNet:
    def __init__(self, host, port, token="", name="mahjong_bridge"):
        self.host = host
        self.port = port
        self.token = token
        self.name = name
        self.sock = None
        self.closed = False
        self.inbox = queue.Queue()
        self.uuid = None

    def connect(self, timeout=5.0):
        self.sock = socket.create_connection((self.host, self.port), timeout=timeout)
        self.sock.settimeout(None)
        threading.Thread(target=self._read_loop, name="richinet-reader", daemon=True).start()
        self.send({"type": "hello", "name": self.name, "token": self.token})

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
                        self.inbox.put(json.loads(line.decode("utf-8")))
                    except (ValueError, UnicodeDecodeError):
                        pass
        except OSError:
            pass
        finally:
            self.closed = True
            self.inbox.put({"type": "__closed__"})

    def send(self, obj):
        if self.closed or self.sock is None:
            return
        try:
            self.sock.sendall((json.dumps(obj, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8"))
        except OSError:
            self.closed = True

    def close(self):
        if self.closed:
            return
        self.send({"type": "quit"})
        self.closed = True
        try:
            self.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass

    def wait(self, types, timeout):
        deadline = time.time() + timeout
        while True:
            remain = deadline - time.time()
            if remain <= 0:
                return None
            try:
                msg = self.inbox.get(timeout=remain)
            except queue.Empty:
                return None
            if msg.get("type") in types:
                return msg


# ======================================================================
# 桥：把 Table 投影到牌桌（mirror）
# ======================================================================
class Bridge:
    """把 Table 的进度逐步投影到牌桌。

    默认整桌投影（--mirror-seat 未指定）：每次打牌/鸣牌/拔北后发送一条 mirror_table，
    带上四家完整状态（手牌/牌河/副露/拔北/立直/点数）与牌局元信息，牌桌不再自行摸打。

    指定 --mirror-seat 时退回单席镜面（mirror）：只投影该席，其余三家由牌桌本地 AI 摸切。
      hand  = 本席"摸牌前"暗牌（不含本次摸牌）；draw = 本次摸到的牌（可空）
      river = 本席到现在为止的全部牌河（含本次打出的那张）；melds = 本席副露（不含来源席前缀）
    服务端会先整体替换牌河/副露/手牌，再补 draw，然后按 discard 打牌。
    """

    def __init__(self, net, table, mirror_seat, table_key, verbose=False):
        self.net = net
        self.table = table
        self.seat = mirror_seat
        self.table_key = table_key
        self.verbose = verbose
        self.sent_actions = 0
        self.sent_round = None
        self.sent_ended = False

    def _send(self, payload):
        payload["type"] = "mirror"
        payload["table"] = self.table_key
        self.net.send(payload)
        if self.verbose:
            print("→", json.dumps(payload, ensure_ascii=False), flush=True)

    # ---- 整桌投影 ----
    def _seat_snapshot(self, seat):
        t = self.table
        return {
            "hand": codes_to_notation(t.hand_codes(seat)),
            "river": t.river_notation(seat),
            "melds": t.meld_notation(seat),  # 带来源席前缀（服务端解析横置来源）
            "kita": t.kita[seat],
            "riichi": bool(t.riichi[seat]),
            "riichi_river_idx": t.riichi_river_idx[seat],
            "points": t.points[seat],
        }

    def _send_table(self, hands=None, drawn_seat=-1, turn_seat=-1, exposed=None):
        """整桌快照：hands 可显式覆盖某些座位的手牌（和牌时推倒），exposed 为四家展示状态。"""
        t = self.table
        seats = []
        for s in range(4):
            snap = self._seat_snapshot(s)
            if hands and s in hands:
                snap["hand"] = hands[s]
            seats.append(snap)
        payload = {
            "type": "mirror_table",
            "table": self.table_key,
            "seats": seats,
            "drawn_seat": drawn_seat,
            "turn_seat": turn_seat,
            "points": list(t.points),
        }
        if t.round_index:
            # 局目/场风：优先用雀魂给的实际局目（连庄不变），否则按 round_index 轮转换算
            payload["round"] = t.round_no if t.round_no else (t.round_index - 1) % 4 + 1
            wind = t.round_wind if t.round_wind is not None else (t.round_index - 1) // 4
            payload["round_wind"] = wind
        payload["honba"] = t.honba
        payload["carried"] = t.carried_sticks
        if t.dora_indicators:
            payload["dora"] = codes_to_notation(
                [c for c in (tile_to_code(x) for x in t.dora_indicators) if c >= 0])
        if any(t.seat_names):
            payload["names"] = [n or "" for n in t.seat_names]
        if exposed:
            payload["hands_exposed"] = exposed
        if self.verbose:
            print("→", json.dumps(payload, ensure_ascii=False), flush=True)
        self.net.send(payload)

    def advance_all(self):
        """整桌投影：把自上次发送以来的所有动作合并成一份四家快照发出。"""
        t = self.table
        if not t.started:
            return False
        moved = False
        if self.sent_round != t.round_index:
            self.sent_round = t.round_index
            self.sent_actions = 0
            self.sent_ended = False
            moved = True
        if len(t.actions) > self.sent_actions:
            moved = True
        self.sent_actions = len(t.actions)
        if t.ended and not self.sent_ended:
            self.sent_ended = True
            moved = True
        if not moved:
            return False
        # 摸牌家：手牌里还留着摸到的那张（已打出的会在 ActionDiscardTile 清空）
        drawn = -1
        turn = t.turn
        for s in range(4):
            if t.drawn[s]:
                drawn = s
                break
        if drawn >= 0:
            turn = drawn
        hands = {}
        for s in range(4):
            if t.hand_display[s] is not None:
                hands[s] = t.hand_display[s]
        exposed = t.hands_exposed if t.ended else None
        self._send_table(hands=hands, drawn_seat=-1 if t.ended else drawn,
                         turn_seat=turn, exposed=exposed)
        return True

    def advance(self):
        """把尚未发送的动作投影到牌桌（mirror_seat 为 None 时走整桌投影）。"""
        if self.seat is None:
            return self.advance_all()
        t = self.table
        if not t.started:
            return False
        seat = self.seat
        moved = False
        if self.sent_round != t.round_index:
            # 新一局：从本轮动作流开头重新投影
            self.sent_round = t.round_index
            self.sent_actions = 0
        while self.sent_actions < len(t.actions):
            name, data = t.actions[self.sent_actions]
            if data.get("seat") != seat:
                # 他家动作：牌桌侧由 AI/自动摸切推进，桥不干预
                self.sent_actions += 1
                continue
            tile = data.get("tile")
            snap = t.snapshots[self.sent_actions] if self.sent_actions < len(t.snapshots) else None
            if snap is None:
                self.sent_actions += 1
                continue
            # 该巡"打出后"的手牌 → 去掉摸牌即得 mirror.hand（摸牌前暗牌）
            codes = list(snap["hand"])
            # 摸牌：该动作执行前的最近一次摸牌，交给服务端补入
            draw_notation = ""
            drawn = t.drawn_snapshot[self.sent_actions] if self.sent_actions < len(t.drawn_snapshot) else None
            if drawn:
                dcode = tile_to_code(drawn)
                in_hand = dcode in codes
                if in_hand:
                    codes.remove(dcode)
                # 摸切时该牌已打出、不在快照手牌里，但牌桌仍需"摸进"这张 → 一律按记录补 draw
                draw_notation = codes_to_notation([dcode])
            elif codes and len(codes) % 3 == 1:
                # 无摸牌记录时兜底：手牌数模 3 余 1 则末张为本巡摸牌
                code = codes[-1]
                codes.pop()
                draw_notation = codes_to_notation([code])
            melds = []
            for kind, tiles, _frm in snap["melds"]:
                melds.append(codes_to_notation([tile_to_code(x) for x in tiles])
                             + ("!" if kind == "kakan" else ""))
            payload = {
                "hand": codes_to_notation(sorted_hand(codes)),
                "draw": draw_notation,
                "river": codes_to_notation([tile_to_code(x) for x in snap["river"]]),
                "melds": ";".join(melds),
                "kita": snap["kita"],
                "riichi": bool(data.get("is_riichi") or snap["riichi"]),
                "discard": tile or "",
            }
            # 加杠：牌面取自副露里升级后的那条（此时该牌已不在手牌中）
            if data.get("is_kakan"):
                for kind, tiles, _frm in snap["melds"]:
                    if kind == "kakan" and tiles:
                        payload["kakan"] = tiles[-1]
                        break
            self._send(payload)
            self.sent_actions += 1
            moved = True
        return moved


# ======================================================================
# 数据源
# ======================================================================
def iter_jsonl(path):
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                yield json.loads(line)
            except ValueError:
                continue


def message_actions(msg):
    """从雀魂 ws 消息里抽出 (action_name, data_dict)。兼容 json 直给与 liqi protobuf 字节。"""
    out = []
    if isinstance(msg, list):
        for item in msg:
            out.extend(message_actions(item))
        return out
    if not isinstance(msg, dict):
        return out
    method = msg.get("method") or ""
    data = msg.get("data")
    if isinstance(data, dict) and data.get("name", "").startswith("Action"):
        out.append((data["name"], data.get("data") or {}))
        return out
    if "Action" in method and isinstance(data, (bytes, str)):
        raw = data
        if isinstance(raw, str):
            for decoder in (base64.b64decode, binascii.unhexlify):
                try:
                    raw = decoder(raw)
                    break
                except Exception:
                    continue
        if isinstance(raw, bytes):
            for name in pb_actions(raw):
                out.append((name, {}))
    return out


def run_file(net, table, bridge, args):
    for msg in iter_jsonl(args.file):
        for name, data in message_actions(msg):
            apply_action(table, name, data)
            before = bridge.sent_actions
            bridge.advance()
            if args.verbose and bridge.sent_actions != before:
                print("  <- %s %s" % (name, json.dumps(data, ensure_ascii=False)[:120]), flush=True)
            if args.speed > 0 and bridge.sent_actions != before:
                time.sleep(args.speed)
    return 0


# ======================================================================
# 本地 WebSocket 接收（雀魂注入脚本 → 12121）
# ======================================================================
def ws_accept(sock, pre=b""):
    """极简 WebSocket 握手（只读，忽略 Sec-WebSocket-Extensions）。pre = 已提前读到的字节。"""
    data = pre
    while b"\r\n\r\n" not in data:
        chunk = sock.recv(4096)
        if not chunk:
            return None
        data += chunk
    headers = data.split(b"\r\n\r\n", 1)[0].decode("latin1")
    key = ""
    for line in headers.split("\r\n")[1:]:
        if line.lower().startswith("sec-websocket-key:"):
            key = line.split(":", 1)[1].strip()
    if not key:
        return None
    accept = base64.b64encode(hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                          .encode("ascii")).digest()).decode("ascii")
    sock.sendall(("HTTP/1.1 101 Switching Protocols\r\n"
                  "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                  "Sec-WebSocket-Accept: %s\r\n\r\n" % accept).encode("ascii"))
    return sock


def ws_recv(sock):
    """读一帧 WebSocket 文本消息；连接关闭返回 None。"""
    head = b""
    while len(head) < 2:
        chunk = sock.recv(2 - len(head))
        if not chunk:
            return None
        head += chunk
    b1, b2 = head[0], head[1]
    opcode = b1 & 0x0F
    masked = b2 & 0x80
    length = b2 & 0x7F
    if length == 126:
        length = struct.unpack(">H", sock.recv(2))[0]
    elif length == 127:
        length = struct.unpack(">Q", sock.recv(8))[0]
    mask = sock.recv(4) if masked else b""
    payload = b""
    while len(payload) < length:
        chunk = sock.recv(length - len(payload))
        if not chunk:
            return None
        payload += chunk
    if masked:
        payload = bytes(payload[i] ^ mask[i % 4] for i in range(len(payload)))
    if opcode == 0x8:  # close
        return None
    if opcode == 0x9:  # ping → pong（简化：直接忽略）
        return ""
    return payload.decode("utf-8", "replace")


def _http_read_exact(conn, n):
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(min(65536, n - len(buf)))
        if not chunk:
            return None
        buf += chunk
    return buf


def run_http(conn, table, bridge, dump):
    """MajsoulMax (MajsoulMax) helper 插件的 HTTP POST JSON 模式（keep-alive / 每消息一连接均支持）。"""
    conn.settimeout(600)
    seen_request = [False]
    seen_bad = [False]
    while True:
        head = b""
        while b"\r\n\r\n" not in head:
            chunk = conn.recv(4096)
            if not chunk:
                return
            head += chunk
        header, _, rest = head.partition(b"\r\n\r\n")
        first = header.split(b"\r\n")[0].decode("latin1", "replace")
        if not first.upper().startswith("POST"):
            conn.sendall(b"HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n")
            continue
        length = 0
        for line in header.split(b"\r\n")[1:]:
            k, _, v = line.partition(b":")
            if k.strip().lower() == b"content-length":
                try:
                    length = int(v.strip())
                except ValueError:
                    length = 0
        first_line = header.split(b"\r\n")[0].decode("latin1", "replace")
        if not seen_request[0]:
            print("收到首个请求: %s (body=%d 字节)" % (first_line, length), flush=True)
            seen_request[0] = True
        body = rest
        while len(body) < length:
            chunk = conn.recv(65536)
            if not chunk:
                return
            body += chunk
        if length:
            body = body[:length]
        conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
                     b"Content-Length: 2\r\n\r\n{}")
        if dump:
            dump.write(body.decode("utf-8", "replace") + "\n")
            dump.flush()
        try:
            msg = json.loads(body.decode("utf-8"))
        except (ValueError, UnicodeDecodeError):
            if not seen_bad[0]:
                print("[ms] 非 JSON 请求体（前 200 字节）: %r" % body[:200], file=sys.stderr, flush=True)
                seen_bad[0] = True
            continue
        if dump:
            dump.write(json.dumps(msg, ensure_ascii=False) + "\n")
            dump.flush()
        try:
            handle_ms_message(table, bridge, msg)
        except Exception as e:
            print("[ms] 处理失败 %s: %s" % (msg.get("kind"), e), file=sys.stderr, flush=True)


def run_listen(net, table, bridge, args):
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind((args.bind, args.port))
    server.listen(5)
    print("等待雀魂注入脚本连接 ws://%s:%d （同时接受 MajsoulMax 的 HTTP POST）..." % (args.bind, args.port), flush=True)
    dump = open(args.dump, "a", encoding="utf-8") if args.dump else None
    seen_post = False
    try:
        while True:
            conn, addr = server.accept()
            # 混协议：peek 前 4 字节，"POST ..." → MajsoulMax HTTP JSON；其余按 WebSocket 握手
            conn.settimeout(10)
            first = b""
            while len(first) < 4:
                chunk = conn.recv(4 - len(first))
                if not chunk:
                    try:
                        conn.close()
                    except OSError:
                        pass
                    break
                first += chunk
            if len(first) < 4:
                continue
            conn.settimeout(None)
            if first[:4].upper() == b"POST":
                # helper 插件每条消息一个独立连接：处理完关闭，继续 accept 下一个
                if not seen_post:
                    print("已收到 MajsoulMax 连接 %s" % (addr,), flush=True)
                    seen_post = True
                try:
                    run_http(conn, table, bridge, dump)
                except OSError:
                    pass  # 连接超时/对端断开：关闭后继续 accept 下一个
                try:
                    conn.close()
                except OSError:
                    pass
                continue
            # WebSocket（GET 握手，长连接）：占用主循环直到断开
            print("已连接 %s (WebSocket)" % (addr,), flush=True)
            if ws_accept(conn, pre=first) is None:
                print("WebSocket 握手失败", file=sys.stderr)
                try:
                    conn.close()
                except OSError:
                    pass
                continue
            while True:
                text = ws_recv(conn)
                if text is None:
                    break
                if not text:
                    continue
                if dump:
                    dump.write(text + "\n")
                    dump.flush()
                try:
                    msg = json.loads(text)
                except ValueError:
                    continue
                for name, data in message_actions(msg):
                    apply_action(table, name, data)
                    bridge.advance()
            try:
                conn.close()
            except OSError:
                pass
            print("WebSocket 连接断开，继续监听", flush=True)
    finally:
        if dump:
            dump.close()
    return 0


# ======================================================================
# 主流程
# ======================================================================
def _print_tables(net):
    """查询并打印服务器上所有牌桌键（--find-table / 自动选桌失败时）。"""
    net.send({"type": "list_tables"})
    reply = net.wait(("tables", "error"), 5.0)
    if not reply or reply.get("type") != "tables":
        print("查询失败: %s" % (reply,), file=sys.stderr)
        return
    for t in reply.get("tables") or []:
        phase = {0: "等待", 1: "对局中", 2: "终局"}.get(t.get("phase"), t.get("phase"))
        print("%s  [%s]  %s" % (t.get("table"), phase, " / ".join(t.get("players") or [])))
    if not reply.get("tables"):
        print("服务器上没有牌桌（先放置风盘并开局）")


def main(argv=None):
    ap = argparse.ArgumentParser(description="雀魂牌局 → riichi_arise 牌桌 桥接器")
    ap.add_argument("--host", default="127.0.0.1", help="游戏内 /richi net 地址")
    ap.add_argument("--rport", type=int, default=45678, help="游戏内 /richi net 端口")
    ap.add_argument("--token", default="", help="访问 token（/richi net token 设置）")
    ap.add_argument("--table", default=None,
                    help="目标牌桌键，如 100,64,-8；填 list 可查询所有牌桌键；"
                         "缺省 = 自动连接（唯一一张桌或唯一一张对局中的桌自动接管）")
    ap.add_argument("--find-table", action="store_true",
                    help="只查询服务器上所有牌桌键（连接后打印并退出）")
    ap.add_argument("--mirror-seat", type=int, default=None,
                    help="只投影该席（0=东 1=南 2=西 3=北），其余三家由牌桌本地 AI 摸切；"
                         "缺省 = 整桌投影（四家全部按雀魂对局显示，牌桌不自行摸打）")
    ap.add_argument("--file", help="雀魂牌谱/消息 jsonl（回放模式）")
    ap.add_argument("--listen", action="store_true",
                    help="本地接收模式（缺省即此模式；同一端口同时支持 WebSocket 与 MajsoulMax 的 HTTP POST）")
    ap.add_argument("--bind", default="127.0.0.1", help="--listen 绑定地址")
    ap.add_argument("--port", type=int, default=12121, help="--listen 端口（同 mahjong-helper）")
    ap.add_argument("--dump", help="把 --listen 收到的原始消息追加写入该文件（调试用）")
    ap.add_argument("--speed", type=float, default=0.2, help="回放时每条动作间隔（秒，0 = 不等待）")
    ap.add_argument("--source", default="riichi_arise:bridge",
                    help="接入来源标识（游戏内控制面板『事件来源』显示；连接即接管该桌）")
    ap.add_argument("--verbose", action="store_true", help="打印每条发送/回读的消息")
    args = ap.parse_args(argv)

    net = RichiNet(args.host, args.rport, args.token)
    try:
        net.connect()
    except OSError as exc:
        print("连接游戏内 net 端口失败: %s（先执行 /richi net start）" % exc, file=sys.stderr)
        return 2
    welcome = net.wait(("welcome", "error", "__closed__"), 5.0)
    if not welcome or welcome.get("type") != "welcome":
        print("握手失败: %s" % (welcome,), file=sys.stderr)
        net.close()
        return 2
    net.uuid = welcome.get("uuid")
    if args.find_table or args.table in ("list", "?"):
        _print_tables(net)
        net.close()
        return 0
    if not args.table:
        # 自动连接：查询所有牌桌，只有一张或唯一一张"对局中"的桌时自动接管
        net.send({"type": "list_tables"})
        reply = net.wait(("tables", "error"), 5.0)
        tables = reply.get("tables") or [] if reply and reply.get("type") == "tables" else []
        playing = [t for t in tables if t.get("phase") == 1]
        if len(tables) == 1:
            args.table = tables[0]["table"]
        elif len(playing) == 1:
            args.table = playing[0]["table"]
        else:
            _print_tables(net)
            print("无法自动选桌（%d 张桌）：用 --table 指定桌键" % len(tables), file=sys.stderr)
            net.close()
            return 2
        print("自动选择牌桌: %s" % args.table, flush=True)
    # 加入牌桌：缺省整桌投影（四家全部按雀魂对局投影）；指定 --mirror-seat 时只接管一个 AI 座位
    join = {"type": "join", "table": args.table, "name": "雀魂桥", "source": args.source}
    if args.mirror_seat is None:
        join["all"] = True
    else:
        join["mirror"] = True
    net.send(join)
    reply = net.wait(("ack", "error"), 5.0)
    if not reply or reply.get("type") != "ack" or not reply.get("ok"):
        print("加入牌桌失败: %s" % (reply,), file=sys.stderr)
        net.close()
        return 2
    # 单席镜面：以服务端确认的座位为准（整桌投影保持 None 走 advance_all）
    if args.mirror_seat is not None:
        seat = reply.get("seat")
        if isinstance(seat, int) and seat >= 0:
            args.mirror_seat = seat
    table = Table()
    bridge = Bridge(net, table, args.mirror_seat, args.table, args.verbose)
    try:
        if args.file:
            return run_file(net, table, bridge, args)
        # 缺省 = 监听模式（双击直接可用）
        return run_listen(net, table, bridge, args)
    except KeyboardInterrupt:
        return 0
    finally:
        net.close()


def _pause_if_double_click():
    # 双击运行（Windows、无命令行参数）时暂停，避免窗口闪退看不到报错
    if sys.platform == "win32" and len(sys.argv) == 1 and sys.stdin and sys.stdin.isatty():
        try:
            input("\n按回车键退出...")
        except (EOFError, KeyboardInterrupt):
            pass


if __name__ == "__main__":
    try:
        code = main()
    except Exception:
        import traceback
        traceback.print_exc()
        code = 1
    _pause_if_double_click()
    sys.exit(code)
