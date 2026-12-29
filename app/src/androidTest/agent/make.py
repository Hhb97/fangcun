"""生成手机上用的 agent_trial.json：python make.py dev|held|all|new|new_held|every 写法... > agent_trial.json

不写写法时只有指令，给 `-e mode commands` 用：工具和说明都用应用里的。第二版的工具只在应用里，不在这里。"""
import datetime
import json
import sys

from cases import DEV, HELD, NEW, NEW_HELD

TODAY = datetime.date(2026, 12, 28)
WEEK = "一二三四五六日"


def function(name, description, /, **parameters):
    required = [k for k, v in parameters.items() if not v.pop("optional", False)]
    return {"name": name, "description": description, "parameters": {"type": "object", "properties": parameters, "required": required}}


def text(description, **more): return {"type": "string", "description": description, **more}


def tools(said, better=False):
    when = "时间，照抄用户说的话，包括哪一天、上午还是下午，例如“明天下午3点”" if said else "日期和时间，格式 YYYY-MM-DD HH:MM，24 小时制"
    clock = "响铃时间，照抄用户说的话，例如“明早7点”“晚上十点半”" if said else "响铃时间，格式 HH:MM，24 小时制"
    date = "哪一天，照抄用户说的话，例如“明天”“周五”" if said else "哪一天，格式 YYYY-MM-DD"
    duration, day, name = "多长时间，照抄用户说的话，例如“25分钟”“90秒”", "查看日历里某一天的安排", "应用名称"
    if better:
        # 第一轮的错误：“一个半小时”只剩“30分钟”，“忙不忙”没去查日历，“设置”没当成应用
        duration = "多长时间，完整照抄用户说的话，一个字都不要改，例如“25分钟”“一个半小时”“90秒”"
        day = "查看日历里某一天的安排，也用来回答那天忙不忙、有没有空"
        name = "应用名称，例如“微信”“相机”“设置”"
    return [
        function("set_alarm", "设闹钟，在某个钟点叫醒或提醒用户", time=text(clock)),
        function("set_timer", "倒计时，过一段时间后提醒用户", duration=text(duration)),
        function("add_event", "把一件事加进日历", title=text("什么事"), time=text(when)),
        function("list_events", day, date=text(date)),
        function("open_app", "打开手机上的一个应用", name=text(name)),
        function("set_flashlight", "打开或关闭手电筒", on={"type": "boolean", "description": "true 表示打开，false 表示关闭"}),
        function("get_phone_status", "查看手机现在的时间、电量和剩余存储空间"),
        function("search_chats", "在以前的聊天记录里查找", keyword=text("要找的词")),
    ]


RULES = (
    "你是手机助手。用户要你操作手机，或者问手机、日历、聊天记录里的信息时，调用对应的工具。"
    "一句话里有几件事，就都要做。闲聊、问知识、写作和翻译时直接回答，不要调用工具。没有合适的工具时，直接说做不到。"
)


def dates():
    rows = []
    for n in range(14):
        day = TODAY + datetime.timedelta(n)
        name = {0: "今天", 1: "明天", 2: "后天"}.get(n, "")
        week = "这" if day.isocalendar()[1] == TODAY.isocalendar()[1] else "下"
        rows.append(f"{name}{week}周{WEEK[day.weekday()]} {day}")
    return "日期对照：" + "，".join(rows) + "。"


VARIANTS = {
    # 由模型换算成标准时间
    "iso": lambda: dict(system=RULES + dates(), tools=tools(False)),
    # 模型只照抄原话，由程序换算
    "said": lambda: dict(system=RULES + f"今天是 {TODAY}，星期{WEEK[TODAY.weekday()]}。", tools=tools(True)),
    "said2": lambda: dict(system=RULES + f"今天是 {TODAY}，星期{WEEK[TODAY.weekday()]}。", tools=tools(True, better=True)),
}
RESULTS = {
    "set_alarm": "已设好", "set_timer": "已开始", "add_event": "已添加", "list_events": "10:00 部门例会；15:00 见客户",
    "open_app": "已打开", "set_flashlight": "已完成", "get_phone_status": "时间 10:50，电量 55%，剩余存储 120 GB", "search_chats": "找到 1 个对话：12 月 20 日",
}

if __name__ == "__main__":
    runs = []
    for name in sys.argv[2:]:
        variant, _, option = name.partition("+")
        runs.append(dict(name=name, constrained=option == "constrained", **VARIANTS[variant]()))
    cases = [{"q": q} for q, _ in ({"held": HELD, "dev": DEV, "all": DEV + HELD, "new": NEW, "new_held": NEW_HELD, "every": DEV + HELD + NEW + NEW_HELD}[sys.argv[1]])]
    sys.stdout.reconfigure(encoding="utf-8")
    print(json.dumps(dict(model="gemma-4", runs=runs, cases=cases, results=RESULTS), ensure_ascii=False))
