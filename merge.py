"""把 NPU 版的文字部分和通用版的图片、语音部分拼成一个文件：python merge.py NPU版 通用版 输出

NPU 源文件里的图片和语音编码器是 16 位整数的，只适合 NPU，在 CPU 上慢十倍以上，所以换成通用版的。
"""
import hashlib
import struct
import sys
import uuid

import flatbuffers

ALIGN = 16384
STRING = 9  # VData 里的 StringValue
ENCODERS = ("vision_encoder", "vision_adapter", "end_of_vision", "audio_encoder_hw", "audio_adapter", "end_of_audio")


def read_header(file):
    head = file.read(ALIGN)
    assert head[:8] == b"LITERTLM"
    data = head[32 : struct.unpack_from("<Q", head, 24)[0]]

    def u(fmt, at): return struct.unpack_from("<" + fmt, data, at)[0]
    def follow(at): return at + u("I", at)

    def field(table, index):
        vtable = table - u("i", table)
        slot = 4 + 2 * index
        offset = u("H", vtable + slot) if slot < u("H", vtable) else 0
        return table + offset if offset else None

    def text(at):
        at = follow(at)
        return data[at + 4 : at + 4 + u("I", at)].decode()

    def pairs(at):
        result = []
        if at is None:
            return result
        vector = follow(at)
        for i in range(u("I", vector)):
            pair = follow(vector + 4 + 4 * i)
            key, kind = text(field(pair, 0)), u("B", field(pair, 1))
            assert kind == STRING, f"{key} 不是文字"
            result.append((key, text(field(follow(field(pair, 2)), 0))))
        return result

    root = follow(0)
    vector = follow(field(follow(field(root, 1)), 0))
    sections = []
    for i in range(u("I", vector)):
        table = follow(vector + 4 + 4 * i)
        sections.append(dict(items=pairs(field(table, 0)), begin=u("Q", field(table, 1)), end=u("Q", field(table, 2)), type=data[field(table, 3)], file=file))
    return head[8:24], pairs(field(follow(field(root, 0)), 0)), sections


def write_header(system, sections):
    b = flatbuffers.Builder(8192)

    def vector(offsets):
        b.StartVector(4, len(offsets), 4)
        for offset in reversed(offsets):
            b.PrependUOffsetTRelative(offset)
        return b.EndVector()

    def table(*fields):
        b.StartObject(len(fields))
        for slot, (kind, value) in enumerate(fields):
            if kind == "ref":
                b.PrependUOffsetTRelativeSlot(slot, value, 0)
            elif kind == "u64":
                b.PrependUint64Slot(slot, value, 0)
            else:
                b.PrependUint8Slot(slot, value, 0)
        return b.EndObject()

    def pairs(items):
        done = []
        for key, value in items:
            name, content = b.CreateString(key), b.CreateString(value)
            done.append(table(("ref", name), ("u8", STRING), ("ref", table(("ref", content)))))
        return vector(done)

    objects = [table(("ref", pairs(s["items"])), ("u64", s["at"]), ("u64", s["at"] + s["end"] - s["begin"]), ("u8", s["type"])) for s in sections]
    listed = table(("ref", vector(objects)))
    b.Finish(table(("ref", table(("ref", pairs(system)))), ("ref", listed)))
    return bytes(b.Output())


def kind(section):
    return dict(section["items"]).get("model_type", "").removeprefix("tf_lite_")


def main(npu, generic, output):
    with open(npu, "rb") as a, open(generic, "rb") as b:
        version, system, ours = read_header(a)
        theirs = read_header(b)[2]
        sections = [s for s in ours if kind(s) not in ENCODERS]
        sections[-2:-2] = [s for s in theirs if kind(s) in ENCODERS]  # 说明和分词器仍在最后
        at = ALIGN
        for s in sections:
            s["at"] = at
            at += -(-(s["end"] - s["begin"]) // ALIGN) * ALIGN
        header = write_header([(k, str(uuid.uuid4()) if k == "uuid" else v) for k, v in system], sections)
        assert 32 + len(header) <= ALIGN
        with open(output, "wb") as out:
            out.write(b"LITERTLM" + version + struct.pack("<Q", 32 + len(header)) + header)
            for s in sections:
                out.seek(s["at"])
                s["file"].seek(s["begin"])
                left, digest = s["end"] - s["begin"], hashlib.sha256()
                while left:
                    block = s["file"].read(min(left, 1 << 24))
                    out.write(block)
                    digest.update(block)
                    left -= len(block)
                assert digest.hexdigest() == dict(s["items"])["sha256"], f"{kind(s)} 内容不对"
    with open(output, "rb") as f:
        for s in read_header(f)[2]:
            print(s["type"], s["begin"], s["end"] - s["begin"], kind(s))
    with open(output, "rb") as f:
        print(output, hashlib.file_digest(f, "sha256").hexdigest())


main(*sys.argv[1:])
