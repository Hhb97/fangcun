"""把“下周三下午两点”这样的原话换算成标准时间。看不懂就返回 None，不猜。正式做时要用 Kotlin 重写。"""
import datetime
import re

TODAY = datetime.date(2026, 12, 28)
DIGITS = {c: i for i, c in enumerate("零一二三四五六七八九")} | {"两": 2, "〇": 0}
NUMBER = "[0-9零〇一二两三四五六七八九十]+"


def number(text):
    if text.isdigit():
        return int(text)
    if "十" in text:
        tens, _, ones = text.partition("十")
        return DIGITS.get(tens, 1) * 10 + DIGITS.get(ones, 0)
    return DIGITS[text] if text in DIGITS else None


def date(text):
    if m := re.search(rf"({NUMBER})月({NUMBER})[号日]?", text):
        day = datetime.date(TODAY.year, number(m[1]), number(m[2]))
        return day if day >= TODAY else day.replace(year=TODAY.year + 1)
    if m := re.search("(下下|下|这|本)?(?:周|星期|礼拜)([一二三四五六日天])", text):
        monday = TODAY - datetime.timedelta(TODAY.weekday())
        week = {"下": 1, "下下": 2}.get(m[1], 0)
        day = monday + datetime.timedelta(week * 7 + "一二三四五六日天".index(m[2]) - (m[2] == "天"))
        # 没说哪一周而这周的已经过了，就是下周
        return day + datetime.timedelta(7) if m[1] is None and day < TODAY else day
    for word, days in (("大后天", 3), ("后天", 2), ("明", 1), ("今", 0)):
        if word in text:
            return TODAY + datetime.timedelta(days)
    return None


def clock(text):
    m = re.search(rf"({NUMBER})(?:[:：]([0-5][0-9])|[点时](半|一刻|三刻|({NUMBER})分?)?)", text)
    if not m:
        return None
    hour = number(m[1])
    minute = int(m[2]) if m[2] else {"半": 30, "一刻": 15, "三刻": 45}.get(m[3]) if m[3] in ("半", "一刻", "三刻") else number(m[4]) if m[4] else 0
    if hour is None or hour > 24 or minute is None or minute > 59:
        return None
    if hour < 12 and re.search("下午|晚|傍晚|夜里", text) or hour < 6 and "中午" in text:
        hour += 12
    return f"{hour % 24:02d}:{minute:02d}"


def parse(kind, text):
    """kind 是标准答案的样子：HH:MM、YYYY-MM-DD，或两者都有。没说哪天就当今天。"""
    day, time = date(text), clock(text)
    if len(kind) == 5:
        return time
    if len(kind) == 10:
        return str(day) if day else None
    return f"{day or TODAY} {time}" if time else None
