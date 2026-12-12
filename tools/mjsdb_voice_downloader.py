#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""mjsdb.ovh（雀魂DB）角色语音批量下载脚本。

从 https://d7.mjsdb.ovh/characters 列出全部角色，逐个抓取其语音行页面，
把每条语音的 mp3 按 Riichi Arise 语音资源包格式落盘：

    <输出目录>/<角色id>/act_<事件>.mp3          # act 语音（吃/碰/杠/立直/荣/自摸/拔北/听牌/未听/连庄宣言）
    <输出目录>/<角色id>/fan/<音键>.mp3          # 报番语音（役种名、自风/场风、三元牌等）

音键与 mod 的 YakuVoices.FAN 映射表一致；站点上找不到对应映射的役种按站内
slug 原名保存（不会影响 mod，多余的文件会被忽略）。

用法：
    python tools/mjsdb_voice_downloader.py                # 下载全部角色
    python tools/mjsdb_voice_downloader.py --list         # 只列出角色，不下载
    python tools/mjsdb_voice_downloader.py 宫永照 蛇喰夢子  # 只下载指定角色（按显示名或 id）
    python tools/mjsdb_voice_downloader.py --out <目录>    # 自定义输出目录（默认资源包 voice 目录）

特性：断点续传（已存在的文件直接跳过）、失败重试 2 次、每次请求间隔 0.4 秒。
仅依赖 Python 标准库。
"""

import argparse
import os
import re
import sys
import time
import urllib.parse
import urllib.request

BASE = "https://d7.mjsdb.ovh"
DEFAULT_OUT = os.path.join("resourcepacks", "riichi_arise_voice_extra",
                           "assets", "riichi_arise", "sounds", "voice")

# 站点音频根目录（语音行页面 <audio><source src="..."> 里提取的完整 URL 即由此拼接）
AUDIO_BASE = BASE + "/s3/files/extracted/MyAssets/audio/sound"

DELAY = 0.4          # 每次请求间隔（秒），礼貌抓取
RETRIES = 2

# 中文语音行标签 → act 事件键（对应 VoiceEvents.act()）
ACT_MAP = {
    "吃": "chi", "碰": "pon", "杠": "kan", "立直": "rich", "荣": "ron",
    "自摸": "tumo", "拔北宝牌": "babei", "听牌": "tenpai", "未听": "noten",
    "两立直（动作）": "drich",
}

# 连风役牌（场风=自风第二次报同名风牌）→ fan 音键；站点 slug 是 fan_doubledong 等
REN_MAP = {"连东": "rendong", "连南": "rennan", "连西": "renxi", "连北": "renbei"}
SITE_REN_SLUG = {"rendong": "doubledong", "rennan": "doublenan",
                 "renxi": "doublexi", "renbei": "doublebei"}

# 段位语音（结算点数段位）：站点前缀是 gameend_（不是 fan_），落盘为 fan/<键>.mp3，
# 文件名与 MahjongSettlementScreen.tierVoiceKey() 的键一致。注意站点满贯拼写为 manguan。
TIER_SLUGS = {
    "gameend_manguan": "mangan",
    "gameend_tiaoman": "tiaoman",
    "gameend_beiman": "beiman",
    "gameend_sanbeiman": "sanbeiman",
    "gameend_leijiyiman": "leijiyiman",
    **{f"gameend_yiman{i}": f"yiman{i}" for i in range(1, 7)},
}

# 中文役种标签 → fan 音键（对应 YakuVoices.FAN 的文件名）
FAN_MAP = {
    "断么": "tanyao", "平和": "pinfu", "一杯口": "ipeiko", "二杯口": "ryanpeikou",
    "三色同顺": "sanshokudoujun", "三色同刻": "sanshokudoukou",
    "一气通贯": "ittsuu", "对对和": "toitoi", "三暗刻": "sanankou",
    "三杠子": "sankantsu", "小三元": "shousangen", "混老头": "honroutou",
    "七对子": "chiitoi", "混全带幺九": "chanta", "纯全带么九": "junchan",
    "混一色": "honitsu", "清一色": "chinitsu", "字一色": "tsuuiisou",
    "绿一色": "ryuuiisou", "清老头": "chinrutou",
    "立直": "riichi", "两立直": "daburii", "一发": "ippatsu",
    "岭上开花": "rinshan", "海底摸月": "haitei", "河底捞鱼": "houtei",
    "抢杠": "chankan", "门清自摸": "tsumo",
    "东": "ton", "南": "nan", "西": "shaa", "北": "pei",
    "白": "haku", "发": "hatsu", "中": "chun",
    # 宝牌计数（站点 slug 为 fan_dora1..fan_dora13，落盘 dora[.N].mp3）
    **{f"宝牌{n}": ("dora" if n == 1 else f"dora{n}") for n in range(1, 14)},
    "天和": "tenhou", "地和": "chiho", "国士无双": "kokushi",
    "四暗刻": "suankou", "四暗刻单骑": "suankoutanki", "大三元": "daisangen",
    "小四喜": "shousuushi", "大四喜": "daisuushi", "九莲宝灯": "chuuren",
    "纯正九莲宝灯": "chuurenpure",
}

# 语音行页面：id 字段（如 200037fan_doubledong）与 <audio><source src="...">
RE_VOICE_ID = re.compile(r'field-name-field-id.*?<div class="field-item[^"]*">([^<]+)</div>', re.S)
RE_AUDIO_SRC = re.compile(r'<audio[^>]*>\s*<source src="([^"]+)"')
RE_LINE_LINK = re.compile(r'<a href="(/voice/[^"?]+)\?language=[^"]*">([^<]+)</a>')
RE_CHAR_LINK = re.compile(r'<a href="(/character/[^"?]+)\?language=[^"]*">([^<]+)</a>')


def fetch(url: str) -> bytes:
    last_err = None
    for _ in range(RETRIES + 1):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 riichi-voice-dl"})
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.read()
        except Exception as e:  # noqa: BLE001
            last_err = e
            time.sleep(1.0)
    raise RuntimeError(f"请求失败 {url}: {last_err}")


def fetch_html(path: str) -> str:
    return fetch(BASE + path).decode("utf-8", "replace")


def unquote(s: str) -> str:
    return urllib.parse.unquote(s)


def list_characters() -> list[tuple[str, str]]:
    """返回 [(站内路径, 显示名)]，路径已 URL 编码。"""
    html = fetch_html("/characters?language=zh-hans")
    seen, out = set(), []
    for path, name in RE_CHAR_LINK.findall(html):
        if path in seen:
            continue
        seen.add(path)
        out.append((path, name))
    return out


def voice_lines(char_path: str) -> list[tuple[str, str]]:
    """某角色的全部语音行：[(语音行页面路径, 中文标签)]。"""
    html = fetch_html(char_path + "/voice?language=zh-hans")
    seen, out = set(), []
    for path, label in RE_LINE_LINK.findall(html):
        if path in seen:
            continue
        seen.add(path)
        out.append((path, label.strip()))
    return out


# 同名语音行存在 act / fan 两份（路径 -0 后缀区分）的歧义标签：需查页读 id 前缀判类
AMBIGUOUS = {"立直", "两立直", "自摸"}


def download_all(char_path_id: str, label: str, lines: list[tuple[str, str]], out_dir: str):
    stats = {"act": 0, "fan": 0, "skip": 0, "miss": 0}
    # 先用第一条语音行页面确定角色真实 id（站点音频 URL 中 sound/<id>/ 的目录段，ASCII 合法资源路径）
    char_id = None
    if lines:
        try:
            html = fetch_html(lines[0][0])
            m = RE_AUDIO_SRC.search(html)
            if m:
                parts = urllib.parse.urlparse(m.group(1)).path.split("/")
                if len(parts) >= 2 and parts[-2]:
                    char_id = parts[-2]
        except RuntimeError:
            pass
    if char_id is None:
        char_id = char_path_id  # 兜底：页面 id（可能为中文，多数情况下第一条总能取到）
    print(f"  角色 id: {char_id}")

    for path, line in lines:
        # 直接按确定性规则拼音频 URL：act 行 → act_<事件>.mp3，fan 行 → fan_<音键>.mp3
        # 与站点命名一致（此前已验证 fan_doubledong / act_pon 等），只有拼不出来才回退查页
        if line in AMBIGUOUS:
            # 歧义标签（act 与 fan 各有一条，-0 后缀区分）：查页读 id 前缀判类
            try:
                page = fetch_html(path)
                vid = RE_VOICE_ID.search(page)
                tid = vid.group(1) if vid else ""
                time.sleep(DELAY)
            except RuntimeError:
                tid = ""
            if "act_" in tid:
                sub, fname = "", f"act_{ACT_MAP[line]}.mp3"  # 立直→rich、两立直→drich、自摸→tumo
            else:
                key = {"立直": "riichi", "两立直": "daburii", "自摸": "tsumo"}[line]
                sub, fname = "fan", f"{key}.mp3"
            url = f"{AUDIO_BASE}/{char_id}/{sub}{'/' if sub else ''}{fname}"
        elif line in REN_MAP:
            # 连东/连南/连西/连北是报番语音：站点 slug 为 fan_doubledong 等，落盘为 fan/rendong.mp3
            key = REN_MAP[line]
            sub, fname = "fan", f"{key}.mp3"
            url = f"{AUDIO_BASE}/{char_id}/fan_{SITE_REN_SLUG[key]}.mp3"
        elif line in ACT_MAP:
            sub, fname, url = "", f"act_{ACT_MAP[line]}.mp3", f"{AUDIO_BASE}/{char_id}/act_{ACT_MAP[line]}.mp3"
        elif line in FAN_MAP:
            key = FAN_MAP[line]
            sub, fname, url = "fan", f"{key}.mp3", f"{AUDIO_BASE}/{char_id}/fan_{key}.mp3"
        else:
            stats["skip"] += 1
            continue

        dest = os.path.join(out_dir, char_id, sub, fname)
        if os.path.exists(dest) and os.path.getsize(dest) > 0:
            stats["skip"] += 1
            continue
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        data = None
        try:
            data = fetch(url)
        except RuntimeError:
            # 拼接失败（个别音键与站点 slug 不同）：回退抓语音行页面取真实地址
            try:
                html = fetch_html(path)
                m = RE_AUDIO_SRC.search(html)
                if m:
                    data = fetch(m.group(1))
            except RuntimeError as e:
                print(f"    [ERR] 音频 {line}: {e}")
        if data:
            with open(dest, "wb") as f:
                f.write(data)
            stats["act" if not sub else "fan"] += 1
        else:
            stats["miss"] += 1
        time.sleep(DELAY)

    # 段位语音（gameend_*）：站点语音行标签不一定稳定，直接按 slug 确定性下载
    for slug, key in TIER_SLUGS.items():
        dest = os.path.join(out_dir, char_id, "fan", key + ".mp3")
        if os.path.exists(dest) and os.path.getsize(dest) > 0:
            stats["skip"] += 1
            continue
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        try:
            data = fetch(f"{AUDIO_BASE}/{char_id}/{slug}.mp3")
            with open(dest, "wb") as f:
                f.write(data)
            stats["fan"] += 1
        except RuntimeError:
            stats["miss"] += 1
        time.sleep(DELAY)
    print(f"  [{char_id}] {label}: act 新下 {stats['act']} / fan 新下 {stats['fan']} / "
          f"跳过 {stats['skip']} / 失败 {stats['miss']}")


def main():
    ap = argparse.ArgumentParser(description="下载雀魂DB角色语音为 Riichi Arise 语音资源包格式")
    ap.add_argument("chars", nargs="*", help="只下载指定角色（显示名，如 宫永照）；缺省为全部")
    ap.add_argument("--list", action="store_true", help="只列出全部角色后退出")
    ap.add_argument("--out", default=DEFAULT_OUT, help=f"输出目录（默认 {DEFAULT_OUT}）")
    args = ap.parse_args()

    chars = list_characters()
    if not chars:
        print("未从 /characters 解析到角色链接，页面结构可能已变化", file=sys.stderr)
        sys.exit(1)

    if args.list:
        for path, name in chars:
            print(f"{name}\t{unquote(path.split('/')[-1])}")
        print(f"共 {len(chars)} 名角色", file=sys.stderr)
        return

    if args.chars:
        wanted = set(args.chars)
        chars = [(p, n) for p, n in chars if n in wanted or unquote(p.split("/")[-1]) in wanted]
        if not chars:
            print("没有匹配到指定角色", file=sys.stderr)
            sys.exit(1)

    print(f"输出目录: {args.out}，角色数: {len(chars)}")
    for i, (path, name) in enumerate(chars, 1):
        char_path_id = unquote(path.split("/")[-1])
        print(f"({i}/{len(chars)}) {name} -> {char_path_id}")
        lines = voice_lines(path)
        time.sleep(DELAY)
        download_all(char_path_id, name, lines, args.out)
    print("完成")


if __name__ == "__main__":
    main()
